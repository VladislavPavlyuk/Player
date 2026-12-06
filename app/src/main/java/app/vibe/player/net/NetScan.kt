package app.vibe.player.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object NetScan {
    suspend fun smbHosts(onProgress: (done: Int, total: Int) -> Unit): List<String> = withContext(Dispatchers.IO) {
        val locals = localIpv4()
        if (locals.isEmpty()) return@withContext emptyList()
        val localSet = locals.toSet()
        val hosts = locals.flatMap { ip ->
            val prefix = ip.substringBeforeLast('.')
            (1..254).map { "$prefix.$it" }
        }.distinct().filter { it !in localSet }
        if (hosts.isEmpty()) return@withContext emptyList()
        val total = hosts.size
        val done = AtomicInteger()
        val found = ConcurrentHashMap.newKeySet<String>()
        val gate = Semaphore(48)
        coroutineScope {
            hosts.map { host ->
                async {
                    gate.withPermit {
                        try {
                            Socket().use { socket ->
                                socket.connect(InetSocketAddress(host, 445), 280)
                                found.add(host)
                            }
                        } catch (_: Exception) {
                        } finally {
                            val current = done.incrementAndGet()
                            if (current == total || current % 20 == 0) onProgress(current, total)
                        }
                    }
                }
            }.awaitAll()
        }
        found.sortedBy { ipKey(it) }
    }

    private fun localIpv4(): List<String> {
        val out = mutableListOf<String>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: Exception) {
            return out
        } ?: return out
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    addr.hostAddress?.let { out += it }
                }
            }
        }
        return out.distinct()
    }

    private fun ipKey(ip: String): Long =
        ip.split('.').fold(0L) { acc, part -> acc * 256 + (part.toLongOrNull() ?: 0L) }
}

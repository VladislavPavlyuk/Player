package app.vibe.player.net

import app.vibe.player.log.Trace
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * VLC seeks by sending HTTP Range requests. SMB has no URL, so playback is a
 * loopback server that reads the open share at the requested offset.
 */
class StreamProxy(
    private val size: Long,
    private val readAt: (buffer: ByteArray, fileOffset: Long, length: Int) -> Int,
) : Closeable {
    private val server = ServerSocket()
    private val pool = Executors.newFixedThreadPool(4)
    @Volatile private var running = true
    val port: Int

    init {
        require(size > 0) { "File is empty" }
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        port = server.localPort
        pool.execute {
            while (running) {
                try {
                    val socket = server.accept()
                    pool.execute { handle(socket) }
                } catch (error: Exception) {
                    if (running) Trace.w("Proxy", "accept failed", error)
                    break
                }
            }
        }
    }

    fun url(extension: String): String {
        val ext = extension.lowercase().filter { it.isLetterOrDigit() }.ifBlank { "mkv" }
        return "http://127.0.0.1:$port/movie.$ext"
    }

    private fun handle(socket: Socket) {
        socket.use { sock ->
            try {
                sock.tcpNoDelay = true
                sock.soTimeout = 8_000
                val header = readHeader(sock.getInputStream())
                if (header.isBlank()) return
                sock.soTimeout = 0
                val request = header.lineSequence().firstOrNull().orEmpty()
                val method = request.substringBefore(' ').uppercase()
                val range = header.lineSequence()
                    .firstOrNull { it.startsWith("Range:", true) }
                    ?.substringAfter(':')
                    ?.trim()
                val span = parseRange(range, size)
                val out = BufferedOutputStream(sock.getOutputStream())
                if (span == null) {
                    val body = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */$size\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(body.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }
                val start = span.first
                val end = span.second
                val total = end - start + 1
                val partial = !range.isNullOrBlank()
                val status = if (partial) "206 Partial Content" else "200 OK"
                val head = buildString {
                    append("HTTP/1.1 ").append(status).append("\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    append("Content-Length: ").append(total).append("\r\n")
                    if (partial) append("Content-Range: bytes $start-$end/$size\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(head.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                if (method == "HEAD") return
                Trace.i("Proxy", "$method $start-$end/$size")
                val buf = ByteArray(64 * 1024)
                var offset = start
                var sent = 0L
                while (offset <= end) {
                    val want = min(buf.size.toLong(), end - offset + 1).toInt()
                    val n = readAt(buf, offset, want)
                    if (n <= 0) {
                        Trace.w("Proxy", "short read at $offset/$size got $n")
                        break
                    }
                    out.write(buf, 0, n)
                    if (sent == 0L) out.flush()
                    offset += n
                    sent += n
                }
                out.flush()
            } catch (error: Exception) {
                Trace.w("Proxy", "client closed ${error.javaClass.simpleName}")
            }
        }
    }

    override fun close() {
        running = false
        try {
            server.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    companion object {
        fun parseRange(header: String?, size: Long): Pair<Long, Long>? {
            if (size <= 0) return null
            if (header.isNullOrBlank()) return 0L to (size - 1)
            val spec = header.trim()
            if (!spec.startsWith("bytes", true)) return 0L to (size - 1)
            val value = spec.substringAfter('=').substringBefore(',').trim()
            val dash = value.indexOf('-')
            if (dash < 0) return null
            val left = value.substring(0, dash).trim()
            val right = value.substring(dash + 1).trim()
            val start: Long
            val end: Long
            if (left.isEmpty()) {
                val suffix = right.toLongOrNull() ?: return null
                if (suffix <= 0) return null
                start = (size - suffix).coerceAtLeast(0)
                end = size - 1
            } else {
                start = left.toLongOrNull() ?: return null
                end = if (right.isEmpty()) size - 1 else right.toLongOrNull() ?: return null
            }
            if (start < 0 || start >= size || end < start) return null
            return start to minOf(end, size - 1)
        }

        private fun readHeader(input: InputStream): String {
            val sb = StringBuilder()
            while (sb.length < 16_384) {
                val b = input.read()
                if (b < 0) break
                sb.append(b.toChar())
                if (sb.endsWith("\r\n\r\n")) break
            }
            return sb.toString()
        }
    }
}

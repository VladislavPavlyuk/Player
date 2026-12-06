package app.vibe.player.net

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import android.util.Xml
import app.vibe.player.App
import app.vibe.player.VIDEO_EXT
import app.vibe.player.log.Trace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL

data class DlnaServer(val name: String, val controlUrl: String, val library: Boolean)

data class DlnaNode(
    val id: String,
    val title: String,
    val container: Boolean,
    val url: String?,
    val size: Long,
    val childCount: Int,
)

object Dlna {
    private const val ACTION_V1 = "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"
    private const val ACTION_V2 = "urn:schemas-upnp-org:service:ContentDirectory:2#Browse"
    private val REDIRECTS = setOf(301, 302, 307, 308)

    suspend fun discover(context: Context): List<DlnaServer> = withContext(Dispatchers.IO) {
        try {
            discoverBlocking(context.applicationContext)
        } catch (error: Exception) {
            Log.w(App.TAG, "dlna discover", error)
            emptyList()
        }
    }

    fun browse(controlUrl: String, objectId: String): List<DlnaNode> {
        val targets = LinkedHashSet<String>()
        val primary = controlUrl.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("http", true) }
            ?: throw java.io.IOException("DLNA control address is missing")
        targets += primary
        // QTS publishes the description on port 8080. The SOAP server is the libupnp port.
        runCatching {
            val url = URL(primary)
            if (portOf(url) != 49152) targets += "http://${url.host}:49152${url.path}"
        }
        var last: Exception? = null
        for (target in targets) {
            try {
                Trace.i("DLNA", "browse $target id=$objectId")
                return browseAll(target, objectId)
            } catch (error: Exception) {
                last = error
                Trace.w("DLNA", "browse $target failed: ${error.message}")
                if (error.message?.contains("no video library") == true) throw error
            }
        }
        throw last ?: java.io.IOException("DLNA library didn't answer")
    }

    private fun browseAll(controlUrl: String, objectId: String): List<DlnaNode> {
        val all = mutableListOf<DlnaNode>()
        var start = 0
        var guard = 0
        while (guard++ < 30) {
            val page = browsePage(controlUrl, objectId, start)
            if (page.nodes.isEmpty()) break
            if (start > 0 && all.isNotEmpty() && page.nodes.first().id == all.first().id) break
            all += page.nodes
            if (page.returned <= 0) break
            start += page.returned
            if (page.total in 0..start) break
        }
        return all
    }

    private fun discoverBlocking(context: Context): List<DlnaServer> {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try {
            wifi?.createMulticastLock("vibe-dlna")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }
        try {
            val found = ssdp().mapNotNull { location ->
                try {
                    describe(location)
                } catch (error: Exception) {
                    Log.w(App.TAG, "dlna $location", error)
                    null
                }
            }.distinctBy { it.controlUrl }
            app.vibe.player.log.Trace.i("DLNA", "found ${found.size}: ${found.joinToString { it.name }}")
            return found
        } finally {
            try {
                if (lock?.isHeld == true) lock.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun ssdp(): List<String> {
        val searches = listOf(
            "urn:schemas-upnp-org:device:MediaServer:1",
            "urn:schemas-upnp-org:service:ContentDirectory:1",
        )
        val found = LinkedHashSet<String>()
        MulticastSocket().use { socket ->
            socket.timeToLive = 4
            socket.soTimeout = 700
            pickInterface()?.let { iface ->
                try {
                    socket.networkInterface = iface
                } catch (_: Exception) {
                }
            }
            val group = InetAddress.getByName("239.255.255.250")
            for (target in searches) {
                val payload = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: ").append(target).append("\r\n")
                    append("USER-AGENT: Vibe/1.0 UPnP/1.0\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                repeat(2) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, group, 1900))
                    } catch (_: Exception) {
                    }
                }
            }
            val buf = ByteArray(8 * 1024)
            val deadline = System.currentTimeMillis() + 3_200
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val location = text.lineSequence()
                    .firstOrNull { it.startsWith("LOCATION:", true) }
                    ?.substringAfter(':')
                    ?.trim()
                if (!location.isNullOrBlank() && location.startsWith("http", true)) found += location
            }
        }
        return found.toList()
    }

    private fun describe(location: String): DlnaServer? {
        val xml = httpGet(location) ?: return null
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        var friendly = ""
        var urlBase = ""
        var deviceType = ""
        var inService = false
        var type = ""
        var control = ""
        var last = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    last = parser.name.substringAfter(':')
                    if (last == "service") {
                        inService = true
                        type = ""
                        control = ""
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    val text = parser.text?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    when (last) {
                        "friendlyName" -> if (friendly.isEmpty()) friendly = text
                        "deviceType" -> if (deviceType.isEmpty()) deviceType = text
                        "URLBase" -> if (urlBase.isEmpty()) urlBase = text
                        "serviceType" -> if (inService) type = text
                        "controlURL" -> if (inService) control = text
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name.substringAfter(':')
                    if (name == "service") {
                        inService = false
                        if (type.contains("ContentDirectory") && control.isNotBlank()) {
                            val fromBase = resolve(location, urlBase, control)
                            val fromLocation = if (control.startsWith("http://", true) || control.startsWith("https://", true)) {
                                fromBase
                            } else {
                                join(location, control)
                            }
                            val resolved = listOf(fromBase, fromLocation).distinct().joinToString("\n")
                            val label = friendly.ifBlank { URL(location).host ?: "Media server" }
                            val library = deviceType.contains("MediaServer")
                            Trace.i("DLNA", "$label library=$library type=$deviceType control=$resolved location=$location urlBase=$urlBase raw=$control")
                            return DlnaServer(label, resolved, library)
                        }
                    }
                    last = ""
                }
            }
        }
        return null
    }

    private data class Page(val nodes: List<DlnaNode>, val returned: Int, val total: Int)

    private fun browsePage(control: String, objectId: String, start: Int): Page {
        val body = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
            <s:Body>
            <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
            <ObjectID>${xmlEscape(objectId)}</ObjectID>
            <BrowseFlag>BrowseDirectChildren</BrowseFlag>
            <Filter>*</Filter>
            <StartingIndex>$start</StartingIndex>
            <RequestedCount>100</RequestedCount>
            <SortCriteria></SortCriteria>
            </u:Browse>
            </s:Body>
            </s:Envelope>
        """.trimIndent()
        var (code, xml) = post(control, body, ACTION_V1)
        if (code == 500) {
            val again = post(control, body, ACTION_V2)
            code = again.first
            xml = again.second
        }
        if (code !in 200..299) {
            if ("<errorCode>501</errorCode>" in xml || "Action Failed" in xml) {
                throw java.io.IOException("This NAS announces DLNA, but it has no video library. Open the folder with SMB.")
            }
            val snippet = xml.replace('\n', ' ').trim().take(160)
            throw java.io.IOException("DLNA browse failed ($code) $control $snippet")
        }
        return parseBrowse(xml)
    }

    private fun post(control: String, body: String, action: String, redirect: Boolean = true): Pair<Int, String> {
        val conn = (URL(control).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 1_200
            readTimeout = 12_000
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            setRequestProperty("SOAPACTION", "\"$action\"")
            setRequestProperty("User-Agent", "DLNADOC/1.50 UPnP/1.0 Vibe/1.0")
            setRequestProperty("Connection", "close")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (redirect && code in REDIRECTS) {
                val next = conn.getHeaderField("Location")
                if (!next.isNullOrBlank()) {
                    val absolute = URL(URL(control), next).toString()
                    conn.disconnect()
                    return post(absolute, body, action, false)
                }
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val xml = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to xml
        } finally {
            conn.disconnect()
        }
    }

    private fun parseBrowse(xml: String): Page {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))
        var result = ""
        var returned = 0
        var total = -1
        var last = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> last = parser.name.substringAfter(':')
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    val text = parser.text ?: continue
                    when (last) {
                        "Result" -> result += text
                        "NumberReturned" -> returned = text.trim().toIntOrNull() ?: returned
                        "TotalMatches" -> total = text.trim().toIntOrNull() ?: total
                    }
                }
                XmlPullParser.END_TAG -> last = ""
            }
        }
        val nodes = if (result.isBlank()) emptyList() else parseDidl(result)
        return Page(nodes, if (returned > 0) returned else nodes.size, total)
    }

    private fun parseDidl(didl: String): List<DlnaNode> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(didl))
        val nodes = mutableListOf<DlnaNode>()
        var id = ""
        var title = ""
        var container = false
        var childCount = 0
        var url: String? = null
        var size = -1L
        var video = false
        var inRes = false
        var resText = ""
        var resProto = ""
        var resSize = -1L
        var last = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    last = parser.name.substringAfter(':')
                    if (last == "container" || last == "item") {
                        id = parser.getAttributeValue(null, "id").orEmpty()
                        title = ""
                        container = last == "container"
                        childCount = parser.getAttributeValue(null, "childCount")?.toIntOrNull() ?: 0
                        url = null
                        size = -1L
                        video = false
                    } else if (last == "res") {
                        inRes = true
                        resText = ""
                        resProto = parser.getAttributeValue(null, "protocolInfo").orEmpty()
                        resSize = parser.getAttributeValue(null, "size")?.toLongOrNull() ?: -1L
                    }
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    val text = parser.text ?: continue
                    if (last == "title" && title.isEmpty()) title = text.trim()
                    if (inRes && last == "res") resText += text
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name.substringAfter(':')
                    if (name == "res") {
                        inRes = false
                        val candidate = resText.trim()
                        val looksVideo = isVideoUrl(resProto, candidate)
                        val image = resProto.contains("image/", true)
                        val audio = resProto.contains("audio/", true) && !looksVideo
                        if (candidate.startsWith("http", true) && !image && !audio) {
                            if (url == null || (looksVideo && !video)) {
                                url = candidate
                                size = resSize
                                video = looksVideo
                            }
                        }
                    }
                    if (name == "container" || name == "item") {
                        if (title.isNotBlank()) {
                            if (container) {
                                nodes += DlnaNode(id, title, true, null, -1L, childCount)
                            } else if (!url.isNullOrBlank()) {
                                nodes += DlnaNode(id, title, false, url, size, 0)
                            }
                        }
                    }
                    last = ""
                }
            }
        }
        return nodes
    }

    private fun isVideoUrl(proto: String, url: String): Boolean {
        if (proto.contains("video", true)) return true
        val path = url.substringBefore('?').lowercase()
        return VIDEO_EXT.any { path.endsWith(".$it") }
    }

    private fun httpGet(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4_000
            readTimeout = 6_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Vibe/1.0 UPnP/1.0")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun resolve(location: String, urlBase: String, control: String): String {
        if (control.startsWith("http://", true) || control.startsWith("https://", true)) {
            return rewriteHost(location, control)
        }
        // URLBase is the spec base for a relative controlURL. On the TS-233 the
        // description is served by the web UI, and URLBase is the media port.
        val base = urlBase.ifBlank { location }
        return try {
            join(base, control)
        } catch (_: Exception) {
            join(location, control)
        }
    }

    private fun join(base: String, control: String): String {
        val origin = URL(base)
        val path = if (control.startsWith("/")) control else "/$control"
        return URL(origin.protocol, origin.host, portOf(origin), path).toString()
    }

    private fun rewriteHost(location: String, control: String): String {
        val target = URL(control)
        val origin = URL(location)
        val local = target.host.equals("localhost", true) || target.host == "127.0.0.1" || target.host == "::1"
        if (!local) return control
        return URL(origin.protocol, origin.host, portOf(origin), target.file).toString()
    }

    private fun portOf(url: URL): Int = if (url.port > 0) url.port else url.defaultPort

    private fun xmlEscape(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun pickInterface(): NetworkInterface? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) return iface
            }
        }
        return null
    }
}

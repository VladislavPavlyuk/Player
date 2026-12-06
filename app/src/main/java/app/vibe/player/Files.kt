package app.vibe.player

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import java.io.File
import java.math.BigInteger
import java.net.URLDecoder
import java.util.Locale

val VIDEO_EXT = setOf(
    "mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "mts", "mpg", "mpeg",
    "wmv", "flv", "3gp", "3g2", "ogv", "vob", "divx", "asf", "rmvb", "rm", "f4v",
    "m2v", "mpv", "iso",
)

val SUB_EXT = setOf("srt", "ass", "ssa", "vtt", "sub", "idx")

val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp")

fun extOf(name: String): String {
    val i = name.lastIndexOf('.')
    if (i <= 0 || i == name.lastIndex) return ""
    return name.substring(i + 1).lowercase(Locale.ROOT)
}

fun isVideo(name: String): Boolean = extOf(name) in VIDEO_EXT

fun isSub(name: String): Boolean = extOf(name) in SUB_EXT

fun isImage(name: String): Boolean = extOf(name) in IMAGE_EXT

fun posterFor(fileName: String, images: List<Pair<String, String>>): String {
    val stem = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
    val wants = setOf(stem, "$stem-poster")
    return images.firstOrNull { (name, _) ->
        name.substringBeforeLast('.').lowercase(Locale.ROOT) in wants
    }?.second.orEmpty()
}

fun folderArt(dir: File): String {
    val names = arrayOf(
        "folder.jpg", "folder.jpeg", "folder.png",
        "cover.jpg", "cover.png", "poster.jpg", "poster.png", "thumb.jpg",
    )
    for (name in names) {
        val file = File(dir, name)
        if (file.isFile && file.length() in 1L..8_000_000L) return file.absolutePath
    }
    return ""
}

fun subMatches(videoName: String, subName: String): Boolean {
    val stem = videoName.substringBeforeLast('.').lowercase(Locale.ROOT)
    val subStem = subName.substringBeforeLast('.').lowercase(Locale.ROOT)
    return subStem == stem || subStem.startsWith("$stem.")
}

fun prettyTitle(fileName: String): String {
    val base = if ('.' in fileName) fileName.substringBeforeLast('.') else fileName
    return base.replace(Regex("[._]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .ifBlank { fileName }
}

fun formatTime(ms: Long): String {
    val safe = ms.coerceAtLeast(0) / 1000
    val s = safe % 60
    val m = (safe / 60) % 60
    val h = safe / 3600
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0) return ""
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = 0
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return if (index == 0) "$bytes B"
    else String.format(Locale.US, if (value >= 10) "%.0f %s" else "%.1f %s", value, units[index])
}

fun metaLine(size: Long, resume: Long): String {
    val parts = mutableListOf<String>()
    val sized = formatSize(size)
    if (sized.isNotEmpty()) parts += sized
    if (resume >= 1_500L) parts += "Resume ${formatTime(resume)}"
    return parts.joinToString("   /   ").ifBlank { "Video" }
}

fun smbKey(user: String, host: String, share: String, path: String): String {
    val who = user.ifBlank { "guest" }
    return "smb://$who@$host/$share/${path.replace('\\', '/')}"
}

fun parseSmb(uri: Uri): SmbTarget? {
    val hostOnly = uri.host ?: return null
    val host = if (uri.port > 0) "$hostOnly:${uri.port}" else hostOnly
    val info = uri.userInfo.orEmpty()
    val user = decode(info.substringBefore(':'))
    val pass = if (':' in info) decode(info.substringAfter(':')) else ""
    val segs = uri.pathSegments.filter { it.isNotBlank() }
    val share = segs.firstOrNull().orEmpty()
    val path = segs.drop(1).joinToString("\\")
    val name = segs.lastOrNull().orEmpty().let { if (it == share && segs.size == 1) "" else it }
    val fileName = if (segs.size <= 1) "" else segs.last()
    return SmbTarget(host, user, pass, share, path, fileName.ifBlank { name })
}

private fun decode(value: String): String = try {
    URLDecoder.decode(value, "UTF-8")
} catch (_: Exception) {
    value
}

fun internalRoot(): File {
    val ext = Environment.getExternalStorageDirectory()
    if (ext != null && ext.isDirectory) return ext
    return File("/storage/emulated/0")
}

fun externalVolumes(context: Context): List<File> {
    val internal = try {
        internalRoot().canonicalPath
    } catch (_: Exception) {
        internalRoot().absolutePath
    }
    val found = LinkedHashMap<String, File>()
    fun consider(file: File?) {
        if (file == null || !file.isDirectory) return
        val path = try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
        if (path == internal || path.contains("/emulated")) return
        if (path == "/" || path == "/storage" || path == "/mnt" || path == "/mnt/media_rw") return
        found.putIfAbsent(path, file)
    }
    context.getExternalFilesDirs(null)?.forEach { dir ->
        if (dir == null) return@forEach
        var vol: File? = dir
        repeat(4) { vol = vol?.parentFile }
        consider(vol)
    }
    File("/storage").listFiles()?.forEach { consider(it) }
    listOf("/mnt/usb", "/mnt/usb_storage", "/storage/usb", "/mnt/usbhost").forEach { consider(File(it)) }
    File("/mnt/media_rw").listFiles()?.forEach { consider(it) }
    return found.values.toList()
}

private val numberRun = Regex("\\d+")

fun naturalCompare(a: String, b: String): Int {
    val left = a.lowercase(Locale.ROOT)
    val right = b.lowercase(Locale.ROOT)
    var i = 0
    var j = 0
    while (i < left.length && j < right.length) {
        val leftDigit = left[i].isDigit()
        val rightDigit = right[j].isDigit()
        if (leftDigit && rightDigit) {
            val lm = numberRun.find(left, i) ?: break
            val rm = numberRun.find(right, j) ?: break
            val cmp = (lm.value.toBigIntegerOrNull() ?: BigInteger.ZERO)
                .compareTo(rm.value.toBigIntegerOrNull() ?: BigInteger.ZERO)
            if (cmp != 0) return cmp
            i = lm.range.last + 1
            j = rm.range.last + 1
        } else {
            if (left[i] != right[j]) return left[i].compareTo(right[j])
            i++
            j++
        }
    }
    return left.length.compareTo(right.length)
}

fun friendly(error: Throwable): String {
    app.vibe.player.log.Trace.e("Fail", error.message ?: error.javaClass.simpleName, error)
    Log.w(App.TAG, "failed", error)
    val raw = generateSequence(error) { it.cause }
        .mapNotNull { it.message?.takeIf { text -> text.isNotBlank() && "ExternalSynthetic" !in text && '$' !in text } }
        .firstOrNull()
        ?: "The server rejected the connection."
    val message = raw.lowercase(Locale.ROOT)
    return when {
        "access_denied" in message || "logon" in message || "authentication" in message || "password" in message ->
            "Access denied. Check the user and password."
        "bad_network_name" in message ->
            "That share name isn't on the server."
        "timed out" in message || "timeout" in message ->
            "The server didn't answer. The projector has to be on the same network."
        "connection refused" in message || "unreachable" in message || "no route" in message || "failed to connect" in message ->
            "Couldn't reach that address."
        "permission" in message ->
            "Permission denied reading this folder."
        else -> raw.take(240)
    }
}

package app.vibe.player.log

import java.io.File
import java.io.FileOutputStream
import java.util.Date

/**
 * Opens the log, writes one line, and closes it. A held-open stream stays at
 * 0 bytes on the H2's storage until the process dies.
 */
object BootFile {
    const val PATH = "/sdcard/Download/vibe.log"
    private const val MAX_BYTES = 1_500_000L

    val paths = arrayOf(
        PATH,
        "/storage/emulated/0/Download/vibe.log",
        "/mnt/sdcard/Download/vibe.log",
        "/storage/sdcard0/Download/vibe.log",
        "/sdcard/vibe.log",
        "/mnt/sdcard/vibe.log",
    )

    private val extra = LinkedHashSet<String>()
    @Volatile var lastFailure: String = ""

    fun add(path: String) {
        synchronized(extra) { extra += path }
    }

    fun mark(line: String) = writeRaw("${Date()} $line\n")

    fun writeRaw(text: String) {
        val bytes = text.toByteArray()
        val targets = ArrayList<String>(paths.size + extra.size)
        targets += paths
        synchronized(extra) { targets += extra }
        val seen = HashSet<String>()
        for (path in targets) {
            val file = File(path)
            val key = try {
                file.canonicalPath
            } catch (_: Throwable) {
                path
            }
            if (!seen.add(key)) continue
            try {
                val parent = file.parentFile
                if (parent != null && !parent.isDirectory) parent.mkdirs()
                if (file.exists() && file.length() > MAX_BYTES) {
                    val previous = File(parent, file.name + ".prev")
                    previous.delete()
                    file.renameTo(previous)
                }
                FileOutputStream(file, true).use { stream ->
                    stream.write(bytes)
                    stream.flush()
                }
            } catch (error: Throwable) {
                lastFailure = "$path: ${error.javaClass.simpleName}: ${error.message}"
            }
        }
    }
}

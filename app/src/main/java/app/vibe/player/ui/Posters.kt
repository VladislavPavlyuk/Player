package app.vibe.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import app.vibe.player.extOf
import app.vibe.player.log.Trace
import app.vibe.player.net.SmbLink
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.min

object Posters {
    data class Spec(
        val key: String,
        val localImage: String? = null,
        val localVideo: String? = null,
        val smb: SmbPoster? = null,
        val smbMedia: SmbPoster? = null,
    )

    data class SmbPoster(
        val host: String,
        val share: String,
        val user: String,
        val pass: String,
        val domain: String,
        val path: String,
        val size: Long = -1L,
    )

    private data class Result(val bitmap: Bitmap?, val duration: Long)

    private data class Waiter(
        val viewId: Int,
        val gen: Int,
        val onBitmap: ((Bitmap) -> Unit)?,
        val onDuration: ((Long) -> Unit)?,
    )

    private class OpenSmb(spec: SmbPoster) {
        private val link = SmbLink(spec.host, spec.user, spec.pass, spec.domain)
        private val disk = link.disk(spec.share)
        private val token = "${spec.host}|${spec.share}|${spec.user}"

        fun same(spec: SmbPoster) = token == "${spec.host}|${spec.share}|${spec.user}"

        fun readAt(path: String, offset: Long, length: Int): ByteArray? {
            if (length <= 0) return null
            SmbLink.openRead(disk, path).use { remote ->
                val buf = ByteArray(length)
                var got = 0
                var fileAt = offset
                while (got < length) {
                    val n = remote.read(buf, fileAt, got, min(64 * 1024, length - got))
                    if (n <= 0) break
                    got += n
                    fileAt += n
                }
                if (got <= 0) return null
                return if (got == length) buf else buf.copyOf(got)
            }
        }

        fun read(path: String): ByteArray? {
            SmbLink.openRead(disk, path).use { remote ->
                val size = SmbLink.fileSize(remote)
                if (size <= 32L || size > 8_000_000L) return null
                val buf = ByteArray(size.toInt())
                var off = 0
                while (off < buf.size) {
                    val n = remote.read(buf, off.toLong(), off, min(64 * 1024, buf.size - off))
                    if (n <= 0) break
                    off += n
                }
                if (off < 32) return null
                return if (off == buf.size) buf else buf.copyOf(off)
            }
        }

        fun close() {
            try {
                disk.close()
            } catch (_: Exception) {
            }
            try {
                link.close()
            } catch (_: Exception) {
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val frames = Executors.newCachedThreadPool()
    private val cache = LruCache<String, Bitmap>(18)
    private val durations = ConcurrentHashMap<String, Long>()
    private val live = ConcurrentHashMap<Int, Int>()
    private val inflight = HashMap<String, MutableList<Waiter>>()
    private val durationWaiters = HashMap<String, MutableList<(Long) -> Unit>>()
    private var open: OpenSmb? = null
    private var frameTimeouts = 0

    fun duration(context: Context, key: String): Long {
        durations[key]?.let { return it }
        val file = durFile(context.applicationContext, key)
        if (!file.isFile) return 0L
        val value = file.readText().trim().toLongOrNull() ?: 0L
        if (value > 0L) durations[key] = value
        return value
    }

    fun ensureDuration(context: Context, spec: Spec, onReady: (Long) -> Unit) {
        val known = duration(context, spec.key)
        if (known > 0L) {
            main.post { onReady(known) }
            return
        }
        val start = synchronized(durationWaiters) {
            val list = durationWaiters.getOrPut(spec.key) { mutableListOf() }
            val first = list.isEmpty()
            list += onReady
            first
        }
        if (!start) return
        val app = context.applicationContext
        exec.execute {
            val ms = try {
                measure(spec)
            } catch (error: Exception) {
                Trace.w("Poster", "duration failed ${spec.key}", error)
                0L
            }
            if (ms > 0L) {
                durations[spec.key] = ms
                try {
                    dir(app).mkdirs()
                    durFile(app, spec.key).writeText(ms.toString())
                } catch (error: Exception) {
                    Trace.w("Poster", "duration cache failed", error)
                }
            }
            val pending = synchronized(durationWaiters) { durationWaiters.remove(spec.key).orEmpty() }
            if (ms > 0L) main.post { pending.forEach { it(ms) } }
        }
    }

    fun load(
        context: Context,
        view: ImageView,
        spec: Spec,
        onDuration: ((Long) -> Unit)? = null,
        onBitmap: (Bitmap) -> Unit,
    ) {
        val id = System.identityHashCode(view)
        val gen = (live[id] ?: 0) + 1
        live[id] = gen
        cache.get(spec.key)?.let { ready ->
            onBitmap(ready)
            val known = durations[spec.key] ?: 0L
            if (known > 0L) onDuration?.invoke(known)
            return
        }
        val waiter = Waiter(id, gen, onBitmap, onDuration)
        val start = synchronized(inflight) {
            val list = inflight.getOrPut(spec.key) { mutableListOf() }
            val first = list.isEmpty()
            list += waiter
            first
        }
        if (!start) return
        val app = context.applicationContext
        exec.execute {
            val result = try {
                produce(app, spec)
            } catch (error: Exception) {
                Trace.w("Poster", "failed ${spec.key}", error)
                null
            }
            val waiters = synchronized(inflight) { inflight.remove(spec.key).orEmpty() }
            main.post {
                val bitmap = result?.bitmap
                if (bitmap != null) cache.put(spec.key, bitmap)
                val length = result?.duration ?: 0L
                if (length > 0L) durations[spec.key] = length
                for (pending in waiters) {
                    if (live[pending.viewId] != pending.gen) continue
                    if (length > 0L) pending.onDuration?.invoke(length)
                    if (bitmap != null) pending.onBitmap?.invoke(bitmap)
                }
            }
        }
    }

    fun close() {
        exec.execute {
            open?.close()
            open = null
        }
    }

    private fun measure(spec: Spec): Long {
        if (!spec.localVideo.isNullOrBlank()) {
            if (extOf(spec.localVideo) == "iso") return 0L
            return localLength(spec.localVideo)
        }
        val media = spec.smbMedia ?: return 0L
        if (extOf(media.path) == "iso") return 0L
        return smbLength(media)
    }

    private fun localLength(path: String): Long {
        val task = frames.submit(Callable {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(path)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        })
        return try {
            task.get(5, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            frameTimeouts++
            0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun smbLength(media: SmbPoster): Long {
        val reader = reader(media)
        val size = if (media.size > 0) media.size else Long.MAX_VALUE
        val head = reader.readAt(media.path, 0, DurationRead.headSize(size)) ?: return 0L
        val fromHead = DurationRead.fromBytes(media.path, head)
        if (fromHead > 0L || !DurationRead.wantsTail(media.path)) return fromHead
        val fileSize = if (media.size > 0) media.size else return 0L
        if (fileSize <= head.size) return 0L
        val tail = DurationRead.tailSize(fileSize)
        val bytes = reader.readAt(media.path, fileSize - tail, tail) ?: return 0L
        return DurationRead.fromBytes(media.path, bytes)
    }

    private fun produce(context: Context, spec: Spec): Result? {
        val jpg = jpgFile(context, spec.key)
        if (jpg.isFile) {
            val bitmap = decodePath(jpg.absolutePath) ?: return null
            return Result(bitmap, readDur(context, spec.key))
        }
        val made = when {
            !spec.localImage.isNullOrBlank() -> {
                val image = File(spec.localImage)
                if (!image.isFile || image.length() !in 1L..8_000_000L) null
                else decodePath(spec.localImage)?.let { Result(it, 0L) }
            }
            !spec.localVideo.isNullOrBlank() -> frame(spec.localVideo)
            spec.smb != null -> smbBitmap(spec.smb)?.let { Result(it, 0L) }
            else -> null
        } ?: return null
        val bitmap = made.bitmap?.let { scale(it, 480) }
        try {
            jpg.parentFile?.mkdirs()
            if (bitmap != null) {
                FileOutputStream(jpg).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            }
            if (made.duration > 0L) durFile(context, spec.key).writeText(made.duration.toString())
            trim(jpg.parentFile)
        } catch (error: Exception) {
            Trace.w("Poster", "cache write failed", error)
        }
        if (bitmap == null && made.duration <= 0L) return null
        return Result(bitmap, made.duration)
    }

    private fun frame(path: String): Result? {
        if (extOf(path) == "iso") return null
        if (frameTimeouts >= 3) return null
        val task = frames.submit(Callable { grab(path) })
        return try {
            task.get(6, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            frameTimeouts++
            Trace.w("Poster", "frame timed out $path")
            null
        } catch (error: Exception) {
            Trace.w("Poster", "frame failed $path", error)
            null
        }
    }

    private fun grab(path: String): Result? {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val at = when {
                duration > 60_000L -> 15_000_000L
                duration > 5_000L -> 3_000_000L
                else -> 1_000_000L
            }
            val frame = try {
                retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime()
            } catch (_: Exception) {
                null
            }
            if (frame == null && duration <= 0L) return null
            return Result(frame, duration)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun smbBitmap(spec: SmbPoster): Bitmap? {
        return try {
            val reader = reader(spec)
            val bytes = reader.read(spec.path) ?: return null
            decodeBytes(bytes)
        } catch (error: Exception) {
            Trace.w("Poster", "smb image failed ${spec.path}", error)
            try {
                open?.close()
            } catch (_: Exception) {
            }
            open = null
            null
        }
    }

    private fun reader(spec: SmbPoster): OpenSmb {
        val current = open
        if (current != null && current.same(spec)) return current
        current?.close()
        return OpenSmb(spec).also { open = it }
    }

    private fun decodePath(path: String): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample(bounds.outWidth, bounds.outHeight, 480)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun decodeBytes(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample(bounds.outWidth, bounds.outHeight, 480)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun scale(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW) return src
        val height = (src.height * (maxW.toFloat() / src.width)).toInt().coerceAtLeast(1)
        val out = Bitmap.createScaledBitmap(src, maxW, height, true)
        if (out != src) src.recycle()
        return out
    }

    private fun sample(width: Int, height: Int, maxW: Int): Int {
        var value = 1
        var edge = maxOf(width, height)
        while (edge / value > maxW * 2) value *= 2
        return value
    }

    private fun jpgFile(context: Context, key: String): File = File(dir(context), hash(key) + ".jpg")

    private fun durFile(context: Context, key: String): File = File(dir(context), hash(key) + ".dur")

    private fun readDur(context: Context, key: String): Long =
        durFile(context, key).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L

    private fun dir(context: Context): File = File(context.cacheDir, "posters").apply { mkdirs() }

    private fun trim(folder: File?) {
        val files = folder?.listFiles() ?: return
        if (files.size <= 200) return
        files.sortedBy { it.lastModified() }.take(files.size - 160).forEach { it.delete() }
    }

    private fun hash(key: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}

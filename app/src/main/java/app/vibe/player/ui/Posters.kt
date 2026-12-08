package app.vibe.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import app.vibe.player.extOf
import app.vibe.player.isVideo
import app.vibe.player.log.Trace
import app.vibe.player.naturalCompare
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
        val smbShot: SmbPoster? = null,
        val folder: String? = null,
        val smbFolder: SmbPoster? = null,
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

    var remoteShot: ((String, Int, Int) -> Bitmap?)? = null

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val shots = Executors.newSingleThreadExecutor()
    private val fast = Executors.newFixedThreadPool(3)
    private val frames = Executors.newCachedThreadPool()
    private val smbLock = Any()
    private val cache = LruCache<String, Bitmap>(64)
    private val durations = ConcurrentHashMap<String, Long>()
    private val misses = ConcurrentHashMap<String, String>()
    private val epoch = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var active: Set<String> = emptySet()
    @Volatile private var liveLink: SmbLink? = null

    private class Stop : RuntimeException()

    fun retain(keys: Collection<String>) {
        epoch.incrementAndGet()
        active = keys.toHashSet()
        val link = liveLink
        try {
            link?.close()
        } catch (_: Exception) {
        }
    }

    private fun pulse(stamp: Int) {
        if (stamp != epoch.get()) throw Stop()
    }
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
        misses[spec.key]?.let { return }
        val app = context.applicationContext
        val stored = existingJpg(app, spec.key)
        if (stored != null) {
            fast.execute { showStored(app, spec, stored, id, gen, onBitmap, onDuration) }
            return
        }
        if (spec.key !in active) return
        enqueue(app, spec, Waiter(id, gen, onBitmap, onDuration))
    }

    private fun showStored(
        context: Context,
        spec: Spec,
        file: File,
        viewId: Int,
        gen: Int,
        onBitmap: (Bitmap) -> Unit,
        onDuration: ((Long) -> Unit)?,
    ) {
        val bitmap = decodePath(file.absolutePath)
        if (bitmap == null) {
            file.delete()
            if (live[viewId] == gen) {
                main.post { enqueue(context, spec, Waiter(viewId, gen, onBitmap, onDuration)) }
            }
            return
        }
        val home = jpgFile(context, spec.key)
        if (file.absolutePath != home.absolutePath && !home.isFile) {
            try {
                home.parentFile?.mkdirs()
                file.copyTo(home, overwrite = false)
            } catch (_: Exception) {
            }
        }
        val length = readDur(context, spec.key)
        main.post {
            cache.put(spec.key, bitmap)
            if (length > 0L) durations[spec.key] = length
            if (live[viewId] != gen) return@post
            if (length > 0L) onDuration?.invoke(length)
            onBitmap(bitmap)
        }
    }

    private fun enqueue(context: Context, spec: Spec, waiter: Waiter) {
        val start = synchronized(inflight) {
            val list = inflight.getOrPut(spec.key) { mutableListOf() }
            val first = list.isEmpty()
            list += waiter
            first
        }
        if (!start) return
        val stamp = epoch.get()
        shots.execute {
            val result = try {
                if (stamp != epoch.get() || spec.key !in active) throw Stop()
                produce(context, spec, stamp)
            } catch (_: Stop) {
                null
            } catch (error: Exception) {
                if (stamp != epoch.get()) null
                else {
                    Trace.w("Poster", "miss ${spec.key} ${causeOf(error)}", error)
                    null
                }
            }
            val dropped = stamp != epoch.get() || spec.key !in active
            if (dropped) {
                val again = synchronized(inflight) { inflight.remove(spec.key).orEmpty() }
                if (again.isNotEmpty() && spec.key in active) {
                    again.forEach { enqueue(context, spec, it) }
                }
                return@execute
            }
            if (result?.bitmap == null) misses.putIfAbsent(spec.key, "no frame")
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

    private fun smbLength(media: SmbPoster): Long = synchronized(smbLock) {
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

    private fun produce(context: Context, spec: Spec, stamp: Int): Result? {
        val jpg = jpgFile(context, spec.key)
        if (jpg.isFile) {
            val bitmap = decodePath(jpg.absolutePath)
            if (bitmap != null) return Result(bitmap, readDur(context, spec.key))
            Trace.w("Poster", "miss ${spec.key} cached jpeg unreadable")
            jpg.delete()
        }
        val made = when {
            !spec.folder.isNullOrBlank() -> folderLocal(spec.folder, spec.localImage)
            spec.smbFolder != null -> folderSmb(context, spec.smbFolder, spec.smb, stamp)
            spec.smbShot != null -> {
                val shot = smbShot(context, spec.smbShot, spec.key, stamp)
                when {
                    shot?.bitmap != null -> shot
                    spec.smb != null -> smbBitmap(spec.smb)?.let { Result(it, shot?.duration ?: 0L) } ?: shot
                    else -> shot
                }
            }
            !spec.localVideo.isNullOrBlank() -> frame(spec.localVideo)
                ?: spec.localImage?.let { path ->
                    val image = File(path)
                    if (!image.isFile || image.length() !in 1L..8_000_000L) null
                    else decodePath(path)?.let { Result(it, 0L) }
                }
            !spec.localImage.isNullOrBlank() -> {
                val image = File(spec.localImage)
                if (!image.isFile || image.length() !in 1L..8_000_000L) null
                else decodePath(spec.localImage)?.let { Result(it, 0L) }
            }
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
        if (extOf(path) == "iso") {
            Trace.w("Poster", "miss $path iso")
            return null
        }
        val notes = ArrayList<String>(4)
        val quick = mmr(path, notes)
        if (quick?.bitmap != null) return quick
        val remote = remoteShot
        if (remote == null) {
            notes += "catcher off"
            Trace.w("Poster", "miss $path ${notes.joinToString("; ")}")
            return quick
        }
        val known = if ((quick?.duration ?: 0L) > 0L) quick!!.duration else localLength(path)
        val primary = shotSec(known, path)
        val shot = try {
            remote(Uri.fromFile(File(path)).toString(), primary, altSec(known, path, primary))
        } catch (error: Exception) {
            notes += "vlc ${causeOf(error)}"
            null
        }
        if (shot != null) return Result(shot, known)
        notes += "vlc empty at ${primary}s"
        Trace.w("Poster", "miss $path ${notes.joinToString("; ")}")
        return quick
    }

    private fun mmr(path: String, notes: MutableList<String>): Result? = try {
        frames.submit(Callable { grab(path, notes) }).get(6, TimeUnit.SECONDS)
    } catch (error: TimeoutException) {
        frameTimeouts++
        notes += "mmr timeout 6s"
        null
    } catch (error: Exception) {
        notes += "mmr ${causeOf(error)}"
        null
    }

    private fun grab(path: String, notes: MutableList<String>): Result? {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) {
            notes += "missing size=${file.length()}"
            return null
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val primary = shotSec(duration, path)
            val alt = altSec(duration, path, primary)
            var frame = frameAt(retriever, primary * 1_000_000L)
            if (frame == null || frame.mostlyBlank()) {
                val blank = frame != null
                frame?.recycle()
                frame = frameAt(retriever, alt * 1_000_000L)
                if (frame != null && frame.mostlyBlank()) {
                    frame.recycle()
                    frame = null
                    notes += "mmr blank at ${primary}s and ${alt}s dur=${duration}ms"
                } else if (frame == null) {
                    notes += if (blank) "mmr blank at ${primary}s, no frame at ${alt}s dur=${duration}ms"
                    else "mmr no frame at ${primary}s or ${alt}s dur=${duration}ms"
                }
            }
            if (frame == null && duration <= 0L) return null
            return Result(frame, duration)
        } catch (error: Exception) {
            notes += "mmr ${error.javaClass.simpleName}: ${error.message}"
            return null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun frameAt(retriever: MediaMetadataRetriever, atUs: Long): Bitmap? = try {
        retriever.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
    } catch (_: Exception) {
        null
    }

    private fun smbShot(context: Context, media: SmbPoster, key: String, stamp: Int, useVlc: Boolean = true): Result? {
        if (extOf(media.path) == "iso") {
            Trace.w("Poster", "miss ${media.path} iso")
            return null
        }
        pulse(stamp)
        val link = SmbLink(media.host, media.user, media.pass, media.domain)
        liveLink = link
        var staged: File? = null
        try {
            val disk = link.disk(media.share)
            try {
                val remote = SmbLink.openRead(disk, media.path)
                try {
                    pulse(stamp)
                    var size = media.size
                    if (size <= 0L) size = SmbLink.fileSize(remote)
                    if (size <= 0L) {
                        Trace.w("Poster", "miss ${media.path} size unknown")
                        return null
                    }
                    val stagedFile = stage(context, remote, media.path, size, stamp)
                    staged = stagedFile
                    pulse(stamp)
                    val duration = DurationRead.fromBytes(media.path, headOf(stagedFile))
                        .takeIf { it > 0L }
                        ?: DurationRead.fromBytes(media.path, tailOf(stagedFile))
                    val still = still(stagedFile.absolutePath, 2)
                        ?: still(stagedFile.absolutePath, 8)
                    if (still != null) {
                        Trace.i("Poster", "still ${still.width}x${still.height} ${media.path}")
                        return Result(still, duration)
                    }
                    if (!useVlc) return Result(null, duration)
                    val grab = remoteShot
                    if (grab == null) {
                        Trace.w("Poster", "miss ${media.path} still empty, catcher off")
                        return Result(null, duration)
                    }
                    val shot = grab(Uri.fromFile(stagedFile).toString(), 2, 8)
                    pulse(stamp)
                    if (shot != null) return Result(shot, duration)
                    Trace.w("Poster", "miss ${media.path} still empty dur=${duration}ms size=$size")
                    return Result(null, duration)
                } finally {
                    try {
                        remote.close()
                    } catch (_: Exception) {
                    }
                }
            } finally {
                try {
                    disk.close()
                } catch (_: Exception) {
                }
            }
        } catch (stop: Stop) {
            throw stop
        } catch (error: Exception) {
            if (stamp != epoch.get()) throw Stop()
            Trace.w("Poster", "miss ${media.path} smb ${causeOf(error)}", error)
            return null
        } finally {
            if (liveLink === link) liveLink = null
            try {
                link.close()
            } catch (_: Exception) {
            }
            try {
                staged?.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun stage(
        context: Context,
        remote: com.hierynomus.smbj.share.File,
        path: String,
        size: Long,
        stamp: Int,
    ): File {
        val headLen = min(16L * 1024 * 1024, size).toInt()
        val tailRoom = size - headLen
        val tailLen = if (tailRoom > 256 * 1024) min(8L * 1024 * 1024, tailRoom).toInt() else 0
        val head = readSlice(remote, 0L, headLen, stamp) ?: throw java.io.IOException("empty head $path")
        val tail = if (tailLen > 0) readSlice(remote, size - tailLen, tailLen, stamp) else null
        pulse(stamp)
        val file = File(context.cacheDir, "shot-src-${hash(path + size)}")
        file.parentFile?.mkdirs()
        java.io.RandomAccessFile(file, "rw").use { raf ->
            try {
                raf.setLength(size)
            } catch (_: Exception) {
                raf.setLength(0)
                raf.write(head)
                return file
            }
            raf.seek(0)
            raf.write(head)
            if (tail != null) {
                raf.seek(size - tail.size)
                raf.write(tail)
            }
        }
        return file
    }

    private fun headOf(file: File): ByteArray = sliceFile(file, 0L, min(file.length(), 16L * 1024 * 1024).toInt())

    private fun tailOf(file: File): ByteArray {
        val len = min(file.length(), 8L * 1024 * 1024).toInt()
        if (len <= 0) return ByteArray(0)
        return sliceFile(file, (file.length() - len).coerceAtLeast(0L), len)
    }

    private fun sliceFile(file: File, offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buf = ByteArray(length)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            var got = 0
            while (got < length) {
                val n = raf.read(buf, got, length - got)
                if (n <= 0) break
                got += n
            }
            return if (got == length) buf else buf.copyOf(got.coerceAtLeast(0))
        }
    }

    private fun still(path: String, sec: Int): Bitmap? {
        val task = frames.submit(Callable { stillAt(path, sec) })
        return try {
            task.get(8, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        }
    }

    private fun stillAt(path: String, sec: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            val frame = frameAt(retriever, sec.coerceAtLeast(1) * 1_000_000L)
            if (frame != null && !frame.mostlyBlank()) return frame
            frame?.recycle()
            val fallback = retriever.getFrameAtTime()
            if (fallback != null && !fallback.mostlyBlank()) return fallback
            fallback?.recycle()
            return null
        } catch (_: Exception) {
            return null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun readDuration(remote: com.hierynomus.smbj.share.File, path: String, size: Long): Long {
        val headLen = DurationRead.headSize(size)
        val head = readSlice(remote, 0L, headLen) ?: return 0L
        val fromHead = DurationRead.fromBytes(path, head)
        if (fromHead > 0L || !DurationRead.wantsTail(path) || size <= head.size) return fromHead
        val tailLen = DurationRead.tailSize(size)
        val tail = readSlice(remote, size - tailLen, tailLen) ?: return 0L
        return DurationRead.fromBytes(path, tail)
    }

    private fun readSlice(
        remote: com.hierynomus.smbj.share.File,
        offset: Long,
        length: Int,
        stamp: Int = epoch.get(),
    ): ByteArray? {
        if (length <= 0) return null
        val buf = ByteArray(length)
        var got = 0
        var at = offset
        while (got < length) {
            pulse(stamp)
            val n = remote.read(buf, at, got, min(64 * 1024, length - got))
            if (n <= 0) break
            got += n
            at += n
        }
        if (got < 32) return null
        return if (got == length) buf else buf.copyOf(got)
    }

    private fun shotSec(durationMs: Long, key: String): Int {
        val hash = key.hashCode() and 0x7fffffff
        val seconds = (durationMs / 1000L).toInt()
        val cap = when {
            seconds <= 1 -> 8
            seconds < 30 -> seconds - 1
            else -> 36
        }
        val start = if (cap > 10) 6 else 1
        if (cap <= start) return start
        return start + hash % (cap - start)
    }

    private fun altSec(durationMs: Long, key: String, primary: Int): Int {
        val hash = (key.hashCode() * 31) and 0x7fffffff
        val seconds = (durationMs / 1000L).toInt()
        val cap = when {
            seconds <= 1 -> 8
            seconds < 30 -> seconds - 1
            else -> 48
        }
        val pick = (8 + hash % (cap - 8).coerceAtLeast(1)).coerceAtMost(cap)
        return if (pick == primary) (pick + 5).coerceAtMost(cap) else pick
    }

    private fun httpFrame(url: String, sec: Int, notes: MutableList<String>): Bitmap? {
        val task = frames.submit(Callable {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(url, emptyMap())
                frameAt(retriever, sec.coerceAtLeast(1) * 1_000_000L) ?: retriever.getFrameAtTime()
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }
        })
        return try {
            val bitmap = task.get(6, TimeUnit.SECONDS)
            if (bitmap == null) notes += "http no frame at ${sec}s"
            bitmap
        } catch (error: TimeoutException) {
            notes += "http timeout 6s"
            null
        } catch (error: Exception) {
            notes += "http ${causeOf(error)}"
            null
        }
    }

    private data class Candidate(val label: String, val path: String, val size: Long)

    private fun folderLocal(dir: String, image: String?): Result? {
        val files = localCandidates(File(dir))
        if (files.isEmpty()) {
            Trace.w("Poster", "miss folder $dir no video inside")
            return imageFile(image)
        }
        val start = (dir.hashCode() and 0x7fffffff) % files.size
        val ordered = List(files.size) { files[(start + it) % files.size] }
        for (file in ordered.take(6)) {
            val notes = ArrayList<String>(2)
            val quick = mmr(file.absolutePath, notes)
            if (quick?.bitmap != null) {
                Trace.i("Poster", "folder $dir from ${file.name}")
                return quick
            }
        }
        val chosen = ordered.first()
        val full = frame(chosen.absolutePath)
        if (full?.bitmap != null) {
            Trace.i("Poster", "folder $dir from ${chosen.name}")
            return full
        }
        Trace.w("Poster", "miss folder $dir tried ${ordered.take(6).joinToString { it.name }}")
        return imageFile(image)
    }

    private fun folderSmb(context: Context, folder: SmbPoster, image: SmbPoster?, stamp: Int): Result? {
        val files = smbCandidates(folder)
        if (files.isEmpty()) {
            Trace.w("Poster", "miss folder ${folder.path} no video inside")
            return image?.let { smbBitmap(it)?.let { bmp -> Result(bmp, 0L) } }
        }
        val start = (folder.path.hashCode() and 0x7fffffff) % files.size
        val ordered = List(files.size) { files[(start + it) % files.size] }
        for (file in ordered.take(4)) {
            val shot = smbShot(
                context,
                folder.copy(path = file.path, size = file.size),
                "shot:${folder.host}/${folder.share}/${file.path}:${file.size}",
                stamp,
                useVlc = false,
            )
            if (shot?.bitmap != null) {
                Trace.i("Poster", "folder ${folder.path} from ${file.label}")
                return shot
            }
        }
        val chosen = ordered.first()
        val full = smbShot(
            context,
            folder.copy(path = chosen.path, size = chosen.size),
            "shot:${folder.host}/${folder.share}/${chosen.path}:${chosen.size}",
            stamp,
        )
        if (full?.bitmap != null) {
            Trace.i("Poster", "folder ${folder.path} from ${chosen.label}")
            return full
        }
        Trace.w("Poster", "miss folder ${folder.path} tried ${ordered.take(4).joinToString { it.label }}")
        return image?.let { smbBitmap(it)?.let { bmp -> Result(bmp, 0L) } }
    }

    private fun localCandidates(dir: File): List<File> {
        val listed = dir.listFiles()
        if (listed == null) Trace.w("Poster", "miss folder ${dir.absolutePath} unreadable")
        val kids = listed?.filter { !it.name.startsWith(".") }.orEmpty()
        val direct = kids.filter { it.isFile && videoFile(it.name) }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
        if (direct.isNotEmpty()) return direct
        val nested = ArrayList<File>()
        kids.filter { it.isDirectory }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .take(12)
            .forEach { sub ->
                sub.listFiles()
                    ?.filter { it.isFile && videoFile(it.name) && !it.name.startsWith(".") }
                    ?.sortedWith { a, b -> naturalCompare(a.name, b.name) }
                    ?.let { nested += it }
                if (nested.size >= 8) return nested
            }
        return nested
    }

    private fun smbCandidates(folder: SmbPoster): List<Candidate> {
        val link = SmbLink(folder.host, folder.user, folder.pass, folder.domain)
        try {
            val disk = link.disk(folder.share)
            try {
                val listed = link.list(disk, folder.path)
                val direct = videosOf(folder.path, listed)
                if (direct.isNotEmpty()) return direct
                val nested = ArrayList<Candidate>()
                listed.filter { it.fileName != "." && it.fileName != ".." && SmbLink.isDirectory(it) }
                    .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
                    .take(12)
                    .forEach { sub ->
                        val subPath = smbChild(folder.path, sub.fileName)
                        try {
                            nested += videosOf(subPath, link.list(disk, subPath))
                        } catch (error: Exception) {
                            Trace.w("Poster", "miss folder $subPath list ${causeOf(error)}", error)
                        }
                        if (nested.size >= 8) return nested
                    }
                return nested
            } finally {
                try {
                    disk.close()
                } catch (_: Exception) {
                }
            }
        } catch (error: Exception) {
            Trace.w("Poster", "miss folder ${folder.path} list ${causeOf(error)}", error)
            return emptyList()
        } finally {
            try {
                link.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun videosOf(
        parent: String,
        listed: List<com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation>,
    ): List<Candidate> = listed
        .filter { it.fileName != "." && it.fileName != ".." && !SmbLink.isDirectory(it) && videoFile(it.fileName) }
        .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
        .map { Candidate(it.fileName, smbChild(parent, it.fileName), it.endOfFile) }

    private fun videoFile(name: String): Boolean = isVideo(name) && extOf(name) != "iso"

    private fun smbChild(parent: String, name: String): String {
        val base = SmbLink.normalize(parent)
        return if (base.isEmpty()) name else "$base\\$name"
    }

    private fun imageFile(path: String?): Result? {
        if (path.isNullOrBlank()) return null
        val image = File(path)
        if (!image.isFile || image.length() !in 1L..8_000_000L) return null
        return decodePath(path)?.let { Result(it, 0L) }
    }

    private fun causeOf(error: Throwable): String {
        val root = (error as? java.util.concurrent.ExecutionException)?.cause ?: error
        return "${root.javaClass.simpleName}: ${root.message}"
    }

    private fun smbBitmap(spec: SmbPoster): Bitmap? = synchronized(smbLock) {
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

    private fun existingJpg(context: Context, key: String): File? {
        val name = hash(key) + ".jpg"
        val stored = File(dir(context), name)
        if (stored.isFile && stored.length() > 0L) return stored
        val old = File(context.cacheDir, "posters/$name")
        if (old.isFile && old.length() > 0L) return old
        return null
    }

    private fun readDur(context: Context, key: String): Long {
        val current = durFile(context, key)
        val file = if (current.isFile) current else File(context.cacheDir, "posters/${hash(key)}.dur")
        return file.takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull() ?: 0L
    }

    private fun dir(context: Context): File = File(context.filesDir, "posters").apply { mkdirs() }

    private fun trim(folder: File?) {
        val files = folder?.listFiles() ?: return
        if (files.size <= 4000) return
        files.sortedBy { it.lastModified() }.take(files.size - 3600).forEach { it.delete() }
    }

    private fun hash(key: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}

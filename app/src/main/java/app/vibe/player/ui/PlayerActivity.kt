package app.vibe.player.ui

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.vibe.player.App
import app.vibe.player.PlayRequest
import app.vibe.player.R
import app.vibe.player.databinding.ActivityPlayerBinding
import app.vibe.player.formatTime
import app.vibe.player.friendly
import app.vibe.player.isVideo
import app.vibe.player.log.Trace
import app.vibe.player.net.SmbLink
import app.vibe.player.net.StreamProxy
import app.vibe.player.parseSmb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlayerActivity : BaseActivity() {
    private lateinit var binding: ActivityPlayerBinding
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var request: PlayRequest? = null
    private var releaseTransport: (() -> Unit)? = null
    private var started = false
    private var ended = false
    private var chrome = true
    private var picking = false
    private var onSeek = false
    private var controlIndex = 0
    private lateinit var controls: List<View>
    private var scrubbing = false
    private var resumeAt = 0L
    private var seekApplied = false
    private var duration = 0L
    private var audioId = PlayRequest.UNSET
    private var spuId = PlayRequest.UNSET
    private var tracksApplied = false
    private var ratioIndex = 0
    private var speedIndex = 0
    private var lastSave = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val hideChrome = Runnable { hideChrome() }
    private val hideFlash = Runnable { binding.flash.visibility = View.GONE }
    private val clock = object : Runnable {
        override fun run() {
            if (!::binding.isInitialized) return
            binding.clock.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            if (chrome) handler.postDelayed(this, 5_000)
        }
    }
    private val speeds = floatArrayOf(1f, 1.25f, 1.5f, 1.75f, 2f)
    private val ratios = arrayOf<String?>(null, "16:9", "2.35:1", "4:3")
    private val ratioLabels = arrayOf("Fit", "16:9", "2.35", "4:3")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (redirectFolder()) return
        val req = resolve()
        if (req == null) {
            Toast.makeText(this, "Nothing to play", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        request = req
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val saved = App.from(this).resumes.get(req.key)
        val savedPos = saved?.positionMs ?: 0L
        val savedDur = saved?.durationMs ?: 0L
        resumeAt = if (savedDur > 30_000L && savedPos >= savedDur - 15_000L) 0L else savedPos
        Trace.i("Player", "open kind=${req.kind} title=${req.title} path=${req.path} host=${req.host} share=${req.share} size=${req.size} resume=$resumeAt")
        duration = saved?.durationMs ?: 0L
        audioId = saved?.request?.audioTrack ?: req.audioTrack
        spuId = saved?.request?.spuTrack ?: req.spuTrack
        binding.title.text = req.title
        if (resumeAt >= 1_500L) {
            binding.resumeBanner.visibility = View.VISIBLE
            binding.resumeBanner.text = "Picked up at ${formatTime(resumeAt)}"
        }
        wireControls()
        startEngine(req)
        armControls()
        showChrome()
    }

    private fun redirectFolder(): Boolean {
        if (intent.action != android.content.Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        if (!uri.scheme.equals("smb", true)) return false
        val target = parseSmb(uri) ?: return false
        if (target.share.isBlank()) return false
        if (isVideo(target.name)) return false
        BrowserActivity.openSmb(this, target.host, target.share, target.user, target.pass, "", target.path)
        finish()
        return true
    }

    private fun resolve(): PlayRequest? {
        if (intent.hasExtra("kind")) return PlayRequest.from(intent)
        val uri = intent.data ?: return null
        return PlayRequest.fromExternal(uri)
    }

    private fun wireControls() {
        controls = listOf(
            binding.play, binding.back10, binding.fwd10, binding.restart,
            binding.subs, binding.audio, binding.speed, binding.ratio,
        )
        controls.forEach { it.isFocusable = false }
        binding.seek.isFocusable = false
        binding.gesture.isFocusable = false
        binding.video.descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.video.isFocusable = false
        binding.play.setOnClickListener { toggle() }
        binding.back10.setOnClickListener { seekBy(-10_000) }
        binding.fwd10.setOnClickListener { seekBy(10_000) }
        binding.restart.setOnClickListener { startOver() }
        binding.subs.setOnClickListener { pickSubs() }
        binding.audio.setOnClickListener { pickAudio() }
        binding.speed.setOnClickListener { cycleSpeed() }
        binding.ratio.setOnClickListener { cycleRatio() }
        binding.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || duration <= 0) return
                binding.position.text = formatTime(duration * progress / 1000)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                scrubbing = true
                showChrome()
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                scrubbing = false
                if (duration > 0) {
                    val time = duration * bar.progress / 1000
                    player?.setTime(time)
                    flash(time)
                }
                showChrome()
            }
        })
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (chrome) hideChrome() else {
                    showChrome()
                    binding.play.requestFocus()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val width = binding.gesture.width.coerceAtLeast(1)
                when {
                    e.x < width * 0.33f -> seekBy(-10_000)
                    e.x > width * 0.66f -> seekBy(10_000)
                    else -> toggle()
                }
                return true
            }
        })
        binding.gesture.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun startEngine(req: PlayRequest) {
        val options = arrayListOf(
            "--no-video-title-show",
            "--aout=audiotrack",
            "--subsdec-encoding=UTF-8",
            "--freetype-rel-fontsize=22",
            "--freetype-background-opacity=170",
        )
        Trace.i("Player", "creating LibVLC")
        val libVlc = LibVLC(this, options)
        Trace.i("Player", "LibVLC ${LibVLC.version()} compiler=${LibVLC.compiler()}")
        val mp = MediaPlayer(libVlc)
        lib = libVlc
        player = mp
        mp.setEventListener { event ->
            val type = event.type
            val buffering = event.buffering
            val time = event.timeChanged
            runOnUiThread { onVlc(type, buffering, time) }
        }
        // TextureView + mediacodec_ndk is a black screen with no sound on Android 6.
        mp.attachViews(binding.video, null, false, false)
        mp.setAudioOutput("audiotrack")
        mp.setVolume(100)
        binding.buffer.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { prepare(req) }
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED) || isFinishing) {
                    prepared.closer()
                    return@launch
                }
                releaseTransport = prepared.closer
                val media = if (prepared.fd != null) {
                    Media(libVlc, prepared.fd)
                } else {
                    Media(libVlc, prepared.uri!!)
                }
                if (req.kind == "file" || req.kind == "content") media.addOption(":file-caching=800")
                else media.addOption(":network-caching=1500")
                // API 23's NDK decoder accepts the file and then outputs nothing.
                // JNI MediaCodec still uses the projector's hardware, with avcodec behind it.
                if (Build.VERSION.SDK_INT < 26) media.addOption(":codec=mediacodec_jni,all")
                else media.setHWDecoderEnabled(true, false)
                if (resumeAt >= 1_500L) media.addOption(":start-time=${resumeAt / 1000}")
                prepared.subs.forEachIndexed { index, uri ->
                    media.addSlave(IMedia.Slave(IMedia.Slave.Type.Subtitle, if (index == 0) 4 else 0, uri.toString()))
                }
                mp.setMedia(media)
                media.release()
                Trace.i("Player", "play() kind=${req.kind} uri=${prepared.uri} subs=${prepared.subs.size}")
                mp.play()
            } catch (error: Throwable) {
                Trace.e("Player", "playback failed kind=${req.kind}", error)
                showError(friendly(error))
            }
        }
    }

    private fun prepare(req: PlayRequest): Prepared = when (req.kind) {
        "file" -> Prepared(Uri.fromFile(File(req.path)))
        "url" -> Prepared(Uri.parse(req.path))
        "content" -> {
            val uri = Uri.parse(req.path)
            val pfd = contentResolver.openFileDescriptor(uri, "r")
                ?: throw java.io.IOException("Can't open this file")
            Prepared(uri, pfd.fileDescriptor, closer = { pfd.closeQuietly() })
        }
        "smb" -> prepareSmb(req)
        else -> throw java.io.IOException("Unknown source")
    }

    private fun prepareSmb(req: PlayRequest): Prepared {
        val link = SmbLink(req.host, req.user, req.pass, req.domain)
        try {
            val disk = link.disk(req.share)
            val subs = cacheSubs(disk, req.subs)
            val file = SmbLink.openRead(disk, req.path)
            var size = req.size
            if (size <= 0) size = SmbLink.fileSize(file)
            if (size <= 0) throw java.io.IOException("Couldn't read the file size")
            val proxy = StreamProxy(size) { buffer, offset, length ->
                synchronized(file) { file.read(buffer, offset, 0, length) }
            }
            val ext = req.path.substringAfterLast('.', "mkv")
            val closer = {
                try { proxy.close() } catch (_: Exception) {}
                try { file.close() } catch (_: Exception) {}
                try { disk.close() } catch (_: Exception) {}
                try { link.close() } catch (_: Exception) {}
            }
            return Prepared(Uri.parse(proxy.url(ext)), subs = subs, closer = closer)
        } catch (error: Exception) {
            try { link.close() } catch (_: Exception) {}
            throw error
        }
    }

    private fun cacheSubs(disk: com.hierynomus.smbj.share.DiskShare, paths: List<String>): List<Uri> {
        if (paths.isEmpty()) return emptyList()
        val dir = File(cacheDir, "subs")
        dir.deleteRecursively()
        dir.mkdirs()
        val out = mutableListOf<Uri>()
        for (path in paths.take(8)) {
            try {
                val name = path.substringAfterLast('\\').substringAfterLast('/').ifBlank { "sub.srt" }
                val dest = File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                val remote = SmbLink.openRead(disk, path)
                try {
                    FileOutputStream(dest).use { stream ->
                        val buf = ByteArray(64 * 1024)
                        var offset = 0L
                        while (offset < 8L * 1024 * 1024) {
                            val n = remote.read(buf, offset)
                            if (n <= 0) break
                            stream.write(buf, 0, n)
                            offset += n
                        }
                    }
                } finally {
                    remote.close()
                }
                out += Uri.fromFile(dest)
            } catch (_: Exception) {
            }
        }
        return out
    }

    private fun onVlc(type: Int, buffering: Float, time: Long) {
        val mp = player ?: return
        if (type != MediaPlayer.Event.TimeChanged && type != MediaPlayer.Event.PositionChanged) {
            Trace.i("Player", "vlc ${vlcEventName(type)} buffer=$buffering time=$time length=${mp.length}")
        }
        when (type) {
            MediaPlayer.Event.Buffering -> {
                binding.buffer.visibility = if (buffering < 99f) View.VISIBLE else View.GONE
            }
            MediaPlayer.Event.Playing -> {
                binding.buffer.visibility = View.GONE
                binding.error.visibility = View.GONE
                started = true
                binding.play.text = "Pause"
                if (!seekApplied && resumeAt >= 1_500L) {
                    seekApplied = true
                    mp.setTime(resumeAt)
                }
                applyTracks(mp)
                updateTime()
            }
            MediaPlayer.Event.Paused -> binding.play.text = "Play"
            MediaPlayer.Event.TimeChanged -> {
                if (!scrubbing) updateTime(time)
                maybeSave(time)
            }
            MediaPlayer.Event.LengthChanged -> {
                val length = mp.length
                if (length > 0) duration = length
                updateTime()
            }
            MediaPlayer.Event.EncounteredError -> {
                Trace.e("Player", "LibVLC reported an error for ${request?.path}")
                showError("This file didn't start. The codec or the connection failed.")
            }
            MediaPlayer.Event.EndReached -> {
                if (ended) return
                ended = true
                handler.post {
                    try { mp.stop() } catch (_: Exception) {}
                    request?.let { req ->
                        val length = mp.length.takeIf { it > 0 } ?: duration
                        if (length > 0) {
                            App.from(this).resumes.commit(
                                req.copy(audioTrack = audioId, spuTrack = spuId),
                                length,
                                length,
                                false,
                            )
                        }
                    }
                    finish()
                }
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected -> applyTracks(mp)
        }
    }

    private fun applyTracks(mp: MediaPlayer) {
        if (tracksApplied) return
        if (audioId == PlayRequest.UNSET && spuId == PlayRequest.UNSET) {
            tracksApplied = true
            return
        }
        var ok = true
        if (audioId != PlayRequest.UNSET) ok = mp.setAudioTrack(audioId) && ok
        if (spuId != PlayRequest.UNSET) ok = mp.setSpuTrack(spuId) && ok
        if (ok) tracksApplied = true
    }

    private fun updateTime(time: Long = player?.time ?: 0L) {
        val length = player?.length ?: 0L
        if (length > 0) duration = length
        val shown = time.coerceAtLeast(0)
        binding.position.text = formatTime(shown)
        binding.duration.text = formatTime(duration.coerceAtLeast(0))
        if (!scrubbing && duration > 0) {
            binding.seek.progress = ((shown * 1000) / duration).toInt().coerceIn(0, 1000)
        }
    }

    private fun maybeSave(time: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSave < 5_000) return
        lastSave = now
        persist(time, allowDeleteStart = false)
    }

    private fun persist(position: Long, allowDeleteStart: Boolean) {
        val req = request ?: return
        if (!started && position <= 0) return
        val length = player?.length?.takeIf { it > 0 } ?: duration
        App.from(this).resumes.commit(
            req.copy(audioTrack = audioId, spuTrack = spuId),
            position,
            length,
            allowDeleteStart,
        )
    }

    private fun toggle() {
        val mp = player ?: return
        if (mp.isPlaying) mp.pause() else mp.play()
        showChrome()
    }

    private fun seekBy(delta: Long) {
        val mp = player ?: return
        val now = mp.time.coerceAtLeast(0)
        val length = mp.length
        var next = now + delta
        next = if (length > 0) next.coerceIn(0, length) else next.coerceAtLeast(0)
        mp.setTime(next)
        flash(next)
        updateTime(next)
        showChrome()
    }

    private fun startOver() {
        player?.setTime(0)
        resumeAt = 0
        binding.resumeBanner.visibility = View.GONE
        flash(0)
        updateTime(0)
        persist(0, allowDeleteStart = true)
        showChrome()
    }

    private fun cycleSpeed() {
        val mp = player ?: return
        speedIndex = (speedIndex + 1) % speeds.size
        val speed = speeds[speedIndex]
        mp.rate = speed
        binding.speed.text = if (speed == 1f) "Speed" else String.format(Locale.US, "%.2gx", speed)
        showChrome()
    }

    private fun cycleRatio() {
        val mp = player ?: return
        ratioIndex = (ratioIndex + 1) % ratios.size
        mp.setAspectRatio(ratios[ratioIndex])
        mp.scale = 0f
        binding.ratio.text = ratioLabels[ratioIndex]
        showChrome()
    }

    private fun pickAudio() {
        val mp = player ?: return
        val tracks = mp.audioTracks
        if (tracks.isNullOrEmpty()) {
            toast("No audio tracks")
            return
        }
        pick("Audio", tracks, mp.audioTrack) { id ->
            audioId = id
            mp.setAudioTrack(id)
            tracksApplied = true
        }
    }

    private fun pickSubs() {
        val mp = player ?: return
        val tracks = mp.spuTracks
        if (tracks.isNullOrEmpty()) {
            toast("No subtitles")
            return
        }
        pick("Subtitles", tracks, mp.spuTrack) { id ->
            spuId = id
            mp.setSpuTrack(id)
            tracksApplied = true
        }
    }

    private fun pick(
        title: String,
        tracks: Array<MediaPlayer.TrackDescription>,
        current: Int,
        apply: (Int) -> Unit,
    ) {
        val names = tracks.map { it.name ?: "Track ${it.id}" }.toTypedArray()
        val checked = tracks.indexOfFirst { it.id == current }.let { if (it < 0) 0 else it }
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle(title)
            .setSingleChoiceItems(names, checked) { dialog, which ->
                apply(tracks[which].id)
                dialog.dismiss()
                showChrome()
            }
            .show()
    }

    private fun flash(time: Long) {
        binding.flash.text = formatTime(time)
        binding.flash.visibility = View.VISIBLE
        handler.removeCallbacks(hideFlash)
        handler.postDelayed(hideFlash, 700)
    }

    private fun showChrome() {
        chrome = true
        binding.topBar.visibility = View.VISIBLE
        binding.bottomBar.visibility = View.VISIBLE
        binding.scrimTop.visibility = View.VISIBLE
        binding.scrimBottom.visibility = View.VISIBLE
        handler.removeCallbacks(hideChrome)
        handler.postDelayed(hideChrome, 4_500)
        handler.removeCallbacks(clock)
        clock.run()
    }

    private fun hideChrome() {
        if (scrubbing) return
        chrome = false
        picking = false
        onSeek = false
        clearMarks()
        binding.topBar.visibility = View.GONE
        binding.bottomBar.visibility = View.GONE
        binding.scrimTop.visibility = View.GONE
        binding.scrimBottom.visibility = View.GONE
        handler.removeCallbacks(clock)
    }

    private fun armControls() {
        picking = true
        onSeek = false
        selectControl(controlIndex)
    }

    private fun selectControl(index: Int) {
        if (!::controls.isInitialized) return
        onSeek = false
        controlIndex = index.coerceIn(0, controls.lastIndex)
        controls.forEachIndexed { i, view -> view.isSelected = i == controlIndex }
        binding.seek.isSelected = false
        binding.position.setTextColor(ContextCompat.getColor(this, R.color.ivory))
    }

    private fun selectSeek() {
        if (!::controls.isInitialized) return
        onSeek = true
        controls.forEach { it.isSelected = false }
        binding.seek.isSelected = true
        binding.position.setTextColor(ContextCompat.getColor(this, R.color.amber))
    }

    private fun clearMarks() {
        if (!::controls.isInitialized) return
        controls.forEach { it.isSelected = false }
        binding.seek.isSelected = false
        binding.position.setTextColor(ContextCompat.getColor(this, R.color.ivory))
    }

    private fun moveControls(dx: Int, dy: Int) {
        if (onSeek) {
            when {
                dx < 0 -> seekBy(-10_000)
                dx > 0 -> seekBy(10_000)
                dy > 0 -> selectControl(controlIndex)
            }
            return
        }
        if (dy < 0 && controlIndex < 4) {
            selectSeek()
            return
        }
        val column = controlIndex % 4
        val row = controlIndex / 4
        selectControl((row + dy).coerceIn(0, 1) * 4 + (column + dx).coerceIn(0, 3))
    }

    private fun vlcEventName(type: Int): String = when (type) {
        MediaPlayer.Event.Opening -> "Opening"
        MediaPlayer.Event.Buffering -> "Buffering"
        MediaPlayer.Event.Playing -> "Playing"
        MediaPlayer.Event.Paused -> "Paused"
        MediaPlayer.Event.Stopped -> "Stopped"
        MediaPlayer.Event.EndReached -> "EndReached"
        MediaPlayer.Event.EncounteredError -> "EncounteredError"
        MediaPlayer.Event.LengthChanged -> "LengthChanged"
        MediaPlayer.Event.Vout -> "Vout"
        MediaPlayer.Event.ESAdded -> "ESAdded"
        MediaPlayer.Event.ESDeleted -> "ESDeleted"
        MediaPlayer.Event.ESSelected -> "ESSelected"
        else -> "event-$type"
    }

    private fun showError(message: String) {
        Trace.e("Player", "shown to user: $message")
        binding.buffer.visibility = View.GONE
        binding.error.visibility = View.VISIBLE
        binding.error.text = message
        showChrome()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE,
            -> {
                if (!picking) {
                    if (!chrome) showChrome()
                    toggle()
                    return true
                }
                showChrome()
                if (onSeek) toggle() else controls[controlIndex].performClick()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (picking && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    moveControls(-1, 0)
                    showChrome()
                    return true
                }
                if (event.repeatCount % 2 == 1) return true
                seekBy(-10_000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (picking && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    moveControls(1, 0)
                    showChrome()
                    return true
                }
                if (event.repeatCount % 2 == 1) return true
                seekBy(10_000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (!picking) {
                    showChrome()
                    armControls()
                    return true
                }
                moveControls(0, -1)
                showChrome()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                if (!picking) {
                    showChrome()
                    armControls()
                    return true
                }
                moveControls(0, 1)
                showChrome()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                finish()
                return true
            }
        }
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) showChrome()
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        if (player?.isPlaying == true) player?.pause()
        if (!ended) persist(player?.time ?: 0L, allowDeleteStart = true)
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (!ended) persist(player?.time ?: 0L, allowDeleteStart = true)
        try { player?.stop() } catch (_: Exception) {}
        try { player?.detachViews() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { lib?.release() } catch (_: Exception) {}
        player = null
        lib = null
        try { releaseTransport?.invoke() } catch (_: Exception) {}
        super.onDestroy()
    }

    private data class Prepared(
        val uri: Uri?,
        val fd: java.io.FileDescriptor? = null,
        val subs: List<Uri> = emptyList(),
        val closer: () -> Unit = {},
    )

    private fun ParcelFileDescriptor.closeQuietly() {
        try { close() } catch (_: Exception) {}
    }
}

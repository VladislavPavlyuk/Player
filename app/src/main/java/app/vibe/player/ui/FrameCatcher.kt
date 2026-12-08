package app.vibe.player.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.widget.FrameLayout
import app.vibe.player.log.Trace
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Hidden TextureView. The projector's working decoder is mediacodec_jni.
 * Direct rendering only fills a SurfaceView, which Android 6 cannot copy,
 * so direct rendering is off and the picture lands here.
 */
class FrameCatcher(host: FrameLayout) {
    private val texture: TextureView
    private val main = Handler(Looper.getMainLooper())
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var attached = false
    private var phase = 0
    private var token = 0
    private var altSec = 0
    private var pending: ((Bitmap?) -> Unit)? = null
    private var released = false

    init {
        val density = host.resources.displayMetrics.density
        val width = (320 * density).toInt().coerceAtLeast(320)
        val height = width * 9 / 16
        texture = TextureView(host.context)
        texture.layoutParams = FrameLayout.LayoutParams(width, height)
        texture.isOpaque = true
        host.addView(texture, 0)
    }

    fun grab(url: String, sec: Int, alt: Int): Bitmap? {
        if (released) return null
        val latch = CountDownLatch(1)
        val result = AtomicReference<Bitmap?>(null)
        main.post {
            if (released) {
                latch.countDown()
                return@post
            }
            try {
                start(url, sec, alt) { bmp ->
                    result.set(bmp)
                    latch.countDown()
                }
            } catch (error: Exception) {
                Trace.w("Poster", "shot start failed", error)
                latch.countDown()
            }
        }
        if (!latch.await(18, TimeUnit.SECONDS)) Trace.w("Poster", "shot wait elapsed $url")
        return result.get()
    }

    fun cancel() {
        main.post {
            if (released) return@post
            token++
            finish(null)
        }
    }

    fun shutdown() {
        main.post {
            released = true
            finish(null)
            val mp = player
            val vlc = lib
            player = null
            lib = null
            attached = false
            try {
                mp?.vlcVout?.detachViews()
            } catch (_: Exception) {
            }
            try {
                mp?.release()
            } catch (_: Exception) {
            }
            try {
                vlc?.release()
            } catch (_: Exception) {
            }
            (texture.parent as? FrameLayout)?.removeView(texture)
        }
    }

    private fun start(url: String, sec: Int, alt: Int, done: (Bitmap?) -> Unit) {
        val vlc = lib ?: LibVLC(
            texture.context.applicationContext,
            arrayListOf("--no-video-title-show", "--aout=none", "--no-stats"),
        ).also { lib = it }
        val mp = player ?: MediaPlayer(vlc).also { player = it }
        if (!attached) {
            val vout = mp.vlcVout
            vout.setVideoView(texture)
            vout.attachViews()
            attached = true
        }
        val width = texture.width.takeIf { it > 0 } ?: texture.layoutParams.width
        val height = texture.height.takeIf { it > 0 } ?: texture.layoutParams.height
        mp.vlcVout.setWindowSize(width, height)
        mp.setVolume(0)
        pending = done
        phase = 1
        altSec = alt
        val mine = ++token
        mp.setEventListener { event ->
            if (token != mine) return@setEventListener
            when (event.type) {
                MediaPlayer.Event.Vout, MediaPlayer.Event.Playing -> if (phase == 1) {
                    phase = 2
                    main.postDelayed({
                        if (token != mine || phase != 2) return@postDelayed
                        val early = snapshot()
                        if (early != null && !early.mostlyBlank()) {
                            Trace.i("Poster", "shot ${early.width}x${early.height} $url")
                            finish(early)
                        } else {
                            early?.recycle()
                            phase = 3
                            main.postDelayed({ if (token == mine) take(mp, url) }, 900)
                        }
                    }, 700)
                }
                MediaPlayer.Event.TimeChanged -> if (phase == 4) {
                    phase = 3
                    main.postDelayed({ if (token == mine) take(mp, url) }, 600)
                }
                MediaPlayer.Event.EncounteredError -> if (token == mine) {
                    Trace.w("Poster", "shot error $url")
                    finish(null)
                }
                MediaPlayer.Event.EndReached -> if (token == mine && phase != 0) {
                    Trace.w("Poster", "shot ended before a frame $url")
                    finish(null)
                }
            }
        }
        whenSurface(0) {
            if (released || token != mine) return@whenSurface
            open(vlc, mp, url, sec, mine)
        }
    }

    private fun whenSurface(attempt: Int, block: () -> Unit) {
        if (!texture.isAvailable && attempt < 25) {
            main.postDelayed({ whenSurface(attempt + 1, block) }, 60)
            return
        }
        if (!texture.isAvailable) Trace.w("Poster", "shot texture missing")
        block()
    }

    private fun open(vlc: LibVLC, mp: MediaPlayer, url: String, sec: Int, mine: Int) {
        val media = Media(vlc, Uri.parse(url))
        media.addOption(":no-audio")
        media.addOption(":no-spu")
        // Same decoder that plays on this projector. Direct rendering only
        // fills a SurfaceView, so it is off and the bytes reach the texture.
        media.addOption(":no-mediacodec-dr")
        media.addOption(":codec=mediacodec_jni,all")
        media.addOption(if (url.startsWith("file:")) ":file-caching=400" else ":network-caching=900")
        if (sec > 0) media.addOption(":start-time=$sec")
        mp.setMedia(media)
        media.release()
        mp.play()
        main.postDelayed({
            if (phase != 0 && token == mine) {
                Trace.w("Poster", "shot timed out $url")
                finish(null)
            }
        }, 12_000)
    }

    private fun take(mp: MediaPlayer, url: String) {
        if (phase == 0 || released) return
        val shot = snapshot()
        if (shot != null && !shot.mostlyBlank()) {
            Trace.i("Poster", "shot ${shot.width}x${shot.height} $url")
            finish(shot)
            return
        }
        shot?.recycle()
        if (phase != 5 && altSec > 0) {
            phase = 4
            try {
                mp.setTime(altSec * 1000L)
            } catch (_: Exception) {
                finish(null)
                return
            }
            phase = 5
            main.postDelayed({
                if (phase != 5) return@postDelayed
                val retry = snapshot()
                if (retry != null && !retry.mostlyBlank()) {
                    Trace.i("Poster", "shot ${retry.width}x${retry.height} $url")
                    finish(retry)
                } else {
                    retry?.recycle()
                    Trace.w("Poster", "shot blank $url")
                    finish(null)
                }
            }, 1_200)
            return
        }
        finish(null)
    }

    private fun snapshot(): Bitmap? {
        if (!texture.isAvailable) return null
        return try {
            texture.getBitmap(480, 270) ?: texture.bitmap
        } catch (error: Exception) {
            Trace.w("Poster", "shot bitmap failed", error)
            null
        }
    }

    private fun finish(bmp: Bitmap?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { finish(bmp) }
            return
        }
        if (phase == 0 && pending == null) return
        phase = 0
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        val done = pending
        pending = null
        done?.invoke(bmp)
    }
}

internal fun Bitmap.mostlyBlank(): Boolean {
    if (width < 2 || height < 2) return true
    val stepX = (width / 8).coerceAtLeast(1)
    val stepY = (height / 8).coerceAtLeast(1)
    var sum = 0L
    var count = 0
    var minL = 255
    var maxL = 0
    var y = 0
    while (y < height) {
        var x = 0
        while (x < width) {
            val color = getPixel(x, y)
            val r = (color shr 16) and 0xff
            val g = (color shr 8) and 0xff
            val b = color and 0xff
            val lum = (r + g + b) / 3
            if (lum < minL) minL = lum
            if (lum > maxL) maxL = lum
            sum += lum
            count++
            x += stepX
        }
        y += stepY
    }
    if (count == 0) return true
    val avg = sum / count
    return maxL - minL < 14 && avg < 40
}

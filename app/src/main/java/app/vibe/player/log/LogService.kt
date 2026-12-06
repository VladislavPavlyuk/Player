package app.vibe.player.log

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process

/**
 * Stays up with the process and writes a heartbeat so a silent exit still
 * leaves a last-seen line in vibe.log.
 */
class LogService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var beats = 0
    private val beat = object : Runnable {
        override fun run() {
            beats += 1
            Trace.i(
                "Service",
                "alive beat=$beats pid=${Process.myPid()} mem=${runtimeMemory()}"
            )
            handler.postDelayed(this, 5_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Trace.i("Service", "logging service created pid=${Process.myPid()}")
        handler.post(beat)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Trace.i("Service", "onStartCommand flags=$flags startId=$startId ${Trace.intent(intent)}")
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        Trace.i("Service", "logging service destroyed after $beats beats")
        Trace.flush()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun runtimeMemory(): String {
        val rt = Runtime.getRuntime()
        val used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val max = rt.maxMemory() / (1024 * 1024)
        return "${used}M/${max}M"
    }
}

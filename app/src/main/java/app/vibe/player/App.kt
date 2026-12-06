package app.vibe.player

import android.app.Application
import android.content.Context
import android.content.Intent
import app.vibe.player.data.ResumeRepository
import app.vibe.player.data.ServerStore
import app.vibe.player.log.BootFile
import app.vibe.player.log.LogService
import app.vibe.player.log.Trace

class App : Application() {
    lateinit var resumes: ResumeRepository
        private set
    lateinit var servers: ServerStore
        private set

    override fun attachBaseContext(base: Context) {
        BootFile.mark("attachBaseContext")
        super.attachBaseContext(base)
        try {
            Trace.install(this)
        } catch (error: Throwable) {
            BootFile.mark("Trace.install failed $error")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Trace.i("Boot", "Application.onCreate")
        try {
            resumes = ResumeRepository(this)
            servers = ServerStore(this)
            Trace.i("Boot", "resume and server stores ready")
        } catch (error: Throwable) {
            Trace.e("Boot", "store init failed", error)
            throw error
        }
        try {
            startService(Intent(this, LogService::class.java))
        } catch (error: Throwable) {
            Trace.e("Boot", "could not start logging service", error)
        }
    }

    companion object {
        const val TAG = "Vibe"

        init {
            BootFile.mark("process loaded")
        }

        fun from(context: Context): App = context.applicationContext as App
    }
}

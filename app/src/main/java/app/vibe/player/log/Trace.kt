package app.vibe.player.log

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.Log
import app.vibe.player.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes every line to logcat and to vibe.log, flushed immediately so a crash
 * still leaves the last message on disk.
 *
 * Copy this file off the projector:
 * /sdcard/Download/vibe.log
 */
object Trace {
    const val SAVE_PATH = "/sdcard/Download/vibe.log"
    private const val TAG = "Vibe"
    private val lock = Any()
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val files = LinkedHashSet<String>()
    @Volatile private var ready = false

    fun install(context: Context) {
        synchronized(lock) {
            if (ready) return
            val app = context.applicationContext
            remember(File(app.filesDir, "vibe.log"))
            try {
                app.getExternalFilesDir(null)?.let { remember(File(it, "vibe.log")) }
            } catch (_: Throwable) {
            }
            try {
                remember(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "vibe.log"))
            } catch (_: Throwable) {
            }
            BootFile.paths.forEach { remember(File(it)) }
            remember(File("/sdcard/Vibe/vibe.log"))
            ready = true
        }
        BootFile.mark("Trace.install")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            e("Crash", "uncaught on ${thread.name}", error)
            flush()
            previous?.uncaughtException(thread, error)
        }
        if (context is Application) watchActivities(context)
        banner(context)
    }

    fun paths(): List<String> = synchronized(lock) { files.toList() }

    fun refreshPublic() {
        synchronized(lock) {
            if (!ready) return
            try {
                remember(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "vibe.log"))
            } catch (_: Throwable) {
            }
            remember(File("/sdcard/Download/vibe.log"))
            remember(File("/sdcard/Vibe/vibe.log"))
        }
    }

    fun tail(maxLines: Int = 80): String {
        val file = File(SAVE_PATH).takeIf { it.exists() && it.length() > 0 }
            ?: synchronized(lock) {
                files.map { File(it) }.firstOrNull { it.exists() && it.length() > 0 }
            }
            ?: return "No log file yet.\nExpected:\n$SAVE_PATH\n${BootFile.lastFailure}"
        val lines = file.readLines().takeLast(maxLines)
        return buildString {
            append("File: ").append(file.absolutePath).append('\n')
            append("Size: ").append(file.length()).append(" bytes\n\n")
            lines.forEach { append(it).append('\n') }
        }
    }

    fun i(where: String, message: String) = write("I", where, message, null)
    fun w(where: String, message: String, error: Throwable? = null) = write("W", where, message, error)
    fun e(where: String, message: String, error: Throwable? = null) = write("E", where, message, error)

    fun intent(intent: Intent?): String {
        if (intent == null) return "intent=null"
        val extras = intent.extras?.keySet()?.joinToString { key ->
            val value = if (key == "pass") "*" else intent.extras?.get(key)
            "$key=$value"
        }.orEmpty()
        return "action=${intent.action} data=${intent.data} extras=[$extras]"
    }

    private fun banner(context: Context) {
        val abi = Build.SUPPORTED_ABIS?.joinToString().orEmpty()
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val natives = File(nativeDir).list()?.sorted()?.joinToString().orEmpty()
        i(
            "Boot",
            "Vibe ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) " +
                "sdk=${Build.VERSION.SDK_INT} release=${Build.VERSION.RELEASE} " +
                "model=${Build.MODEL} device=${Build.DEVICE} product=${Build.PRODUCT} " +
                "abi=[$abi] fingerprint=${Build.FINGERPRINT}"
        )
        i("Boot", "nativeLib=$nativeDir files=[$natives]")
        i("Boot", "log files: ${paths().joinToString(" | ").ifBlank { "none opened" }}")
        i("Boot", "save a copy from $SAVE_PATH")
    }

    private fun watchActivities(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                i("Life", "${activity.javaClass.simpleName} created ${intent(activity.intent)}")
            }

            override fun onActivityStarted(activity: Activity) {
                i("Life", "${activity.javaClass.simpleName} started")
            }

            override fun onActivityResumed(activity: Activity) {
                i("Life", "${activity.javaClass.simpleName} resumed")
            }

            override fun onActivityPaused(activity: Activity) {
                i("Life", "${activity.javaClass.simpleName} paused")
            }

            override fun onActivityStopped(activity: Activity) {
                i("Life", "${activity.javaClass.simpleName} stopped")
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                i("Life", "${activity.javaClass.simpleName} destroyed finishing=${activity.isFinishing}")
            }
        })
    }

    private fun write(level: String, where: String, message: String, error: Throwable?) {
        val thread = Thread.currentThread()
        val line = "${stamp.format(Date())} $level/$where tid=${thread.id} ${thread.name} | $message"
        Log.println(if (level == "E") Log.ERROR else if (level == "W") Log.WARN else Log.INFO, TAG, "$where $message")
        if (error != null) Log.e(TAG, where, error)
        val text = buildString {
            append(line).append('\n')
            if (error != null) {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                sw.toString().lineSequence().forEach { append("    ").append(it).append('\n') }
            }
        }
        BootFile.writeRaw(text)
    }

    fun flush() = Unit

    private fun remember(file: File) {
        files += file.absolutePath
        BootFile.add(file.absolutePath)
    }
}

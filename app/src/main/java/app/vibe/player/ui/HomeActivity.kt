package app.vibe.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import app.vibe.player.App
import app.vibe.player.R
import app.vibe.player.databinding.ActivityHomeBinding
import app.vibe.player.log.BootFile
import app.vibe.player.log.Trace

class HomeActivity : BaseActivity() {
    private lateinit var binding: ActivityHomeBinding
    private lateinit var adapter: ContinueAdapter
    private var focusedOnce = false
    private var opened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Trace.i("Home", "drawing home")
        try {
            binding = ActivityHomeBinding.inflate(layoutInflater)
            setContentView(binding.root)
        } catch (error: Throwable) {
            Trace.e("Home", "home layout failed", error)
            showCrash(error)
            return
        }
        binding.logPath.text = "Log  ${Trace.SAVE_PATH}"
        binding.logPath.setOnClickListener { showLog() }
        adapter = ContinueAdapter(
            onOpen = {
                Trace.i("Home", "continue ${it.request.title} kind=${it.request.kind} at=${it.positionMs}")
                startActivity(it.request.toIntent(this))
            },
            onClear = {
                Trace.i("Home", "clear resume ${it.request.key}")
                App.from(this).resumes.delete(it.request.key)
                bindContinue()
            },
        )
        binding.continueList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.continueList.adapter = adapter
        binding.internal.vibeFocus()
        binding.external.vibeFocus()
        binding.network.vibeFocus()
        binding.internal.setOnClickListener {
            Trace.i("Home", "open internal")
            BrowserActivity.openInternal(this)
        }
        binding.external.setOnClickListener {
            Trace.i("Home", "open external")
            BrowserActivity.openExternal(this)
        }
        binding.network.setOnClickListener {
            Trace.i("Home", "open network")
            startActivity(Intent(this, NetworkActivity::class.java))
        }
        binding.licenses.setOnClickListener { showLibraries() }
        opened = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            Trace.i("Home", "asking for storage so the log can be copied from Download")
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                7,
            )
        } else {
            Trace.refreshPublic()
            Trace.i("Home", "storage already granted files=${Trace.paths().joinToString()}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 7) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        Trace.i("Home", "storage permission granted=$granted results=${grantResults.toList()}")
        if (granted) {
            Trace.refreshPublic()
            Trace.i("Home", "public log files: ${Trace.paths().joinToString()}")
        }
    }

    private fun showCrash(error: Throwable) {
        val detail = buildString {
            var current: Throwable? = error
            while (current != null) {
                append(current.javaClass.name).append(": ").append(current.message).append('\n')
                current = current.cause
            }
        }
        BootFile.mark("home layout failed\n$detail")
        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(48, 48, 48, 48)
            this.text = "Play failed while opening.\n\n$detail\nLog file:\n${Trace.SAVE_PATH}\n${BootFile.lastFailure}"
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }

    private fun showLog() {
        Trace.i("Home", "show log tail")
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle(Trace.SAVE_PATH)
            .setMessage(Trace.tail())
            .setPositiveButton("Close", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        if (!opened) return
        bindContinue()
        if (!focusedOnce) {
            focusedOnce = true
            binding.internal.requestFocus()
        }
    }

    private fun bindContinue() {
        val recent = App.from(this).resumes.recent()
        Trace.i("Home", "continue row size=${recent.size}")
        adapter.submit(recent)
        val has = recent.isNotEmpty()
        binding.continueList.visibility = if (has) View.VISIBLE else View.GONE
        binding.continueEmpty.visibility = if (has) View.GONE else View.VISIBLE
    }

    private fun showLibraries() {
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle("Libraries")
            .setMessage(
                "Playback is LibVLC, LGPL-2.1.\n" +
                    "https://code.videolan.org/videolan/vlc-android\n\n" +
                    "SMB is SMBJ, Apache-2.0.\n" +
                    "https://github.com/hierynomus/smbj\n\n" +
                    "Outfit is under the SIL Open Font License."
            )
            .setPositiveButton("Close", null)
            .show()
    }
}

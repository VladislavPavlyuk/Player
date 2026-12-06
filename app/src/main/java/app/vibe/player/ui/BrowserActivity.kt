package app.vibe.player.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import app.vibe.player.App
import app.vibe.player.Entry
import app.vibe.player.EntryKind
import app.vibe.player.PlayRequest
import app.vibe.player.databinding.ActivityBrowserBinding
import app.vibe.player.externalVolumes
import app.vibe.player.friendly
import app.vibe.player.internalRoot
import app.vibe.player.isSub
import app.vibe.player.isVideo
import app.vibe.player.metaLine
import app.vibe.player.naturalCompare
import app.vibe.player.net.Dlna
import app.vibe.player.net.SmbLink
import app.vibe.player.log.Trace
import app.vibe.player.smbKey
import app.vibe.player.subMatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class BrowserActivity : BaseActivity() {
    private lateinit var binding: ActivityBrowserBinding
    private lateinit var mode: Mode
    private val stack = ArrayDeque<String>()
    private val crumbs = ArrayDeque<String>()
    private var host = ""
    private var share = ""
    private var user = ""
    private var pass = ""
    private var domain = ""
    private var control = ""
    private var askedPerm = false
    private var generation = 0
    private val adapter = EntryAdapter(::onClick) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        mode = Mode.valueOf(intent.getStringExtra(EXTRA_MODE) ?: Mode.INTERNAL.name)
        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        share = intent.getStringExtra(EXTRA_SHARE).orEmpty()
        user = intent.getStringExtra(EXTRA_USER).orEmpty()
        pass = intent.getStringExtra(EXTRA_PASS).orEmpty()
        domain = intent.getStringExtra(EXTRA_DOMAIN).orEmpty()
        control = intent.getStringExtra(EXTRA_CONTROL).orEmpty()
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.back.setOnClickListener { goBack() }
        binding.grant.setOnClickListener { askStorage() }
        when (mode) {
            Mode.INTERNAL -> stack.addLast(internalRoot().absolutePath)
            Mode.EXTERNAL -> Unit
            Mode.SMB -> stack.addLast(intent.getStringExtra(EXTRA_PATH).orEmpty())
            Mode.DLNA -> {
                stack.addLast(intent.getStringExtra(EXTRA_OBJECT).orEmpty().ifBlank { "0" })
                crumbs.addLast(intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "Library" })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if ((mode == Mode.INTERNAL || mode == Mode.EXTERNAL) && !storageGranted()) {
            if (!askedPerm) askStorage() else showNeedPermission()
            return
        }
        load()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERM) return
        if (storageGranted()) load() else showNeedPermission()
    }

    @Deprecated("Back is the remote key on GMUI 3.2")
    override fun onBackPressed() {
        goBack()
    }

    private fun askStorage() {
        askedPerm = true
        requestPermissions(
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            PERM,
        )
    }

    private fun storageGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun showNeedPermission() {
        binding.loading.visibility = View.GONE
        binding.error.visibility = View.VISIBLE
        binding.error.text = "Storage permission is off, so internal and USB libraries can't be read."
        binding.grant.visibility = View.VISIBLE
        binding.grant.setOnClickListener {
            if (askedPerm && !shouldShowRequestPermissionRationale(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            } else {
                askStorage()
            }
        }
    }

    private fun goBack() {
        if (!canPop(stack.toList())) {
            finish()
            return
        }
        stack.removeLast()
        if (mode == Mode.DLNA && crumbs.size > 1) crumbs.removeLast()
        load()
    }

    private fun canPop(snapshot: List<String>): Boolean = when (mode) {
        Mode.EXTERNAL -> snapshot.isNotEmpty()
        else -> snapshot.size > 1
    }

    private fun load() {
        val gen = ++generation
        val snapshot = stack.toList()
        val crumbSnap = crumbs.toList()
        Trace.i("Browse", "load mode=$mode stack=${snapshot.joinToString(" > ")}")
        binding.loading.visibility = View.VISIBLE
        binding.error.visibility = View.GONE
        binding.grant.visibility = View.GONE
        binding.heading.text = heading(snapshot, crumbSnap)
        binding.crumb.text = crumb(snapshot, crumbSnap)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { fetch(snapshot) }
            }
            if (gen != generation) return@launch
            binding.loading.visibility = View.GONE
            result.onSuccess { entries ->
                Trace.i("Browse", "loaded ${entries.size} rows mode=$mode")
                adapter.submit(entries)
                if (entries.isEmpty()) {
                    binding.error.visibility = View.VISIBLE
                    binding.error.text = "No videos in this folder."
                }
            }.onFailure { error ->
                Trace.e("Browse", "load failed mode=$mode", error)
                adapter.submit(emptyList())
                binding.error.visibility = View.VISIBLE
                binding.error.text = friendly(error)
            }
        }
    }

    private fun fetch(snapshot: List<String>): List<Entry> {
        val marks = App.from(this).resumes.positions()
        return when (mode) {
            Mode.INTERNAL -> localDir(File(snapshot.last()), snapshot, marks)
            Mode.EXTERNAL -> if (snapshot.isEmpty()) volumes() else localDir(File(snapshot.last()), snapshot, marks)
            Mode.SMB -> smbDir(snapshot.last(), snapshot, marks)
            Mode.DLNA -> dlnaDir(snapshot.last(), snapshot, marks)
        }
    }

    private fun volumes(): List<Entry> {
        val vols = externalVolumes(this)
        if (vols.isEmpty()) throw java.io.IOException("No USB drive or SD card is mounted.")
        return vols.map { volume ->
            Entry(
                kind = EntryKind.DIR,
                title = volume.name.ifBlank { "Drive" },
                meta = volume.absolutePath,
                path = volume.absolutePath,
            )
        }
    }

    private fun localDir(dir: File, snapshot: List<String>, marks: Map<String, Long>): List<Entry> {
        val files = dir.listFiles() ?: throw java.io.IOException("Can't read ${dir.absolutePath}")
        val entries = mutableListOf<Entry>()
        if (canPop(snapshot)) {
            entries += Entry(EntryKind.UP, "Up", dir.parentFile?.name.orEmpty(), "")
        }
        files.filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .forEach { folder ->
                entries += Entry(EntryKind.DIR, folder.name, "Folder", folder.absolutePath)
            }
        val subs = files.filter { it.isFile && isSub(it.name) }
        files.filter { it.isFile && isVideo(it.name) }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .forEach { movie ->
                val key = try {
                    movie.canonicalPath
                } catch (_: Exception) {
                    movie.absolutePath
                }
                val sidecars = subs.filter { subMatches(movie.name, it.name) }.map { it.absolutePath }
                val resume = marks[key] ?: marks[movie.absolutePath] ?: 0L
                entries += Entry(
                    kind = EntryKind.VIDEO,
                    title = movie.name,
                    meta = metaLine(movie.length(), resume),
                    path = key,
                    size = movie.length(),
                    resumeMs = resume,
                    subs = sidecars,
                )
            }
        return entries
    }

    private fun smbDir(path: String, snapshot: List<String>, marks: Map<String, Long>): List<Entry> {
        SmbLink(host, user, pass, domain).use { link ->
            link.disk(share).use { disk ->
                val listed = link.list(disk, path)
                val names = listed.map { it.fileName }.filter { it != "." && it != ".." }
                val entries = mutableListOf<Entry>()
                if (canPop(snapshot)) entries += Entry(EntryKind.UP, "Up", "", "")
                val dirs = listed.filter { it.fileName != "." && it.fileName != ".." && SmbLink.isDirectory(it) }
                    .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
                val files = listed.filter { it.fileName != "." && it.fileName != ".." && !SmbLink.isDirectory(it) }
                dirs.forEach { info ->
                    entries += Entry(EntryKind.DIR, info.fileName, "Folder", childPath(path, info.fileName))
                }
                val subs = files.filter { isSub(it.fileName) }
                files.filter { isVideo(it.fileName) }
                    .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
                    .forEach { info ->
                        val full = childPath(path, info.fileName)
                        val key = smbKey(user, host, share, full)
                        val sidecars = subs.filter { subMatches(info.fileName, it.fileName) }
                            .map { childPath(path, it.fileName) }
                        val resume = marks[key] ?: 0L
                        entries += Entry(
                            kind = EntryKind.VIDEO,
                            title = info.fileName,
                            meta = metaLine(info.endOfFile, resume),
                            path = full,
                            size = info.endOfFile,
                            resumeMs = resume,
                            subs = sidecars,
                        )
                    }
                if (names.isEmpty() && entries.none { it.kind == EntryKind.VIDEO || it.kind == EntryKind.DIR }) {
                    return emptyList()
                }
                return entries
            }
        }
    }

    private fun dlnaDir(objectId: String, snapshot: List<String>, marks: Map<String, Long>): List<Entry> {
        val nodes = Dlna.browse(control, objectId)
        val entries = mutableListOf<Entry>()
        if (canPop(snapshot)) entries += Entry(EntryKind.UP, "Up", "", "")
        nodes.forEach { node ->
            if (node.container) {
                val meta = if (node.childCount > 0) "${node.childCount}" else "Folder"
                entries += Entry(EntryKind.DIR, node.title, meta, node.id)
            } else if (!node.url.isNullOrBlank()) {
                val resume = marks[node.url] ?: 0L
                entries += Entry(
                    kind = EntryKind.VIDEO,
                    title = node.title,
                    meta = metaLine(node.size, resume),
                    path = node.url,
                    size = node.size,
                    resumeMs = resume,
                )
            }
        }
        return entries
    }

    private fun childPath(parent: String, name: String): String {
        val base = SmbLink.normalize(parent)
        return if (base.isEmpty()) name else "$base\\$name"
    }

    private fun onClick(entry: Entry) {
        when (entry.kind) {
            EntryKind.UP -> goBack()
            EntryKind.DIR -> {
                stack.addLast(entry.path)
                if (mode == Mode.DLNA) crumbs.addLast(entry.title)
                load()
            }
            EntryKind.VIDEO -> startActivity(playRequest(entry).toIntent(this))
            else -> Unit
        }
    }

    private fun playRequest(entry: Entry): PlayRequest = when (mode) {
        Mode.INTERNAL, Mode.EXTERNAL -> PlayRequest(
            key = entry.path,
            title = app.vibe.player.prettyTitle(entry.title),
            kind = "file",
            path = entry.path,
            size = entry.size,
            subs = entry.subs,
        )
        Mode.SMB -> PlayRequest(
            key = smbKey(user, host, share, entry.path),
            title = app.vibe.player.prettyTitle(entry.title),
            kind = "smb",
            path = entry.path,
            host = host,
            share = share,
            user = user,
            pass = pass,
            domain = domain,
            size = entry.size,
            subs = entry.subs,
        )
        Mode.DLNA -> PlayRequest(
            key = entry.path,
            title = entry.title,
            kind = "url",
            path = entry.path,
            size = entry.size,
        )
    }

    private fun heading(snapshot: List<String>, crumbSnap: List<String>): String = when (mode) {
        Mode.INTERNAL -> "Internal"
        Mode.EXTERNAL -> if (snapshot.isEmpty()) "External" else File(snapshot.last()).name
        Mode.SMB -> share.ifBlank { host }
        Mode.DLNA -> crumbSnap.firstOrNull() ?: "Library"
    }

    private fun crumb(snapshot: List<String>, crumbSnap: List<String>): String = when (mode) {
        Mode.INTERNAL, Mode.EXTERNAL -> if (snapshot.isEmpty()) "Drives" else snapshot.last()
        Mode.SMB -> "\\\\$host\\$share\\${snapshot.lastOrNull().orEmpty()}"
        Mode.DLNA -> crumbSnap.joinToString("   /   ")
    }

    enum class Mode { INTERNAL, EXTERNAL, SMB, DLNA }

    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_SHARE = "share"
        private const val EXTRA_USER = "user"
        private const val EXTRA_PASS = "pass"
        private const val EXTRA_DOMAIN = "domain"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_CONTROL = "control"
        private const val EXTRA_OBJECT = "objectId"
        private const val EXTRA_NAME = "name"
        private const val PERM = 21

        fun openInternal(context: Context) = start(context, Mode.INTERNAL)

        fun openExternal(context: Context) = start(context, Mode.EXTERNAL)

        fun openSmb(
            context: Context,
            host: String,
            share: String,
            user: String,
            pass: String,
            domain: String,
            path: String,
        ) {
            context.startActivity(
                Intent(context, BrowserActivity::class.java)
                    .putExtra(EXTRA_MODE, Mode.SMB.name)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_SHARE, share)
                    .putExtra(EXTRA_USER, user)
                    .putExtra(EXTRA_PASS, pass)
                    .putExtra(EXTRA_DOMAIN, domain)
                    .putExtra(EXTRA_PATH, path)
            )
        }

        fun openDlna(context: Context, name: String, control: String, objectId: String) {
            context.startActivity(
                Intent(context, BrowserActivity::class.java)
                    .putExtra(EXTRA_MODE, Mode.DLNA.name)
                    .putExtra(EXTRA_NAME, name)
                    .putExtra(EXTRA_CONTROL, control)
                    .putExtra(EXTRA_OBJECT, objectId)
            )
        }

        private fun start(context: Context, mode: Mode) {
            context.startActivity(
                Intent(context, BrowserActivity::class.java).putExtra(EXTRA_MODE, mode.name)
            )
        }
    }
}

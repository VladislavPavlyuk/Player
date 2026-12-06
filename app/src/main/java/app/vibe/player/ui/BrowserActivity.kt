package app.vibe.player.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.vibe.player.App
import app.vibe.player.Entry
import app.vibe.player.EntryKind
import app.vibe.player.PlayRequest
import app.vibe.player.R
import app.vibe.player.databinding.ActivityBrowserBinding
import app.vibe.player.externalVolumes
import app.vibe.player.folderArt
import app.vibe.player.formatSize
import app.vibe.player.formatTime
import app.vibe.player.friendly
import app.vibe.player.internalRoot
import app.vibe.player.isImage
import app.vibe.player.isSub
import app.vibe.player.isVideo
import app.vibe.player.naturalCompare
import app.vibe.player.net.Dlna
import app.vibe.player.net.SmbLink
import app.vibe.player.log.Trace
import app.vibe.player.posterFor
import app.vibe.player.prettyTitle
import app.vibe.player.smbKey
import app.vibe.player.Watch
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
    private var grid = false
    private var focused: Entry? = null
    private val prefs by lazy { getSharedPreferences("vibe.browser", MODE_PRIVATE) }
    private val adapter = EntryAdapter(::onClick, {}, ::options, ::showPreview, ::loadThumb)
    private val gaps = object : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
            val px = if (grid) (6 * resources.displayMetrics.density).toInt() else 0
            outRect.set(px, px, px, px)
        }
    }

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
        binding.list.adapter = adapter
        binding.list.addItemDecoration(gaps)
        binding.back.setOnClickListener { goBack() }
        binding.grant.setOnClickListener { askStorage() }
        binding.fileOptions.setOnClickListener { optionsOfFocused() }
        binding.viewList.setOnClickListener { if (grid) setGrid(false) }
        binding.viewGrid.setOnClickListener { if (!grid) setGrid(true) }
        binding.shotPlay.setOnClickListener {
            val entry = focused ?: return@setOnClickListener
            if (entry.kind == EntryKind.VIDEO) play(entry, false)
        }
        binding.shotRestart.setOnClickListener {
            val entry = focused ?: return@setOnClickListener
            if (entry.kind == EntryKind.VIDEO) play(entry, true)
        }
        binding.shotOpen.setOnClickListener {
            val entry = focused ?: return@setOnClickListener
            onClick(entry)
        }
        binding.shotOptions.setOnClickListener {
            val entry = focused ?: return@setOnClickListener
            options(entry)
        }
        grid = prefs.getBoolean("grid", false)
        applyLayout()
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

    override fun onStop() {
        Posters.close()
        super.onStop()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_INFO) {
            optionsOfFocused()
            return true
        }
        return super.onKeyDown(keyCode, event)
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
        focused = null
        resetPreview()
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
                fillDurations(gen, entries)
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
        val marks = App.from(this).resumes.watches()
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

    private fun localDir(dir: File, snapshot: List<String>, marks: Map<String, Watch>): List<Entry> {
        val files = dir.listFiles() ?: throw java.io.IOException("Can't read ${dir.absolutePath}")
        val images = files.filter { it.isFile && !it.name.startsWith(".") && isImage(it.name) }
            .map { it.name to it.absolutePath }
        val entries = mutableListOf<Entry>()
        if (canPop(snapshot)) {
            entries += Entry(EntryKind.UP, "Up", dir.parentFile?.name.orEmpty(), "")
        }
        files.filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedWith { a, b -> naturalCompare(a.name, b.name) }
            .forEach { folder ->
                val art = folderArt(folder).ifBlank { posterFor(folder.name, images) }
                entries += Entry(EntryKind.DIR, folder.name, "Folder", folder.absolutePath, poster = art)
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
                val watch = marks[key] ?: marks[movie.absolutePath]
                val known = Posters.duration(this, "vid:$key:${movie.length()}")
                entries += Entry(
                    kind = EntryKind.VIDEO,
                    title = movie.name,
                    meta = formatSize(movie.length()).ifBlank { "Video" },
                    path = key,
                    size = movie.length(),
                    resumeMs = watch?.positionMs ?: 0L,
                    subs = sidecars,
                    poster = posterFor(movie.name, images),
                    durationMs = maxOf(watch?.durationMs ?: 0L, known),
                )
            }
        return entries
    }

    private fun smbDir(path: String, snapshot: List<String>, marks: Map<String, Watch>): List<Entry> {
        SmbLink(host, user, pass, domain).use { link ->
            link.disk(share).use { disk ->
                val listed = link.list(disk, path)
                val names = listed.map { it.fileName }.filter { it != "." && it != ".." }
                val entries = mutableListOf<Entry>()
                if (canPop(snapshot)) entries += Entry(EntryKind.UP, "Up", "", "")
                val dirs = listed.filter { it.fileName != "." && it.fileName != ".." && SmbLink.isDirectory(it) }
                    .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
                val files = listed.filter { it.fileName != "." && it.fileName != ".." && !SmbLink.isDirectory(it) }
                val images = files.filter { isImage(it.fileName) }
                    .map { it.fileName to childPath(path, it.fileName) }
                dirs.forEach { info ->
                    entries += Entry(
                        EntryKind.DIR,
                        info.fileName,
                        "Folder",
                        childPath(path, info.fileName),
                        poster = posterFor(info.fileName, images),
                    )
                }
                val subs = files.filter { isSub(it.fileName) }
                files.filter { isVideo(it.fileName) }
                    .sortedWith { a, b -> naturalCompare(a.fileName, b.fileName) }
                    .forEach { info ->
                        val full = childPath(path, info.fileName)
                        val key = smbKey(user, host, share, full)
                        val sidecars = subs.filter { subMatches(info.fileName, it.fileName) }
                            .map { childPath(path, it.fileName) }
                        val watch = marks[key]
                        val known = Posters.duration(this, "smbvid:$host/$share/$full:${info.endOfFile}")
                        entries += Entry(
                            kind = EntryKind.VIDEO,
                            title = info.fileName,
                            meta = formatSize(info.endOfFile).ifBlank { "Video" },
                            path = full,
                            size = info.endOfFile,
                            resumeMs = watch?.positionMs ?: 0L,
                            subs = sidecars,
                            poster = posterFor(info.fileName, images),
                            durationMs = maxOf(watch?.durationMs ?: 0L, known),
                        )
                    }
                if (names.isEmpty() && entries.none { it.kind == EntryKind.VIDEO || it.kind == EntryKind.DIR }) {
                    return emptyList()
                }
                return entries
            }
        }
    }

    private fun dlnaDir(objectId: String, snapshot: List<String>, marks: Map<String, Watch>): List<Entry> {
        val nodes = Dlna.browse(control, objectId)
        val entries = mutableListOf<Entry>()
        if (canPop(snapshot)) entries += Entry(EntryKind.UP, "Up", "", "")
        nodes.forEach { node ->
            if (node.container) {
                val meta = if (node.childCount > 0) "${node.childCount}" else "Folder"
                entries += Entry(EntryKind.DIR, node.title, meta, node.id)
            } else if (!node.url.isNullOrBlank()) {
                val watch = marks[node.url]
                entries += Entry(
                    kind = EntryKind.VIDEO,
                    title = node.title,
                    meta = formatSize(node.size).ifBlank { "Video" },
                    path = node.url,
                    size = node.size,
                    resumeMs = watch?.positionMs ?: 0L,
                    durationMs = watch?.durationMs ?: 0L,
                )
            }
        }
        return entries
    }

    private fun childPath(parent: String, name: String): String {
        val base = SmbLink.normalize(parent)
        return if (base.isEmpty()) name else "$base\\$name"
    }

    private fun setGrid(enabled: Boolean) {
        grid = enabled
        prefs.edit().putBoolean("grid", enabled).apply()
        applyLayout()
    }

    private fun applyLayout() {
        val density = resources.displayMetrics.density
        val previewPx = if (grid) 0 else (280 * density).toInt()
        val span = ((resources.displayMetrics.widthPixels - previewPx - 56 * density) / (210 * density))
            .toInt()
            .coerceIn(2, 6)
        binding.list.layoutManager = if (grid) GridLayoutManager(this, span) else LinearLayoutManager(this)
        binding.preview.visibility = if (grid) View.GONE else View.VISIBLE
        adapter.grid = grid
        adapter.notifyDataSetChanged()
        binding.list.invalidateItemDecorations()
        val amber = ContextCompat.getColor(this, R.color.amber)
        val ivory = ContextCompat.getColor(this, R.color.ivory)
        binding.viewList.setTextColor(if (grid) ivory else amber)
        binding.viewGrid.setTextColor(if (grid) amber else ivory)
    }

    private fun loadThumb(entry: Entry, image: ImageView) {
        val mark = (image.parent as? android.view.ViewGroup)?.findViewById<android.widget.TextView>(R.id.mark)
        val spec = specFor(entry)
        image.setImageDrawable(null)
        image.visibility = View.GONE
        mark?.visibility = View.VISIBLE
        if (spec == null) return
        Posters.load(this, image, spec) { bmp ->
            if (isDestroyed) return@load
            image.setImageBitmap(bmp)
            image.visibility = View.VISIBLE
            mark?.visibility = View.GONE
        }
    }

    private fun fillDurations(gen: Int, entries: List<Entry>) {
        entries.forEach { entry ->
            if (entry.kind != EntryKind.VIDEO || entry.durationMs > 0L) return@forEach
            val spec = durationSpec(entry) ?: return@forEach
            Posters.ensureDuration(this, spec) { ms ->
                if (gen != generation || isDestroyed) return@ensureDuration
                adapter.updateDuration(entry.path, ms)
            }
        }
    }

    private fun durationSpec(entry: Entry): Posters.Spec? = when (mode) {
        Mode.INTERNAL, Mode.EXTERNAL -> Posters.Spec(
            key = "vid:${entry.path}:${entry.size}",
            localVideo = entry.path,
        )
        Mode.SMB -> Posters.Spec(
            key = "smbvid:$host/$share/${entry.path}:${entry.size}",
            smbMedia = Posters.SmbPoster(host, share, user, pass, domain, entry.path, entry.size),
        )
        Mode.DLNA -> null
    }

    private fun specFor(entry: Entry): Posters.Spec? {
        if (entry.kind != EntryKind.VIDEO && entry.kind != EntryKind.DIR) return null
        return when (mode) {
            Mode.INTERNAL, Mode.EXTERNAL -> when {
                entry.poster.isNotBlank() -> Posters.Spec(key = "img:${entry.poster}", localImage = entry.poster)
                entry.kind == EntryKind.VIDEO -> Posters.Spec(
                    key = "vid:${entry.path}:${entry.size}",
                    localVideo = entry.path,
                )
                else -> null
            }
            Mode.SMB -> if (entry.poster.isBlank()) {
                null
            } else {
                Posters.Spec(
                    key = "smb:$host/$share/${entry.poster}",
                    smb = Posters.SmbPoster(host, share, user, pass, domain, entry.poster),
                )
            }
            Mode.DLNA -> null
        }
    }

    private fun showPreview(entry: Entry) {
        focused = entry
        val video = entry.kind == EntryKind.VIDEO
        val folder = entry.kind == EntryKind.DIR || entry.kind == EntryKind.UP
        binding.shot.setImageDrawable(null)
        binding.shot.visibility = View.GONE
        binding.shotMark.visibility = View.VISIBLE
        binding.shotMark.text = when (entry.kind) {
            EntryKind.VIDEO -> monogram(prettyTitle(entry.title))
            EntryKind.DIR -> "DIR"
            EntryKind.UP -> "UP"
            else -> "Play"
        }
        binding.shotFrame.setBackgroundColor(
            if (video || entry.kind == EntryKind.DIR) washFor(entry.title)
            else ContextCompat.getColor(this, R.color.panel),
        )
        binding.shotTitle.text = if (video) prettyTitle(entry.title) else entry.title
        val subs = if (entry.subs.isNotEmpty()) "   /   Subs ${entry.subs.size}" else ""
        binding.shotMeta.text = entry.meta + subs
        binding.shotPath.text = entry.path
        binding.shotPlay.visibility = if (video) View.VISIBLE else View.GONE
        binding.shotRestart.visibility = if (video && entry.resumeMs >= 1_500L) View.VISIBLE else View.GONE
        binding.shotOpen.visibility = if (folder) View.VISIBLE else View.GONE
        binding.shotOptions.visibility = if (video || entry.kind == EntryKind.DIR) View.VISIBLE else View.GONE
        val spec = specFor(entry) ?: return
        Posters.load(this, binding.shot, spec, onDuration = { ms ->
            if (isDestroyed || focused !== entry || ms <= 0L) return@load
            binding.shotMeta.text = entry.meta + subs + "   /   " + formatTime(ms)
        }) { bmp ->
            if (isDestroyed || focused !== entry) return@load
            binding.shot.setImageBitmap(bmp)
            binding.shot.visibility = View.VISIBLE
            binding.shotMark.visibility = View.GONE
        }
    }

    private fun resetPreview() {
        binding.shot.setImageDrawable(null)
        binding.shot.visibility = View.GONE
        binding.shotMark.visibility = View.VISIBLE
        binding.shotMark.text = "Play"
        binding.shotFrame.setBackgroundColor(ContextCompat.getColor(this, R.color.panel))
        binding.shotTitle.text = "Preview"
        binding.shotMeta.text = "Focus a file or folder."
        binding.shotPath.text = ""
        binding.shotPlay.visibility = View.GONE
        binding.shotRestart.visibility = View.GONE
        binding.shotOpen.visibility = View.GONE
        binding.shotOptions.visibility = View.GONE
    }

    private fun optionsOfFocused() {
        val entry = focused
        if (entry == null || (entry.kind != EntryKind.VIDEO && entry.kind != EntryKind.DIR)) {
            binding.error.visibility = View.VISIBLE
            binding.error.text = "Focus a file or folder, then Options."
            return
        }
        binding.error.visibility = View.GONE
        options(entry)
    }

    private fun options(entry: Entry) {
        focused = entry
        showPreview(entry)
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        when (entry.kind) {
            EntryKind.VIDEO -> {
                actions += "Play" to { play(entry, false) }
                if (entry.resumeMs >= 1_500L) {
                    actions += "Play from start" to { play(entry, true) }
                    actions += "Forget position" to {
                        App.from(this).resumes.delete(playRequest(entry).key)
                        load()
                    }
                }
            }
            EntryKind.DIR -> actions += "Open" to { onClick(entry) }
            else -> return
        }
        actions += "Details" to { details(entry) }
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle(if (entry.kind == EntryKind.VIDEO) prettyTitle(entry.title) else entry.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()
    }

    private fun details(entry: Entry) {
        val spec = specFor(entry)
        val duration = if (spec == null) 0L else Posters.duration(this, spec.key)
        val text = buildString {
            append(entry.title).append("\n\n")
            if (entry.kind == EntryKind.DIR) append("Folder\n")
            val size = formatSize(entry.size)
            if (size.isNotEmpty()) append("Size  ").append(size).append('\n')
            if (duration > 0L) append("Length  ").append(formatTime(duration)).append('\n')
            if (entry.resumeMs >= 1_500L) append("Resume  ").append(formatTime(entry.resumeMs)).append('\n')
            if (entry.subs.isNotEmpty()) append("Subtitles  ").append(entry.subs.size).append('\n')
            if (entry.poster.isNotBlank()) append("Preview image\n")
            append('\n').append(entry.path.ifBlank { "—" })
        }
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle("Details")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun play(entry: Entry, fromStart: Boolean) {
        val request = playRequest(entry)
        if (fromStart) App.from(this).resumes.delete(request.key)
        startActivity(request.toIntent(this))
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

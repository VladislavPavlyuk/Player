package app.vibe.player.ui

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import app.vibe.player.App
import app.vibe.player.Entry
import app.vibe.player.EntryKind
import app.vibe.player.PlayRequest
import app.vibe.player.R
import app.vibe.player.Server
import app.vibe.player.databinding.ActivityNetworkBinding
import app.vibe.player.friendly
import app.vibe.player.isVideo
import app.vibe.player.log.Trace
import app.vibe.player.net.Dlna
import app.vibe.player.net.NetScan
import app.vibe.player.net.SmbLink
import app.vibe.player.parseSmb
import app.vibe.player.prettyTitle
import app.vibe.player.smbKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NetworkActivity : BaseActivity() {
    private lateinit var binding: ActivityNetworkBinding
    private val adapter = EntryAdapter(::onClick, ::onRemove)
    private var discovered = emptyList<Entry>()
    private var scanning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNetworkBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        binding.url.setText(App.from(this).servers.lastUrl)
        binding.back.setOnClickListener { finish() }
        binding.add.setOnClickListener { ServerDialog.show(this) { connect(it) } }
        binding.scan.setOnClickListener { scan() }
        binding.playUrl.setOnClickListener { playUrl() }
        binding.url.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                playUrl()
                true
            } else false
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val rows = mutableListOf<Entry>()
        val saved = App.from(this).servers.servers()
        if (saved.isNotEmpty()) {
            rows += Entry(EntryKind.HEADER, "Saved", "", "")
            saved.forEach { server ->
                val who = server.user.ifBlank { "guest" }
                rows += Entry(EntryKind.SERVER, server.label(), "$who    ${server.host}", server.id)
            }
        }
        rows += discovered
        adapter.submit(rows)
    }

    private fun onClick(entry: Entry) {
        when (entry.kind) {
            EntryKind.SERVER -> {
                val server = App.from(this).servers.servers().firstOrNull { it.id == entry.path } ?: return
                connect(server)
            }
            EntryKind.HOST -> ServerDialog.show(this, Server(host = entry.path)) { connect(it) }
            EntryKind.DLNA -> {
                if (!entry.path.startsWith("http")) {
                    binding.status.text = "This NAS announces DLNA, but Media Streaming is off. Add it as an SMB server."
                    return
                }
                BrowserActivity.openDlna(this, entry.title, entry.path, "0")
            }
            else -> Unit
        }
    }

    private fun onRemove(entry: Entry) {
        if (entry.kind != EntryKind.SERVER) return
        App.from(this).servers.delete(entry.path)
        render()
    }

    private fun connect(server: Server) {
        Trace.i("Net", "connect host=${server.host} share=${server.share} user=${server.user.ifBlank { "guest" }}")
        binding.loading.visibility = View.VISIBLE
        binding.status.text = "Connecting to ${server.host}"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    SmbLink(server.host, server.user, server.pass, server.domain).use { link ->
                        link.probeShares(server.share)
                    }
                }
            }
            binding.loading.visibility = View.GONE
            result.onSuccess { shares ->
                Trace.i("Net", "shares on ${server.host}: ${shares.joinToString()}")
                when {
                    shares.isEmpty() -> {
                        App.from(this@NetworkActivity).servers.upsert(server)
                        binding.status.text = "Signed in, but no share opened. On a QNAP try Public or Multimedia."
                    }
                    shares.size == 1 -> {
                        App.from(this@NetworkActivity).servers.upsert(server.copy(share = shares[0]))
                        BrowserActivity.openSmb(
                            this@NetworkActivity,
                            server.host,
                            shares[0],
                            server.user,
                            server.pass,
                            server.domain,
                            "",
                        )
                    }
                    else -> pickShare(server, shares)
                }
                render()
            }.onFailure { error ->
                Trace.e("Net", "connect failed ${server.host}", error)
                binding.status.text = friendly(error)
            }
        }
    }

    private fun pickShare(server: Server, shares: List<String>) {
        AlertDialog.Builder(this, R.style.Theme_Vibe_Dialog)
            .setTitle("Share")
            .setItems(shares.toTypedArray()) { _, index ->
                val share = shares[index]
                App.from(this).servers.upsert(server.copy(share = share))
                BrowserActivity.openSmb(this, server.host, share, server.user, server.pass, server.domain, "")
            }
            .show()
    }

    private fun scan() {
        if (scanning) return
        Trace.i("Net", "scan started")
        scanning = true
        binding.scan.isEnabled = false
        binding.loading.visibility = View.VISIBLE
        binding.status.text = "Looking on this LAN"
        lifecycleScope.launch {
            val smb = async(Dispatchers.IO) {
                NetScan.smbHosts { done, total ->
                    runOnUiThread { binding.status.text = "SMB  $done / $total" }
                }
            }
            val dlna = async(Dispatchers.IO) { Dlna.discover(this@NetworkActivity) }
            val hosts = runCatching { smb.await() }.getOrDefault(emptyList())
            val servers = runCatching { dlna.await() }.getOrDefault(emptyList())
            val extra = mutableListOf<Entry>()
            if (hosts.isNotEmpty()) {
                extra += Entry(EntryKind.HEADER, "SMB on this LAN", "", "")
                hosts.forEach { extra += Entry(EntryKind.HOST, it, "Port 445 open", it) }
            }
            if (servers.isNotEmpty()) {
                extra += Entry(EntryKind.HEADER, "DLNA", "", "")
                servers.forEach { server ->
                    if (server.library) {
                        extra += Entry(EntryKind.DLNA, server.name, "Media server", server.controlUrl)
                    } else {
                        extra += Entry(EntryKind.DLNA, server.name, "No video library. Use SMB.", "")
                    }
                }
            }
            discovered = extra
            render()
            Trace.i("Net", "scan done smb=${hosts.size} [${hosts.joinToString()}] dlna=${servers.size} [${servers.joinToString { it.name }}]")
            binding.status.text = when {
                hosts.isEmpty() && servers.isEmpty() -> "Nothing answered. Add a server, or paste a link."
                else -> "${hosts.size} SMB    ${servers.size} DLNA"
            }
            scanning = false
            binding.scan.isEnabled = true
            binding.loading.visibility = View.GONE
        }
    }

    private fun playUrl() {
        val raw = binding.url.text.toString().trim()
        Trace.i("Net", "play url=$raw")
        if (raw.isBlank()) {
            binding.status.text = "Paste a link first."
            return
        }
        App.from(this).servers.lastUrl = raw
        val uri = Uri.parse(raw)
        if (uri.scheme.equals("smb", true)) {
            val target = parseSmb(uri)
            if (target == null || target.host.isBlank() || target.share.isBlank()) {
                binding.status.text = "That SMB link needs a host and a share."
                return
            }
            if (isVideo(target.name)) {
                startActivity(
                    PlayRequest(
                        key = smbKey(target.user, target.host, target.share, target.path),
                        title = prettyTitle(target.name),
                        kind = "smb",
                        path = target.path,
                        host = target.host,
                        share = target.share,
                        user = target.user,
                        pass = target.pass,
                    ).toIntent(this)
                )
            } else {
                BrowserActivity.openSmb(
                    this,
                    target.host,
                    target.share,
                    target.user,
                    target.pass,
                    "",
                    target.path,
                )
            }
            return
        }
        startActivity(
            PlayRequest(
                key = raw,
                title = prettyTitle(uri.lastPathSegment ?: raw),
                kind = "url",
                path = raw,
            ).toIntent(this)
        )
    }
}

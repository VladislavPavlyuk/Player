package app.vibe.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import app.vibe.player.ui.PlayerActivity

enum class EntryKind { HEADER, UP, DIR, VIDEO, SERVER, HOST, DLNA }

data class Entry(
    val kind: EntryKind,
    val title: String,
    val meta: String,
    val path: String,
    val size: Long = -1L,
    val resumeMs: Long = 0L,
    val subs: List<String> = emptyList(),
    val poster: String = "",
    val durationMs: Long = 0L,
)

data class Watch(
    val positionMs: Long,
    val durationMs: Long,
)

data class Server(
    val id: String = "",
    val host: String,
    val share: String = "",
    val user: String = "",
    val pass: String = "",
    val domain: String = "",
) {
    fun label(): String = if (share.isBlank()) host else "$host  /  $share"
}

data class PlayRequest(
    val key: String,
    val title: String,
    val kind: String,
    val path: String,
    val host: String = "",
    val share: String = "",
    val user: String = "",
    val pass: String = "",
    val domain: String = "",
    val size: Long = -1L,
    val subs: List<String> = emptyList(),
    val audioTrack: Int = UNSET,
    val spuTrack: Int = UNSET,
) {
    fun toIntent(context: Context): Intent = Intent(context, PlayerActivity::class.java).apply {
        putExtra(EXTRA_KEY, key)
        putExtra(EXTRA_TITLE, title)
        putExtra(EXTRA_KIND, kind)
        putExtra(EXTRA_PATH, path)
        putExtra(EXTRA_HOST, host)
        putExtra(EXTRA_SHARE, share)
        putExtra(EXTRA_USER, user)
        putExtra(EXTRA_PASS, pass)
        putExtra(EXTRA_DOMAIN, domain)
        putExtra(EXTRA_SIZE, size)
        putStringArrayListExtra(EXTRA_SUBS, ArrayList(subs))
        putExtra(EXTRA_AUDIO, audioTrack)
        putExtra(EXTRA_SPU, spuTrack)
    }

    companion object {
        const val UNSET = -2
        private const val EXTRA_KEY = "key"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_SHARE = "share"
        private const val EXTRA_USER = "user"
        private const val EXTRA_PASS = "pass"
        private const val EXTRA_DOMAIN = "domain"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_SUBS = "subs"
        private const val EXTRA_AUDIO = "audio"
        private const val EXTRA_SPU = "spu"

        fun from(intent: Intent): PlayRequest = PlayRequest(
            key = intent.getStringExtra(EXTRA_KEY).orEmpty(),
            title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Video" },
            kind = intent.getStringExtra(EXTRA_KIND).orEmpty(),
            path = intent.getStringExtra(EXTRA_PATH).orEmpty(),
            host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
            share = intent.getStringExtra(EXTRA_SHARE).orEmpty(),
            user = intent.getStringExtra(EXTRA_USER).orEmpty(),
            pass = intent.getStringExtra(EXTRA_PASS).orEmpty(),
            domain = intent.getStringExtra(EXTRA_DOMAIN).orEmpty(),
            size = intent.getLongExtra(EXTRA_SIZE, -1L),
            subs = intent.getStringArrayListExtra(EXTRA_SUBS) ?: emptyList(),
            audioTrack = intent.getIntExtra(EXTRA_AUDIO, UNSET),
            spuTrack = intent.getIntExtra(EXTRA_SPU, UNSET),
        )

        fun fromExternal(uri: Uri): PlayRequest? {
            return when (uri.scheme?.lowercase()) {
                "smb" -> {
                    val target = parseSmb(uri) ?: return null
                    if (!isVideo(target.name)) return null
                    PlayRequest(
                        key = smbKey(target.user, target.host, target.share, target.path),
                        title = prettyTitle(target.name),
                        kind = "smb",
                        path = target.path,
                        host = target.host,
                        share = target.share,
                        user = target.user,
                        pass = target.pass,
                    )
                }
                "file" -> {
                    val path = uri.path ?: return null
                    val file = java.io.File(path)
                    PlayRequest(
                        key = path,
                        title = prettyTitle(file.name),
                        kind = "file",
                        path = path,
                        size = if (file.exists()) file.length() else -1L,
                    )
                }
                "content" -> PlayRequest(
                    key = uri.toString(),
                    title = prettyTitle(uri.lastPathSegment ?: "Video"),
                    kind = "content",
                    path = uri.toString(),
                )
                else -> PlayRequest(
                    key = uri.toString(),
                    title = prettyTitle(uri.lastPathSegment ?: "Stream"),
                    kind = "url",
                    path = uri.toString(),
                )
            }
        }
    }
}

data class Resume(
    val request: PlayRequest,
    val positionMs: Long,
    val durationMs: Long,
)

data class SmbTarget(
    val host: String,
    val user: String,
    val pass: String,
    val share: String,
    val path: String,
    val name: String,
)

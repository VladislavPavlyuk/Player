package app.vibe.player.net

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import app.vibe.player.log.Trace
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class SmbLink(
    host: String,
    private val user: String,
    private val pass: String,
    private val domain: String,
) : AutoCloseable {
    private val client: SMBClient
    private val connection: com.hierynomus.smbj.connection.Connection
    private val session: com.hierynomus.smbj.session.Session
    private val hostName: String
    private val port: Int

    init {
        val raw = host.trim()
        val colon = raw.lastIndexOf(':')
        if (colon > 0 && raw.substring(colon + 1).all { it.isDigit() }) {
            hostName = raw.substring(0, colon)
            port = raw.substring(colon + 1).toInt()
        } else {
            hostName = raw
            port = 445
        }
        client = SMBClient(CONFIG)
        val primary = if (user.isBlank()) {
            AuthenticationContext.guest()
        } else {
            AuthenticationContext(user, pass.toCharArray(), domain)
        }
        Trace.i("SMB", "connecting $hostName:$port user=${user.ifBlank { "guest" }}")
        val opened = openSession(primary)
        connection = opened.first
        session = opened.second
        Trace.i("SMB", "session open $hostName:$port")
    }

    private fun openSession(primary: AuthenticationContext): Pair<com.hierynomus.smbj.connection.Connection, com.hierynomus.smbj.session.Session> {
        val first = client.connect(hostName, port)
        try {
            return first to first.authenticate(primary)
        } catch (error: Exception) {
            try {
                first.close()
            } catch (_: Exception) {
            }
            if (user.isNotBlank()) throw error
            val retry = client.connect(hostName, port)
            try {
                return retry to retry.authenticate(AuthenticationContext.anonymous())
            } catch (anonymous: Exception) {
                try {
                    retry.close()
                } catch (_: Exception) {
                }
                throw error
            }
        }
    }

    fun disk(share: String): DiskShare {
        val name = share.trim().trim('/', '\\')
        if (name.isBlank()) throw IOException("Share name is empty")
        val opened = session.connectShare(name)
        if (opened !is DiskShare) {
            opened.close()
            throw IOException("$name is not a folder share")
        }
        return opened
    }

    fun list(share: DiskShare, path: String): List<FileIdBothDirectoryInformation> {
        val normalized = normalize(path)
        return try {
            if (normalized.isEmpty()) share.list("") else share.list(normalized)
        } catch (error: Exception) {
            if (normalized.isEmpty()) share.list("\\") else throw error
        }
    }

    fun probeShares(requested: String): List<String> {
        if (requested.isNotBlank()) {
            disk(requested).use { list(it, "") }
            return listOf(requested.trim().trim('/', '\\'))
        }
        val found = mutableListOf<String>()
        for (name in CANDIDATES) {
            try {
                disk(name).use { list(it, "") }
                found += name
            } catch (error: Exception) {
                val message = error.message?.lowercase().orEmpty()
                if ("transport" in message || "reset" in message || "closed" in message || "broken" in message) {
                    break
                }
            }
        }
        return found
    }

    override fun close() {
        try {
            connection.close()
        } catch (_: Exception) {
        }
        try {
            client.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private val CONFIG: SmbConfig = SmbConfig.builder()
            .withTimeout(12, TimeUnit.SECONDS)
            .withReadTimeout(60, TimeUnit.SECONDS)
            .withWriteTimeout(60, TimeUnit.SECONDS)
            .build()

        private val CANDIDATES = listOf(
            "Public", "Multimedia", "Download", "homes", "home",
            "Movies", "movies", "Video", "Videos", "video", "videos",
            "Media", "media", "Recordings", "Web", "share", "Share",
            "Shared", "shared", "public", "nas", "NAS",
            "storage", "Storage", "Downloads", "downloads",
            "Volume1", "volume1", "usb", "USB", "Data", "data",
        )

        private val READ = setOf(
            AccessMask.FILE_READ_DATA,
            AccessMask.FILE_READ_ATTRIBUTES,
            AccessMask.FILE_READ_EA,
            AccessMask.READ_CONTROL,
            AccessMask.SYNCHRONIZE,
        )
        private val SHARE_ALL = setOf(
            SMB2ShareAccess.FILE_SHARE_READ,
            SMB2ShareAccess.FILE_SHARE_WRITE,
            SMB2ShareAccess.FILE_SHARE_DELETE,
        )

        fun normalize(path: String): String = path.replace('/', '\\').trim('\\')

        fun isDirectory(info: FileIdBothDirectoryInformation): Boolean {
            val bit = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value
            return info.fileAttributes and bit == bit
        }

        fun openRead(share: DiskShare, path: String): File {
            val normalized = normalize(path)
            // EnumSet.copyOf throws "Collection is empty" on a plain emptySet().
            // noneOf is an empty EnumSet, which openFile accepts.
            val noAttrs = java.util.EnumSet.noneOf(FileAttributes::class.java)
            try {
                return share.openFile(
                    normalized,
                    READ,
                    noAttrs,
                    SHARE_ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    java.util.EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                )
            } catch (error: Exception) {
                if (error is IllegalArgumentException) throw error
                return share.openFile(
                    normalized,
                    java.util.EnumSet.of(AccessMask.GENERIC_READ),
                    noAttrs,
                    SHARE_ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    java.util.EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                )
            }
        }

        fun fileSize(file: File): Long = try {
            file.getFileInformation(FileStandardInformation::class.java).endOfFile
        } catch (_: Exception) {
            -1L
        }
    }
}

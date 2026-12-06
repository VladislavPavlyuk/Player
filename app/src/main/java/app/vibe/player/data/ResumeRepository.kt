package app.vibe.player.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.vibe.player.PlayRequest
import app.vibe.player.Resume
import app.vibe.player.Watch

class ResumeRepository(context: Context) {
    private val db = Helper(context.applicationContext).writableDatabase

    @Synchronized
    fun commit(request: PlayRequest, position: Long, duration: Long, allowDeleteStart: Boolean) {
        if (request.key.isBlank()) return
        val finished = duration > 30_000L && position >= duration - 15_000L
        val stored = if (finished) duration else position
        if (stored < 1_500L) {
            if (allowDeleteStart) delete(request.key)
            return
        }
        val values = ContentValues().apply {
            put("media_key", request.key)
            put("title", request.title)
            put("kind", request.kind)
            put("path", request.path)
            put("host", request.host)
            put("share", request.share)
            put("user", request.user)
            put("pass", request.pass)
            put("domain", request.domain)
            put("size", request.size)
            put("subs", request.subs.joinToString("\n"))
            put("pos", stored)
            put("dur", duration)
            put("audio", request.audioTrack)
            put("spu", request.spuTrack)
            put("updated", System.currentTimeMillis())
        }
        db.insertWithOnConflict("resume", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun delete(key: String) {
        if (key.isBlank()) return
        db.delete("resume", "media_key=?", arrayOf(key))
    }

    @Synchronized
    fun get(key: String): Resume? {
        db.rawQuery("SELECT * FROM resume WHERE media_key=?", arrayOf(key)).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return read(cursor)
        }
    }

    @Synchronized
    fun recent(): List<Resume> {
        val sql = """
            SELECT * FROM resume
            WHERE pos >= 1500 AND (dur <= 0 OR pos < dur - 15000)
            ORDER BY updated DESC
            LIMIT 20
        """.trimIndent()
        val out = mutableListOf<Resume>()
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) out += read(cursor)
        }
        return out
    }

    @Synchronized
    fun watches(): Map<String, Watch> {
        val out = HashMap<String, Watch>()
        db.rawQuery("SELECT media_key, pos, dur FROM resume WHERE pos >= 1500", null).use { cursor ->
            while (cursor.moveToNext()) {
                out[cursor.getString(0)] = Watch(cursor.getLong(1), cursor.getLong(2))
            }
        }
        return out
    }

    private fun read(cursor: Cursor): Resume {
        fun s(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name)).orEmpty()
        fun l(name: String) = cursor.getLong(cursor.getColumnIndexOrThrow(name))
        fun i(name: String) = cursor.getInt(cursor.getColumnIndexOrThrow(name))
        val subsRaw = s("subs")
        val request = PlayRequest(
            key = s("media_key"),
            title = s("title"),
            kind = s("kind"),
            path = s("path"),
            host = s("host"),
            share = s("share"),
            user = s("user"),
            pass = s("pass"),
            domain = s("domain"),
            size = l("size"),
            subs = if (subsRaw.isBlank()) emptyList() else subsRaw.split('\n'),
            audioTrack = i("audio"),
            spuTrack = i("spu"),
        )
        return Resume(request, l("pos"), l("dur"))
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "vibe.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE resume (
                    media_key TEXT PRIMARY KEY,
                    title TEXT,
                    kind TEXT,
                    path TEXT,
                    host TEXT,
                    share TEXT,
                    user TEXT,
                    pass TEXT,
                    domain TEXT,
                    size INTEGER,
                    subs TEXT,
                    pos INTEGER,
                    dur INTEGER,
                    audio INTEGER,
                    spu INTEGER,
                    updated INTEGER
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS resume")
            onCreate(db)
        }
    }
}

package app.vibe.player.data

import android.content.Context
import app.vibe.player.Server
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class ServerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("vibe.servers", Context.MODE_PRIVATE)

    fun servers(): List<Server> {
        val raw = prefs.getString(KEY, "[]") ?: "[]"
        val array = JSONArray(raw)
        return buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                add(
                    Server(
                        id = o.optString("id"),
                        host = o.optString("host"),
                        share = o.optString("share"),
                        user = o.optString("user"),
                        pass = o.optString("pass"),
                        domain = o.optString("domain"),
                    )
                )
            }
        }.filter { it.host.isNotBlank() }
    }

    fun upsert(server: Server): Server {
        val all = servers().toMutableList()
        val index = all.indexOfFirst {
            it.host.equals(server.host, true) &&
                it.share.equals(server.share, true) &&
                it.user == server.user
        }
        val saved = if (index >= 0) {
            server.copy(id = all[index].id.ifBlank { UUID.randomUUID().toString() })
        } else {
            server.copy(id = server.id.ifBlank { UUID.randomUUID().toString() })
        }
        if (index >= 0) all[index] = saved else all.add(0, saved)
        write(all)
        return saved
    }

    fun delete(id: String) {
        write(servers().filterNot { it.id == id })
    }

    var lastUrl: String
        get() = prefs.getString(URL, "") ?: ""
        set(value) {
            prefs.edit().putString(URL, value).apply()
        }

    private fun write(servers: List<Server>) {
        val array = JSONArray()
        servers.forEach { server ->
            array.put(
                JSONObject()
                    .put("id", server.id)
                    .put("host", server.host)
                    .put("share", server.share)
                    .put("user", server.user)
                    .put("pass", server.pass)
                    .put("domain", server.domain)
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private companion object {
        const val KEY = "servers"
        const val URL = "last_url"
    }
}

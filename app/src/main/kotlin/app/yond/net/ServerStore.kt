package app.yond.net

import android.content.Context
import androidx.core.content.edit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** A paired server. */
data class Server(
    val environmentId: String, // T3's lasting id for the server, whatever its address
    val label: String,
    val url: HttpUrl,
    val accessToken: String,
    val tokenExpiresAt: Long, // epoch milliseconds
)

/** Remembers the paired server. One at a time for now. */
interface ServerStore {
    fun load(): Server?
    fun save(server: Server)
    fun clear()
}

class PreferencesServerStore(context: Context) : ServerStore {
    private val prefs = context.getSharedPreferences("server", Context.MODE_PRIVATE)

    override fun load(): Server? {
        return Server(
            environmentId = prefs.getString("environmentId", null) ?: return null,
            label = prefs.getString("label", null) ?: return null,
            url = prefs.getString("url", null)?.toHttpUrl() ?: return null,
            accessToken = prefs.getString("accessToken", null) ?: return null,
            tokenExpiresAt = prefs.getLong("tokenExpiresAt", 0),
        )
    }

    override fun save(server: Server) = prefs.edit(commit = true) {
        putString("environmentId", server.environmentId)
        putString("label", server.label)
        putString("url", server.url.toString())
        putString("accessToken", server.accessToken)
        putLong("tokenExpiresAt", server.tokenExpiresAt)
    }

    override fun clear() = prefs.edit(commit = true) { clear() }
}

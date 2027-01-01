package app.yond.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** What a list of conversations shows of one. */
data class Session(
    val id: String,
    val cwd: String,
    val title: String?,
    val updatedAt: String, // ISO 8601
    val lastSeq: Long, // of its newest event
    val running: Boolean,
    val pendingPermissions: Int,
    val folder: String? = null, // [cwd] from the folder that the agent is confined to, if it is; that one is ""
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("sessionId", id)
        put("cwd", cwd)
        put("title", title)
        put("updatedAt", updatedAt)
        putJsonObject("_meta") {
            put("lastSeq", lastSeq)
            put("running", running)
            put("pendingPermissions", pendingPermissions)
            if (folder != null) put("folder", folder)
        }
    }

    companion object {
        /** As the daemon describes it, and as [toJson] does. Null if [json] is something else. */
        fun fromJson(json: JsonObject?): Session? {
            val meta = json.obj("_meta")
            return Session(
                id = json.text("sessionId") ?: return null,
                cwd = json.text("cwd").orEmpty(),
                title = json.text("title"),
                updatedAt = json.text("updatedAt").orEmpty(),
                lastSeq = meta.long("lastSeq") ?: 0,
                running = meta.text("running") == "true",
                pendingPermissions = meta.int("pendingPermissions") ?: 0,
                folder = meta.text("folder"),
            )
        }
    }
}

/** What following a conversation brings. */
sealed interface Update {
    /** Something happened in it: an ACP session/update or one of the daemon's own, numbered [seq] and up from 1. */
    class Event(val seq: Long, val data: JsonObject) : Update

    /** Its summary now. */
    class Changed(val session: Session) : Update

    /** The daemon has lost what it had. The events start over from 1. */
    data object Reset : Update

    /** It is gone. */
    data object Deleted : Update
}

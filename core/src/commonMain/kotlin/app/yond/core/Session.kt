package app.yond.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
    val model: String? = null, // their names
    val thinking: String? = null,
    val terminal: Boolean = false, // whether the agent also has it open in a terminal
    val backgroundShells: Int = 0, // live background shells running in this session
    val agent: String? = null, // its name
    val updating: Boolean = false, // whether the daemon is reading what has been said elsewhere
    val pendingMessages: List<String>? = null, // message ids of open turns, when known
    val coalesce: Boolean = true, // whether consecutive tool calls are grouped into a summary row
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
            if (model != null) put("model", model)
            if (thinking != null) put("thinking", thinking)
            if (terminal) put("terminal", true)
            if (backgroundShells > 0) put("backgroundShells", backgroundShells)
            if (agent != null) put("agent", agent)
            if (updating) put("updating", true)
            if (pendingMessages != null) putJsonArray("pendingMessages") { pendingMessages.forEach { add(JsonPrimitive(it)) } }
            if (!coalesce) put("coalesce", false)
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
                model = meta.text("model"),
                thinking = meta.text("thinking"),
                terminal = meta.text("terminal") == "true",
                backgroundShells = meta.int("backgroundShells") ?: 0,
                agent = meta.text("agent"),
                updating = meta.text("updating") == "true",
                pendingMessages = meta.list("pendingMessages")?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content },
                coalesce = meta.text("coalesce") != "false",
            )
        }
    }
}

/** Where a conversation can take place: its full path, and as seen from the folder that the agents are confined to. */
data class Folder(val cwd: String, val name: String)

/** What can be chosen for a conversation, such as its model. */
class Setting(val id: String, val kind: Kind?, val value: String?, val choices: List<Choice>) {
    /** What agents have in common, though each has its own ids. */
    enum class Kind { MODEL, THINKING, MODE }

    class Choice(val value: String, val name: String)
}

/** How much of the user's quota is left, in percent, and when it is whole again, in ISO 8601. */
data class Limit(val kind: Kind, val remaining: Int, val resetsAt: String?) {
    enum class Kind { SESSION, WEEK }
}

/** What following a conversation brings. */
sealed interface Update {
    /** Something happened in it: an ACP session/update or one of the daemon's own, numbered [seq] and up from 1. */
    class Event(val seq: Long, val data: JsonObject) : Update {
        /** Whether the events before this one no longer count, since the conversation has gone on elsewhere. */
        val startsOver: Boolean get() = data.text("sessionUpdate") == "_yond/history_replaced"
    }

    /** Its summary now. */
    class Changed(val session: Session) : Update

    /** The daemon has lost what it had. The events start over from 1. */
    data object Reset : Update

    /** It is gone. */
    data object Deleted : Update
}

package app.yond.cli

import app.yond.core.Session
import app.yond.core.clean
import kotlin.time.Instant

const val ID_LENGTH = 8
private const val SHORT_LIST = 20

/** The table of `yond list`, for sessions sorted already. Marks those that ask something (?), work (▸) or are open in a terminal (●). */
fun listing(sessions: List<Session>, all: Boolean, home: String, now: Instant): String = buildString {
    if (sessions.isEmpty()) appendLine("No conversations yet.")
    val shown = if (all) sessions else sessions.take(SHORT_LIST)
    val folders = shown.map { clean(if (it.cwd == home || it.cwd.startsWith("$home/")) "~" + it.cwd.removePrefix(home) else it.cwd) }
    val width = folders.maxOfOrNull { it.columns() } ?: 0
    for ((session, folder) in shown.zip(folders)) {
        val mark = if (session.pendingPermissions > 0) "?" else if (session.running) "▸" else if (session.terminal) "●" else " "
        val padding = " ".repeat(width - folder.columns())
        appendLine("$mark ${clean(session.id).take(ID_LENGTH)}  ${age(session.updatedAt, now).padStart(4)}  $folder$padding  ${clean(session.title ?: "(no title)").replace('\n', ' ')}")
    }
    if (shown.size < sessions.size) appendLine("${sessions.size - shown.size} more: yond list --all")
}

private fun age(updatedAt: String, now: Instant): String {
    val minutes = (now - (Instant.parseOrNull(updatedAt) ?: return "?")).inWholeMinutes
    return when {
        minutes < 1 -> "now"
        minutes < 60 -> "${minutes}m"
        minutes < 60 * 24 -> "${minutes / 60}h"
        else -> "${minutes / 60 / 24}d"
    }
}

fun find(sessions: List<Session>, start: String): Session {
    val found = sessions.filter { it.id.startsWith(start) }
    return found.singleOrNull() ?: throw Problem(if (found.isEmpty()) "No conversation's id begins with $start. See `yond list`." else "Several ids begin with $start. Give more of it.")
}

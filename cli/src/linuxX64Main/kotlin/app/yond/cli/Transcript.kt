package app.yond.cli

import app.yond.core.Conversation
import app.yond.core.Diff
import app.yond.core.Ending
import app.yond.core.Item
import app.yond.core.Message
import app.yond.core.Permission
import app.yond.core.Step
import app.yond.core.ToolCall

/** Lays out a conversation, item by item, and keeps track of what is finished and has been printed. */
class Transcript(private val conversation: Conversation) {
    private var next = 0 // the first item not entirely printed
    private var printed = 0 // how much of its text is, if it is a message
    private var last: Item? = null // the last one of which something is printed

    /** What has become final since the last call. */
    fun finished(width: Int): List<Row> {
        val rows = ArrayList<Row>()
        while (next < conversation.items.size) {
            val item = conversation.items[next]
            val final = conversation.isFinal(next)
            // The complete lines of a message are final before it is.
            val end = if (item is Message) item.text.trimEnd('\n').let { if (final) it.length else it.lastIndexOf('\n') } else 0
            val new = if (item is Message) message(item, printed, end, width) else if (final) item(item, width) else emptyList()
            if (new.isNotEmpty()) {
                rows += gap(last, item) + new
                last = item
                printed = end
            }
            if (!final) break
            next++
            printed = 0
        }
        return rows
    }

    /** What is still changing, except for permission requests, which [question] shows. */
    fun unfinished(width: Int): List<Row> {
        val rows = ArrayList<Row>()
        var before = last
        for (i in next..conversation.items.lastIndex) {
            val item = conversation.items[i]
            if (item is Permission && item.state == Permission.State.WAITING) continue
            val new = if (item is Message) message(item, if (i == next) printed else 0, item.text.trimEnd('\n').length, width) else item(item, width)
            if (new.isEmpty()) continue
            rows += gap(before, item) + new
            before = item
        }
        return rows
    }

    private fun gap(before: Item?, item: Item) =
        if (before == null || before === item || (before is ToolCall && item is ToolCall)) emptyList() else listOf(Row(""))

    /** The part of its text that begins at [from], which is 0 or a line break. */
    private fun message(item: Message, from: Int, end: Int, width: Int): List<Row> {
        if (end <= from || item.text.substring(from, end).isBlank()) return emptyList()
        // At its start, blank lines only separate it from what the agent did before.
        val text = clean(if (from == 0) item.text.substring(0, end).trimStart('\n') else item.text.substring(from + 1, end))
        return when (item.role) {
            Message.Role.USER -> wrap(text, width, if (from == 0) "> " else "  ", "  ", BOLD + CYAN)
            Message.Role.AGENT -> wrap(text, width)
            Message.Role.THOUGHT -> wrap(text, width, "  ", style = DIM)
        }
    }

    private fun item(item: Item, width: Int): List<Row> = when (item) {
        is Message -> emptyList()
        is ToolCall -> call(item, width)
        is Permission -> {
            val title = clean(item.call.title)
            val answer = item.answer
            when {
                answer == null -> listOf(Row(shorten("? Not answered: $title", width), DIM))
                answer.allows == false -> listOf(Row(shorten("✗ ${clean(answer.name)}: $title", width), RED))
                else -> listOf(Row(shorten("✓ ${clean(answer.name)}: $title", width), DIM))
            }
        }
        is Ending -> when (item.reason) {
            "cancelled" -> listOf(Row("Stopped.", YELLOW))
            "interrupted" -> wrap("The agent was interrupted. Send a message to go on.", width, style = YELLOW)
            else -> wrap(clean("The agent stopped: ${item.error ?: item.reason.replace('_', ' ')}"), width, style = RED)
        }
    }

    private fun call(call: ToolCall, width: Int): List<Row> {
        val failed = call.status == ToolCall.Status.FAILED || (call.exitCode ?: 0) != 0
        val going = conversation.running && (call.status == ToolCall.Status.PENDING || call.status == ToolCall.Status.RUNNING)
        val code = call.exitCode?.takeIf { it != 0 }?.let { " (exit code $it)" }.orEmpty()
        val head = Row(shorten((if (going) "○ " else "● ") + clean(call.title).ifBlank { call.kind }, width - code.length) + code, if (failed) RED else CYAN)
        val output = clean(call.output).trimEnd().ifEmpty { null }?.split("\n").orEmpty()
        val shown = if (output.size > OUTPUT_ROWS + 1) output.takeLast(OUTPUT_ROWS) else output // the end tells most
        val skipped = output.size - shown.size
        return listOf(head) + call.diffs.flatMap { diff(it, width, CHANGE_ROWS) } +
            (if (skipped > 0) listOf(Row("  … $skipped more lines", DIM)) else emptyList()) +
            shown.map { Row("  " + shorten(it, width - 2), DIM) }
    }

    private fun diff(diff: Diff, width: Int, limit: Int): List<Row> {
        val (old, new) = diff.changed
        fun side(lines: List<String>, sign: String, style: String): List<Row> {
            val shown = if (lines.size > limit + 1) lines.take(limit) else lines
            return shown.map { Row("  $sign " + shorten(clean(it), width - 4), style) } +
                if (shown.size < lines.size) listOf(Row("  $sign … ${lines.size - shown.size} more lines", DIM)) else emptyList()
        }
        return side(old, "-", RED) + side(new, "+", GREEN)
    }

    /** All that the user should know before they answer: nothing is shortened silently. */
    fun question(request: Permission, width: Int): List<Row> {
        val call = request.call
        val command = call.command?.takeIf { it != call.title }
        return wrap(clean(call.title).ifBlank { call.kind }, width, "? ", "  ", BOLD + YELLOW) +
            (command?.let { wrap(clean(it), width, "  $ ", "    ") } ?: emptyList()) +
            call.diffs.flatMap { wrap(clean(it.path), width, "  ") + diff(it, width, QUESTION_ROWS) } +
            wrap(request.options.withIndex().joinToString("   ") { (i, option) -> "${i + 1} ${clean(option.name)}" }, width, "  ", style = BOLD)
    }

    fun plan(width: Int): List<Row> = conversation.plan.map {
        val title = shorten(clean(it.title), width - 4)
        when (it.status) {
            Step.Status.DONE -> Row("  ✓ $title", DIM)
            Step.Status.RUNNING -> Row("  ▸ $title", BOLD)
            Step.Status.WAITING -> Row("  · $title")
        }
    }

    private companion object {
        const val OUTPUT_ROWS = 5
        const val CHANGE_ROWS = 8
        const val QUESTION_ROWS = 20
    }
}

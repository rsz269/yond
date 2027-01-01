package app.yond.cli

import app.yond.core.Block
import app.yond.core.Conversation
import app.yond.core.Diff
import app.yond.core.Ending
import app.yond.core.Item
import app.yond.core.Markdown
import app.yond.core.Message
import app.yond.core.Permission
import app.yond.core.Step
import app.yond.core.ToolCall
import app.yond.core.clean

/** Lays out a conversation, item by item, and keeps track of what is finished and has been printed. */
class Transcript(private val conversation: Conversation) {
    /** How much of a message: so many blocks, and then so many lines of code. */
    private data class Part(val blocks: Int = 0, val lines: Int = 0)

    private var next = 0 // the first item not entirely printed
    private var printed = Part() // of it, if it is a message
    private var last: Item? = null // the last one of which something is printed

    /** What has become final since the last call. */
    fun finished(width: Int): List<Row> {
        val rows = ArrayList<Row>()
        while (next < conversation.items.size) {
            val item = conversation.items[next]
            val final = conversation.isFinal(next)
            val new = if (final) item(item, width, printed) else if (item is Message && item.role != Message.Role.USER) ready(item, width) else emptyList()
            if (new.isNotEmpty()) {
                rows += gap(last, item) + new
                last = item
            }
            if (!final) break
            next++
            printed = Part()
        }
        return rows
    }

    /**
     * What has become final of a message that goes on: every block but the last, and the last one's lines if it is code.
     * Only complete lines count, since the last one may turn out to mean something else.
     */
    private fun ready(item: Message, width: Int): List<Row> {
        val blocks = Markdown.parse(clean(item.text.substring(0, item.text.lastIndexOf('\n') + 1)))
        val open = blocks.lastOrNull() ?: return emptyList()
        val until = Part(blocks.size - 1, if (open is Block.Code && open.code.isNotEmpty()) open.code.count { it == '\n' } + 1 else 0)
        if (until.blocks < printed.blocks || (until.blocks == printed.blocks && until.lines <= printed.lines)) return emptyList()
        val rows = blocks(blocks, printed, until, width, item.role)
        printed = until
        return rows
    }

    /** What is still changing, except for permission requests, which [question] shows. */
    fun unfinished(width: Int): List<Row> {
        val rows = ArrayList<Row>()
        var before = last
        for (i in next..conversation.items.lastIndex) {
            val item = conversation.items[i]
            if (item is Permission && item.state == Permission.State.WAITING) continue
            val new = item(item, width, if (i == next) printed else Part())
            if (new.isEmpty()) continue
            rows += gap(before, item) + new
            before = item
        }
        return rows
    }

    private fun gap(before: Item?, item: Item) =
        if (before == null || before === item || (before is ToolCall && item is ToolCall)) emptyList() else listOf(Row(""))

    private fun blocks(blocks: List<Block>, from: Part, until: Part, width: Int, role: Message.Role): List<Row> {
        if (role == Message.Role.THOUGHT) return blocks(blocks, from, until, width - 2, DIM).map { if (it.text.isEmpty()) it else it.indented("  ") }
        return blocks(blocks, from, until, width, "")
    }

    private fun blocks(blocks: List<Block>, from: Part, until: Part, width: Int, style: String): List<Row> {
        val rows = ArrayList<Row>()
        for (i in from.blocks..minOf(until.blocks, blocks.lastIndex)) {
            val block = blocks[i]
            val skipped = if (i == from.blocks) from.lines else 0
            val end = if (i == until.blocks) until.lines else Int.MAX_VALUE
            if (end <= skipped) continue
            if (i > 0 && skipped == 0 && !(block.place.inList && blocks[i - 1].place.inList)) rows += Row("")
            rows += render(block, width, style, skipped, end)
        }
        return rows
    }

    private fun item(item: Item, width: Int, from: Part = Part()): List<Row> = when (item) {
        is Message -> when {
            item.role != Message.Role.USER -> blocks(item.blocks, from, Part(Int.MAX_VALUE), width, item.role)
            item.text.isBlank() -> emptyList()
            else -> wrap(clean(item.text.trim('\n')), width, "> ", "  ", BOLD + CYAN)
        }
        is ToolCall -> call(item, width)
        is Permission -> {
            val title = title(item.call)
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

    /** Agents may give paths from some other folder's point of view; from the one they work in, they are shortest. */
    private fun title(call: ToolCall): String {
        val paths = call.diffs.map { it.path }.ifEmpty { call.paths }.distinct()
        if (call.kind != "edit" || paths.isEmpty()) return clean(call.title).ifBlank { call.kind }
        val new = call.diffs.isNotEmpty() && call.diffs.all { it.old == null }
        return (if (new) "Write " else "Edit ") + paths.joinToString { clean(relative(it)) }
    }

    private fun relative(path: String) = conversation.cwd?.let { if (path.startsWith("$it/")) path.removePrefix("$it/") else null } ?: path

    private fun call(call: ToolCall, width: Int): List<Row> {
        val failed = call.status == ToolCall.Status.FAILED || (call.exitCode ?: 0) != 0
        val going = conversation.running && (call.status == ToolCall.Status.PENDING || call.status == ToolCall.Status.RUNNING)
        val result = call.exitCode?.takeIf { it != 0 }?.let { " (exit code $it)" } ?: changes(call.diffs)
        val head = Row(shorten((if (going) "○ " else "● ") + title(call), width - result.length) + result, if (failed) RED else CYAN)
        val output = clean(call.output).trimEnd().ifEmpty { null }?.split("\n").orEmpty()
        val shown = if (output.size > OUTPUT_ROWS + 1) output.takeLast(OUTPUT_ROWS) else output // the end tells most
        val skipped = output.size - shown.size
        return listOf(head) + diffs(call.diffs, width, CHANGE_ROWS) +
            (if (skipped > 0) listOf(Row("  … $skipped more lines", DIM)) else emptyList()) +
            shown.map { Row("  " + shorten(it, width - 2), DIM) }
    }

    private fun changes(diffs: List<Diff>): String {
        val added = diffs.sumOf { it.added }
        val removed = diffs.sumOf { it.removed }
        return (if (added > 0) " +$added" else "") + (if (removed > 0) " -$removed" else "")
    }

    private fun diffs(diffs: List<Diff>, width: Int, limit: Int) = diffs.flatMap { diff ->
        val name = if (diffs.size > 1) listOf(Row(shorten("  " + clean(relative(diff.path)), width), BOLD)) else emptyList()
        name + diff(diff, width, limit)
    }

    private fun diff(diff: Diff, width: Int, limit: Int): List<Row> {
        val hunks = diff.hunks()
        val digits = hunks.lastOrNull()?.maxOf { it.number }.toString().length
        val rows = ArrayList<Row>()
        for ((i, hunk) in hunks.withIndex()) {
            if (i > 0) rows += Row("  " + " ".repeat(digits) + " ⋯", DIM)
            for (line in hunk) {
                val (sign, style) = when (line.kind) {
                    Diff.Kind.SAME -> " " to DIM
                    Diff.Kind.REMOVED -> "-" to RED
                    Diff.Kind.ADDED -> "+" to GREEN
                }
                val start = "  ${line.number.toString().padStart(digits)} $sign "
                rows += Row(start + shorten(clean(line.text), width - start.length), style)
            }
        }
        if (rows.size <= limit + 1) return rows
        return rows.take(limit) + Row("  … ${rows.size - limit} more lines", DIM)
    }

    /** All that the user should know before they answer: nothing is shortened silently. */
    fun question(request: Permission, width: Int): List<Row> {
        val call = request.call
        val command = call.command?.takeIf { it != call.title }
        return wrap(title(call) + changes(call.diffs), width, "? ", "  ", BOLD + YELLOW) +
            (command?.let { wrap(clean(it), width, "  $ ", "    ") } ?: emptyList()) +
            diffs(call.diffs, width, QUESTION_ROWS) +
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
        const val CHANGE_ROWS = 16
        const val QUESTION_ROWS = 20
    }
}

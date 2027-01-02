package app.yond

import app.yond.core.Block
import app.yond.core.Conversation
import app.yond.core.Diff
import app.yond.core.Ending
import app.yond.core.Message
import app.yond.core.Permission
import app.yond.core.Picture
import app.yond.core.ToolCall
import app.yond.core.clean

enum class Delivery { SENDING, PENDING, PROCESSED, NONE }

/** What a conversation's list shows, each about as much as fits on a screen. Equal rows look the same. */
sealed interface Row {
    data class User(val text: String, val sending: Boolean, val delivery: Delivery = if (sending) Delivery.SENDING else Delivery.NONE) : Row

    /** A block of what the agent says or, if [thought], thinks. */
    data class Said(val block: Block, val thought: Boolean) : Row

    /** A tool call, the [item]th of the conversation, and what came of it in a word or two. If it has [details], a tap shows them as [lines], less the last [hidden], or hides them. */
    data class Call(
        val item: Int, val title: String, val result: String, val state: State, val details: Boolean, val lines: List<Line> = emptyList(), val hidden: Int = 0,
    ) : Row {
        enum class State { GOING, DONE, FAILED }
    }

    /** Side by side. If [mine], the user has sent them. */
    data class Pictures(
        val pictures: List<Picture>,
        val mine: Boolean = false,
        val sending: Boolean = false,
        val delivery: Delivery = if (mine && sending) Delivery.SENDING else Delivery.NONE,
    ) : Row

    /** Something that happened. */
    data class Note(val text: String, val kind: Kind) : Row {
        enum class Kind { ALLOWED, REFUSED, STOPPED, ERROR }
    }
}

data class Line(val text: String, val kind: Kind) {
    enum class Kind { PLAIN, DIM, ADDED, REMOVED }
}

/** A message that is on its way. */
data class Draft(val text: String, val pictures: List<Picture> = emptyList())

/** All that the user should know before they answer. */
class Question(val title: String, val command: String?, val lines: List<Line>)

/** From row [start] on, [removed] have been replaced by [inserted]. */
data class Change(val start: Int, val removed: Int, val inserted: Int)

/** Localized copy for [Transcript] and [Chat], with English defaults for non-Android tests. */
interface Strings {
    val stopped: String get() = "Stopped."
    val interrupted: String get() = "The agent was interrupted. Send a message to go on."
    fun agentStopped(reason: String): String = "The agent stopped: $reason"
    fun notAnswered(title: String): String = "Not answered: $title"
    fun exitCode(code: Int): String = "exit code $code"
    val notConnected: String get() = "Not connected."
    fun notSent(error: String): String = "Not sent: $error"

    companion object {
        val Default = object : Strings {}
    }
}

/** Turns a conversation into rows, and again only what has changed of it. With or without the agent's [thoughts]. */
class Transcript(private val conversation: Conversation, private var thoughts: Boolean = true, private val strings: Strings = Strings.Default) {
    private val list = ArrayList<Row>()
    private val starts = ArrayList<Int>() // the first row of each item
    private var end = 0 // of the items' rows; those of messages on their way follow
    private val expanded = HashSet<Int>()

    val rows: List<Row> get() = list

    fun update(outgoing: List<Draft>): Change? = rebuild(conversation.takeChanged(), outgoing.flatMap { mine(it.text, it.pictures, Delivery.SENDING) })

    /** Takes the place of [other], of the same conversation but from another event on. Returns what has to change on the screen. */
    fun replace(other: Transcript, outgoing: List<Draft>): Change? {
        val ids = other.expanded.mapNotNullTo(HashSet()) { (other.conversation.items.getOrNull(it) as? ToolCall)?.id }
        if (ids.isNotEmpty()) conversation.items.forEachIndexed { i, item -> if (item is ToolCall && item.id in ids) expanded += i }
        expanded.minOrNull()?.let { rebuild(it, emptyList()) }
        update(outgoing)
        fun look(row: Row) = if (row is Row.Call) row.copy(item = 0) else row // they are numbered from where we begin
        val old = other.list
        val shorter = minOf(old.size, list.size)
        var tail = 0
        while (tail < shorter && look(old[old.lastIndex - tail]) == look(list[list.lastIndex - tail])) tail++
        return Change(0, old.size - tail, list.size - tail).takeIf { it.removed + it.inserted > 0 }
    }

    fun showThoughts(show: Boolean): Change? {
        if (show == thoughts) return null
        thoughts = show
        return rebuild(0, list.subList(end, list.size).toList())
    }

    fun toggle(item: Int): Change? {
        if (!expanded.remove(item)) expanded += item
        return rebuild(item, list.subList(end, list.size).toList())
    }

    private fun rebuild(from: Int, outgoing: List<Row>): Change? {
        val start = starts.getOrElse(from) { end }
        while (starts.size > from) starts.removeAt(starts.lastIndex)
        val new = ArrayList<Row>()
        for (i in from until conversation.items.size) {
            starts += start + new.size
            new += rows(i)
        }
        end = start + new.size
        new += outgoing

        val old = list.subList(start, list.size)
        val shorter = minOf(old.size, new.size)
        var head = 0
        while (head < shorter && old[head] == new[head]) head++
        var tail = 0
        while (tail < shorter - head && old[old.lastIndex - tail] == new[new.lastIndex - tail]) tail++
        val change = Change(start + head, old.size - head - tail, new.size - head - tail)
        old.clear()
        list += new
        return change.takeIf { it.removed + it.inserted > 0 }
    }

    private fun rows(index: Int): List<Row> = when (val item = conversation.items[index]) {
        is Message ->
            if (item.role == Message.Role.USER) mine(
                item.text,
                item.pictures,
                when (conversation.messageStatus(item)) {
                    Message.Status.PENDING -> Delivery.PENDING
                    Message.Status.PROCESSED -> Delivery.PROCESSED
                    Message.Status.NONE -> Delivery.NONE
                },
            )
            else if (item.role == Message.Role.THOUGHT && !thoughts) emptyList()
            else said(item)
        is ToolCall -> listOf(call(index, item)) + pictures(if (item.status == ToolCall.Status.DONE) item.pictures else emptyList())
        is Permission -> listOfNotNull(answer(item))
        is Ending -> listOf(
            when (item.reason) {
                "cancelled" -> Row.Note(strings.stopped, Row.Note.Kind.STOPPED)
                "interrupted" -> Row.Note(strings.interrupted, Row.Note.Kind.STOPPED)
                else -> Row.Note(clean(strings.agentStopped(item.error ?: item.reason.replace('_', ' '))), Row.Note.Kind.ERROR)
            },
        )
    }

    private fun mine(text: String, pictures: List<Picture>, delivery: Delivery): List<Row> {
        val sending = delivery == Delivery.SENDING
        val cleaned = clean(text).trim('\n')
        val hasPictures = pictures.isNotEmpty()
        return listOfNotNull(
            if (cleaned.isNotBlank()) Row.User(cleaned, sending, if (hasPictures) Delivery.NONE else delivery) else null,
            if (hasPictures) Row.Pictures(pictures, mine = true, sending, delivery) else null,
        )
    }

    private fun pictures(pictures: List<Picture>) = if (pictures.isEmpty()) emptyList() else listOf(Row.Pictures(pictures))

    /** With the pictures it links to, each once. */
    private fun said(message: Message): List<Row> {
        val thought = message.role == Message.Role.THOUGHT
        val seen = HashSet<Picture>()
        return message.blocks.flatMap { block ->
            val linked = if (thought) emptyList() else Picture.linked(listOf(block), message).filter(seen::add)
            split(block).map { Row.Said(it, thought) } + pictures(linked)
        } + pictures(message.pictures)
    }

    /** A view for thousands of lines would be slow. */
    private fun split(block: Block): List<Block> {
        if (block !is Block.Code || block.code.length < MAX_CODE) return listOf(block)
        return block.code.split("\n").chunked(CODE_LINES) { block.copy(place = block.place.copy(marker = null), code = it.joinToString("\n")) }
    }

    private fun answer(request: Permission): Row? {
        val title = conversation.title(request.call)
        return when (request.state) {
            Permission.State.WAITING -> null // it is asked elsewhere
            Permission.State.CANCELLED -> Row.Note(strings.notAnswered(title), Row.Note.Kind.REFUSED)
            Permission.State.ANSWERED -> Row.Note(
                request.answer?.let { clean(it.name) + ": " }.orEmpty() + title,
                if (request.answer?.allows == false) Row.Note.Kind.REFUSED else Row.Note.Kind.ALLOWED,
            )
        }
    }

    private fun call(index: Int, call: ToolCall): Row {
        val state = when {
            call.status == ToolCall.Status.FAILED || (call.exitCode ?: 0) != 0 -> Row.Call.State.FAILED
            conversation.running && call.status != ToolCall.Status.DONE -> Row.Call.State.GOING
            else -> Row.Call.State.DONE
        }
        val result = call.exitCode?.takeIf { it != 0 }?.let(strings::exitCode) ?: changes(call.diffs)
        val title = conversation.title(call)
        // The title gets one line, so what may not fit is among the details.
        val whole = (call.command?.let(::clean) ?: title).takeIf { it != title || it.length > SHORT_TITLE || '\n' in it }
        if (index !in expanded) return Row.Call(index, title, result, state, details = whole != null || call.output.isNotBlank() || call.diffs.isNotEmpty())
        val output = clean(call.output).trimEnd().ifEmpty { null }?.split("\n").orEmpty().map { Line(it, Line.Kind.DIM) }
        val all = whole?.split("\n").orEmpty().map { Line(it, Line.Kind.PLAIN) } + diffs(call.diffs) + output
        return Row.Call(index, title, result, state, all.isNotEmpty(), all.take(MAX_LINES).map(::shorten), maxOf(0, all.size - MAX_LINES))
    }

    fun question(request: Permission): Question {
        val command = request.call.command?.takeIf { it != request.call.title }?.let(::clean)
        return Question("${conversation.title(request.call)} ${changes(request.call.diffs)}".trimEnd(), command, diffs(request.call.diffs))
    }

    private fun changes(diffs: List<Diff>): String {
        val added = diffs.sumOf { it.added }
        val removed = diffs.sumOf { it.removed }
        return listOfNotNull("+$added".takeIf { added > 0 }, "-$removed".takeIf { removed > 0 }).joinToString(" ")
    }

    private fun diffs(diffs: List<Diff>): List<Line> = diffs.flatMap { diff ->
        val hunks = diff.hunks()
        val digits = hunks.lastOrNull()?.maxOf { it.number }.toString().length
        val lines = hunks.flatMapIndexed { i, hunk ->
            (if (i > 0) listOf(Line("⋯", Line.Kind.DIM)) else emptyList()) + hunk.map { line ->
                val (sign, kind) = when (line.kind) {
                    Diff.Kind.SAME -> " " to Line.Kind.DIM
                    Diff.Kind.REMOVED -> "-" to Line.Kind.REMOVED
                    Diff.Kind.ADDED -> "+" to Line.Kind.ADDED
                }
                Line("${line.number.toString().padStart(digits)} $sign ${clean(line.text)}", kind)
            }
        }
        (if (diffs.size > 1) listOf(Line(clean(conversation.relative(diff.path)), Line.Kind.PLAIN)) else emptyList()) + lines
    }

    private fun shorten(line: Line) = if (line.text.length <= MAX_WIDTH) line else line.copy(text = line.text.take(MAX_WIDTH) + "…")

    private companion object {
        const val MAX_LINES = 500
        const val SHORT_TITLE = 30
        const val MAX_WIDTH = 1_000
        const val MAX_CODE = 4_000
        const val CODE_LINES = 60
    }
}

package app.yond.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Something a conversation shows. Items change in place until they are [final][Conversation.isFinal]. */
sealed interface Item

class Message internal constructor(val role: Role, internal val messageId: String?) : Item {
    enum class Role { USER, AGENT, THOUGHT }

    private val parts = StringBuilder()
    private var whole: String? = ""

    val text: String get() = whole ?: parts.toString().also { whole = it }

    internal fun add(part: String) {
        parts.append(part)
        whole = null
    }
}

class ToolCall internal constructor() : Item {
    enum class Status { PENDING, RUNNING, DONE, FAILED }

    var title = ""
        internal set
    var kind = "" // ACP's: read, edit, execute...
        internal set
    var status = Status.PENDING
        internal set

    /** The command it runs, if it is that and we can tell. The title may be a shortened form. */
    var command: String? = null
        internal set
    var output = ""
        internal set
    var exitCode: Int? = null
        internal set
    var diffs: List<Diff> = emptyList()
        internal set
}

/** A file, before and after. No [old] text means that it is new, or that the agent did not say. */
class Diff(val path: String, val old: String?, val new: String) {
    /** What was replaced by what, in lines: everything between the first and last difference. */
    val changed: Pair<List<String>, List<String>> by lazy(LazyThreadSafetyMode.NONE) {
        val before = lines(old.orEmpty())
        val after = lines(new)
        val shorter = minOf(before.size, after.size)
        var head = 0
        while (head < shorter && before[head] == after[head]) head++
        var tail = 0
        while (tail < shorter - head && before[before.lastIndex - tail] == after[after.lastIndex - tail]) tail++
        before.subList(head, before.size - tail) to after.subList(head, after.size - tail)
    }

    private fun lines(text: String) = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split("\n")
}

class Permission internal constructor(val requestId: String, val call: ToolCall, val options: List<Option>, internal val seq: Long) : Item {
    /** [allows] is for showing; null if the agent did not say. */
    class Option(val id: String, val name: String, val allows: Boolean?)

    enum class State { WAITING, ANSWERED, CANCELLED }

    var state = State.WAITING
        internal set
    var answer: Option? = null
        internal set
}

/** A turn that ended in some other way than the agent being done. */
class Ending internal constructor(val reason: String, val error: String?) : Item

class Step(val title: String, val status: Status) {
    enum class Status { WAITING, RUNNING, DONE }
}

/** A conversation as it can be shown, put together from its [updates][Update]. Not thread safe. */
class Conversation {
    private val list = ArrayList<Item>()
    private val calls = HashMap<String, ToolCall>()
    private val messageIds = HashSet<String>()
    private var summary: Session? = null // until we have the events it knows of

    val items: List<Item> get() = list

    /** The agent's current to-do list. */
    var plan: List<Step> = emptyList()
        private set
    var title: String? = null
        private set
    var running = false
        private set
    var lastSeq = 0L
        private set

    /** Whether everything there was when we began to follow it has arrived. */
    var complete = false
        private set

    /** The oldest request that waits for an answer. */
    val waiting: Permission? get() = list.firstNotNullOfOrNull { item -> (item as? Permission)?.takeIf { it.state == Permission.State.WAITING } }

    /** Whether the user's message with this id has arrived. */
    fun has(messageId: String) = messageId in messageIds

    fun isFinal(index: Int): Boolean = !running || when (val item = list[index]) {
        is Message -> index < list.lastIndex
        is ToolCall -> item.status == ToolCall.Status.DONE || item.status == ToolCall.Status.FAILED
        is Permission -> item.state != Permission.State.WAITING
        is Ending -> true
    }

    fun apply(update: Update) {
        when (update) {
            is Update.Event -> {
                lastSeq = update.seq
                add(update.data)
            }
            is Update.Changed -> {
                title = update.session.title
                if (update.session.running) running = true
                summary = update.session
            }
            Update.Reset -> {
                list.clear()
                calls.clear()
                messageIds.clear()
                plan = emptyList()
                lastSeq = 0
                complete = false
            }
            Update.Deleted -> running = false
        }
        // Summaries overtake events, so the end of a turn may be known before its last words.
        summary?.takeIf { it.lastSeq <= lastSeq }?.let {
            summary = null
            complete = true
            running = it.running
            if (it.pendingPermissions == 0) { // none is left, whether we were told what became of it or not
                for (item in list) {
                    if (item is Permission && item.state == Permission.State.WAITING && item.seq <= it.lastSeq) item.state = Permission.State.CANCELLED
                }
            }
        }
    }

    private fun add(data: JsonObject) {
        when (data.text("sessionUpdate")) {
            "user_message_chunk" -> {
                data.text("messageId")?.let(messageIds::add)
                addText(Message.Role.USER, data)
            }
            "agent_message_chunk" -> addText(Message.Role.AGENT, data)
            "agent_thought_chunk" -> addText(Message.Role.THOUGHT, data)
            "tool_call", "tool_call_update" -> addCall(data)
            "plan" -> plan = steps(data.list("entries"), "content")
            "_yond/permission_requested" -> {
                val options = data.list("options").orEmpty().mapNotNull { option ->
                    val kind = option.text("kind").orEmpty()
                    val allows = if (kind.startsWith("allow")) true else if (kind.startsWith("reject")) false else null
                    option.text("optionId")?.let { Permission.Option(it, option.text("name") ?: it, allows) }
                }
                val call = ToolCall().also { fill(it, data.obj("toolCall")) }
                list += Permission(data.text("requestId") ?: return, call, options, lastSeq)
            }
            "_yond/permission_resolved" -> {
                val id = data.text("requestId")
                val request = list.lastOrNull { it is Permission && it.requestId == id } as? Permission ?: return
                val chosen = data.obj("outcome").text("optionId")
                request.answer = request.options.find { it.id == chosen }
                request.state = if (chosen != null) Permission.State.ANSWERED else Permission.State.CANCELLED
            }
            "_yond/turn_ended" -> {
                val reason = data.text("stopReason") ?: "error"
                if (reason != "end_turn") list += Ending(reason, data.obj("error").text("message"))
            }
        }
    }

    private fun addText(role: Message.Role, data: JsonObject) {
        val content = data.obj("content")
        val text = content.text("text") ?: "[${content.text("type") ?: "?"}]"
        val id = data.text("messageId")
        // Ids only tell neighbours apart: agents reuse them for thoughts and answers.
        val last = (list.lastOrNull() as? Message)?.takeIf { it.role == role && it.messageId == id }
        (last ?: Message(role, id).also(list::add)).add(text)
    }

    private fun addCall(data: JsonObject) {
        if (data.text("name") == "update_steps") { // how agy keeps its to-do list
            plan = steps(data.obj("rawInput").list("steps") ?: return, "title")
            return
        }
        val id = data.text("toolCallId") ?: return
        val call = calls.getOrPut(id) { ToolCall().also(list::add) }
        fill(call, data)
    }

    /** Agents send what has changed, or everything again. */
    private fun fill(call: ToolCall, data: JsonObject?) {
        data.text("title")?.let { call.title = it }
        data.text("kind")?.let { call.kind = it }
        when (data.text("status")) {
            "pending" -> call.status = ToolCall.Status.PENDING
            "in_progress" -> call.status = ToolCall.Status.RUNNING
            "completed" -> call.status = ToolCall.Status.DONE
            "failed" -> call.status = ToolCall.Status.FAILED
        }
        data.obj("rawInput").let { input -> (input.text("CommandLine") ?: input.text("command"))?.let { call.command = it } }
        data.obj("rawOutput").int("exit_code")?.let { call.exitCode = it }
        val content = data.list("content") ?: return
        call.output = content.mapNotNull { it.obj("content").text("text") }.joinToString("\n").let {
            if (it.startsWith("Command exited with code ")) it.substringAfter("\n\nCommand output:\n", it) else it // agy's
        }
        call.diffs = content.filter { it.text("type") == "diff" }.map { Diff(it.text("path").orEmpty(), it.text("oldText"), it.text("newText").orEmpty()) }
    }

    private fun steps(list: List<JsonElement>?, title: String) = list.orEmpty().map {
        val status = when (it.text("status")) {
            "done", "completed" -> Step.Status.DONE
            "in_progress" -> Step.Status.RUNNING
            else -> Step.Status.WAITING
        }
        Step(it.text(title).orEmpty(), status)
    }
}

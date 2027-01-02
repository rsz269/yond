package app.yond.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Something a conversation shows. Items change in place until they are [final][Conversation.isFinal]. */
sealed interface Item

class Message internal constructor(val role: Role, internal val messageId: String?) : Item {
    enum class Role { USER, AGENT, THOUGHT }
    enum class Status { PENDING, PROCESSED, NONE }

    /** Those that came with it, not those it links to. */
    var pictures: List<Picture> = emptyList()
        internal set

    var status: Status = if (role == Role.USER) Status.PENDING else Status.NONE
        internal set
    internal var seq: Long = 0L

    private val parts = StringBuilder()
    private var whole: String? = ""

    val text: String get() = whole ?: parts.toString().also { whole = it }

    /** The text as Markdown. */
    val blocks: List<Block> get() = parsed ?: Markdown.parse(clean(text)).also { parsed = it }
    private var parsed: List<Block>? = null

    internal fun add(part: String) {
        parts.append(part)
        whole = null
        parsed = null
    }
}

class ToolCall internal constructor() : Item {
    enum class Status { PENDING, RUNNING, DONE, FAILED }

    /** The agent's, unique within the conversation. */
    var id = ""
        internal set
    internal var shown: List<Picture> = emptyList() // in what it has answered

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

    /** What it has shown the agent, or made. */
    var pictures: List<Picture> = emptyList()
        internal set

    /** The files it is about. */
    var paths: List<String> = emptyList()
        internal set

    /** Interactive questions from an ask_question / AskUserQuestion tool call, if any. */
    var questions: List<AskedQuestion> = emptyList()
        internal set
}

/** One multiple-choice question from an agent's ask_question / AskUserQuestion tool call. */
class AskedQuestion(val question: String, val options: List<Option>, val multiSelect: Boolean = false) {
    class Option(val label: String, val description: String? = null)
}

/** A batch of unanswered questions from [callId]. */
class PendingQuestions(val callId: String, val questions: List<AskedQuestion>)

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

/** How much of what the model can keep in mind is taken, in tokens. */
data class Context(val used: Long, val size: Long)

/**
 * A conversation as it can be shown, put together from its [updates][Update]. If [partial], these do not begin with the
 * first, and what belongs to something before is left out. Not thread safe.
 */
class Conversation(cwd: String? = null, private val partial: Boolean = false) {
    private val list = ArrayList<Item>()
    private val calls = HashMap<String, ToolCall>()
    private val messageIds = HashSet<String>()
    private val openTurns = ArrayList<Message>()
    private var summary: Session? = null // until we have the events it knows of

    val items: List<Item> get() = list

    /** The agent's current to-do list. */
    var plan: List<Step> = emptyList()
        private set
    var title: String? = null
        private set

    /** As far as the agent has told. */
    var context: Context? = null
        private set
    var model: String? = null
        private set
    var thinking: String? = null
        private set

    /** Whether it is also open in a terminal. */
    var terminal = false
        private set

    /** Live background shells running in this session. */
    var backgroundShells = 0
        private set

    /** Whether consecutive tool calls are grouped into a summary row. */
    var coalesce = true
        private set

    /** The folder the agent works in. */
    var cwd: String? = cwd
        private set
    var running = false
        private set(value) {
            if (field != value) touch(
                list.indexOfFirst {
                    (it is ToolCall && it.status <= ToolCall.Status.RUNNING) ||
                        (it is Message && it.role == Message.Role.USER && it.status == Message.Status.PENDING)
                },
            )
            field = value
        }
    var lastSeq = 0L
        private set

    /** Whether everything there was when we began to follow it has arrived. */
    var complete = false
        private set

    /** The oldest request that waits for an answer. */
    val waiting: Permission? get() = list.firstNotNullOfOrNull { item -> (item as? Permission)?.takeIf { it.state == Permission.State.WAITING } }

    /** An unanswered ask_question / AskUserQuestion tool call at the end of an idle conversation. */
    val pendingQuestions: PendingQuestions?
        get() {
            if (running || terminal || waiting != null) return null
            for (i in list.lastIndex downTo 0) {
                val item = list[i]
                if (item is Message && item.role == Message.Role.USER) return null
                if (item is ToolCall && item.questions.isNotEmpty()) return PendingQuestions(item.id, item.questions)
            }
            return null
        }

    private var touched = 0

    private fun touch(index: Int) {
        if (index in 0 until touched) touched = index
    }

    /** The first item that is new or may look different since the last call; the number of items if there is none. */
    fun takeChanged(): Int = minOf(touched, list.size).also { touched = list.size }

    /** What a tool call does. Agents may give paths from some other folder's point of view; from [cwd], they are shortest. */
    fun title(call: ToolCall): String {
        val paths = call.diffs.map { it.path }.ifEmpty { call.paths }.distinct()
        if (call.kind != "edit" || paths.isEmpty()) return clean(call.title).ifBlank { call.kind }
        val new = call.diffs.isNotEmpty() && call.diffs.all { it.isNew }
        return (if (new) "Write " else "Edit ") + paths.joinToString { clean(relative(it)) }
    }

    fun relative(path: String): String = cwd?.let { if (path.startsWith("$it/")) path.removePrefix("$it/") else null } ?: path

    /** Whether a user message is waiting for the agent, processed by it, or neither (e.g. cancelled). */
    fun messageStatus(message: Message): Message.Status = when {
        message.role != Message.Role.USER -> Message.Status.NONE
        message.status == Message.Status.PENDING -> if (running) Message.Status.PENDING else Message.Status.PROCESSED
        else -> message.status
    }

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
                if (update.startsOver) clear() else add(update.data)
            }
            is Update.Changed -> {
                title = update.session.title
                model = update.session.model
                thinking = update.session.thinking
                terminal = update.session.terminal
                backgroundShells = update.session.backgroundShells
                if (coalesce != update.session.coalesce) touch(0)
                coalesce = update.session.coalesce
                if (cwd != update.session.cwd) touch(0)
                cwd = update.session.cwd
                if (update.session.running) running = true
                summary = update.session
            }
            Update.Reset -> {
                clear()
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
                list.forEachIndexed { i, item ->
                    if (item is Permission && item.state == Permission.State.WAITING && item.seq <= it.lastSeq) {
                        item.state = Permission.State.CANCELLED
                        touch(i)
                    }
                }
            }
            val pending = it.pendingMessages?.toHashSet() ?: if (it.running) null else emptySet()
            if (pending != null) {
                openTurns.clear()
                var firstActiveIdx = -1
                list.forEachIndexed { i, item ->
                    if (item is Message && item.role == Message.Role.USER) {
                        if (item.seq <= it.lastSeq) {
                            if (item.messageId != null && item.messageId in pending) {
                                openTurns += item
                                if (firstActiveIdx < 0) firstActiveIdx = i
                            } else if (item.status == Message.Status.PENDING) {
                                item.status = Message.Status.PROCESSED
                                touch(i)
                            }
                        } else if (item.status == Message.Status.PENDING) {
                            openTurns += item
                        }
                    }
                }
                val firstOpen = openTurns.firstOrNull()
                if (firstActiveIdx >= 0 && firstOpen?.status == Message.Status.PENDING) {
                    val hasReply = list.subList(firstActiveIdx + 1, list.size).any { next ->
                        (next is Message && next.role != Message.Role.USER) || next is ToolCall || next is Permission
                    }
                    if (hasReply) {
                        firstOpen.status = Message.Status.PROCESSED
                        touch(firstActiveIdx)
                    }
                }
            }
        }
    }

    private fun clear() {
        list.clear()
        touched = 0
        calls.clear()
        messageIds.clear()
        openTurns.clear()
        plan = emptyList()
        context = null
    }

    private fun markActiveProcessed() {
        val first = openTurns.firstOrNull() ?: return
        if (first.status == Message.Status.PENDING) {
            first.status = Message.Status.PROCESSED
            touch(list.indexOf(first))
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
            "plan" -> {
                markActiveProcessed()
                plan = steps(data.list("entries"), "content")
            }
            "usage_update" -> context = Context(data.long("used") ?: return, data.long("size")?.takeIf { it > 0 } ?: return)
            "_yond/permission_requested" -> {
                markActiveProcessed()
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
                val index = list.indexOfLast { it is Permission && it.requestId == id }
                val request = list.getOrNull(index) as? Permission ?: return
                touch(index)
                val chosen = data.obj("outcome").text("optionId")
                request.answer = request.options.find { it.id == chosen }
                request.state = if (chosen != null) Permission.State.ANSWERED else Permission.State.CANCELLED
            }
            "_yond/turn_ended" -> {
                val reason = data.text("stopReason") ?: "error"
                val messageId = data.text("messageId")
                fun finish(message: Message) {
                    val next = if (reason == "end_turn") Message.Status.PROCESSED else if (message.status == Message.Status.PENDING) Message.Status.NONE else message.status
                    if (message.status != next) {
                        message.status = next
                        touch(list.indexOf(message))
                    }
                }
                if (messageId != null) {
                    openTurns.removeAll { it.messageId == messageId }
                    val index = list.indexOfLast { it is Message && it.role == Message.Role.USER && it.messageId == messageId }
                    if (index >= 0) finish(list[index] as Message)
                } else if (reason == "interrupted") {
                    openTurns.forEach(::finish)
                    openTurns.clear()
                    list.forEach { item -> if (item is Message && item.role == Message.Role.USER && item.status == Message.Status.PENDING) finish(item) }
                } else {
                    val target = openTurns.removeFirstOrNull()
                        ?: list.firstOrNull { it is Message && it.role == Message.Role.USER && it.status == Message.Status.PENDING } as Message?
                    if (target != null) finish(target)
                }
                if (reason != "end_turn") list += Ending(reason, data.obj("error").text("message"))
            }
        }
    }

    private fun addText(role: Message.Role, data: JsonObject) {
        if (role != Message.Role.USER) markActiveProcessed()
        val content = data.obj("content")
        val picture = Picture.of(content)
        val text = content.text("text") ?: if (picture != null) "" else "[${content.text("type") ?: "?"}]"
        val id = data.text("messageId")
        // Ids only tell neighbours apart: agents reuse them for thoughts and answers.
        val last = (list.lastOrNull() as? Message)?.takeIf { it.role == role && it.messageId == id }
        val message = last ?: Message(role, id).also {
            list.add(it)
            if (role == Message.Role.USER) openTurns.add(it)
        }
        message.seq = lastSeq
        if (picture != null) message.pictures += picture else message.add(text)
        touch(list.lastIndex)
    }

    private fun addCall(data: JsonObject) {
        markActiveProcessed()
        if (data.text("name") == "update_steps") { // how agy keeps its to-do list
            plan = steps(data.obj("rawInput").list("steps") ?: return, "title")
            return
        }
        val id = data.text("toolCallId") ?: return
        if (partial && id !in calls && data.text("sessionUpdate") == "tool_call_update") return
        val call = calls.getOrPut(id) { ToolCall().also(list::add) }
        fill(call, data)
        touch(list.lastIndexOf(call))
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
        data.obj("rawInput")?.let { input ->
            (input.text("CommandLine") ?: input.text("command"))?.let { call.command = it }
            input.list("questions")?.let { raw ->
                val parsed = parseQuestions(raw)
                if (parsed.isNotEmpty()) {
                    call.questions = parsed
                    call.command = formatQuestions(parsed)
                    val firstQ = parsed.firstOrNull { it.question.isNotEmpty() }?.question
                    if (firstQ != null && (call.title.isBlank() || GENERIC_QUESTION.matches(call.title.trim()))) call.title = firstQ
                }
            }
        }
        data.obj("rawOutput")?.let { out ->
            out.int("exit_code")?.let { call.exitCode = it }
            if (call.output.isEmpty()) (out.text("error") ?: out.text("message"))?.let { call.output = it }
        }
        data.list("locations")?.let { found -> call.paths = found.mapNotNull { it.text("path") } }
        val content = data.list("content") ?: return showFiles(call, data)
        call.shown = content.mapNotNull { Picture.of(it.obj("content")) }
        showFiles(call, data)
        call.output = content.mapNotNull { it.obj("content").text("text") }.joinToString("\n").let {
            if (it.startsWith("Command exited with code ")) it.substringAfter("\n\nCommand output:\n", it) else it // agy's
        }
        FENCED.matchEntire(call.output)?.let { found -> // Claude's
            call.output = found.groupValues[3]
            found.groupValues[2].toIntOrNull()?.let { call.exitCode = it }
        }
        val parts = LinkedHashMap<String, ArrayList<Diff.Part>>()
        for (part in content) {
            if (part.text("type") != "diff") continue
            val meta = part.obj("_meta")
            parts.getOrPut(part.text("path").orEmpty()) { ArrayList() } +=
                Diff.Part(part.text("oldText"), part.text("newText").orEmpty(), meta.int("oldLine") ?: 1, meta.int("newLine") ?: 1)
        }
        call.diffs = parts.map { (path, parts) -> Diff(path, parts) }
    }

    private fun showFiles(call: ToolCall, data: JsonObject?) {
        data.text("toolCallId")?.let { call.id = it }
        call.pictures = call.shown.ifEmpty { call.paths.filter(Picture::isPicture).distinct().map { Picture(path = it, occasion = call.id) } }
    }

    private fun steps(list: List<JsonElement>?, title: String) = list.orEmpty().map {
        val status = when (it.text("status")) {
            "done", "completed" -> Step.Status.DONE
            "in_progress" -> Step.Status.RUNNING
            else -> Step.Status.WAITING
        }
        Step(it.text(title).orEmpty(), status)
    }

    private fun parseQuestions(questions: List<JsonElement>): List<AskedQuestion> = questions.mapNotNull { q ->
        val obj = q as? JsonObject ?: return@mapNotNull null
        val text = obj.text("question")?.trim().orEmpty()
        val opts = obj.list("options").orEmpty().mapNotNull { opt ->
            val raw = (opt as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.trim()
            if (!raw.isNullOrEmpty()) AskedQuestion.Option(raw)
            else (opt as? JsonObject)?.let { o ->
                val label = (o.text("label") ?: o.text("name"))?.trim()?.ifEmpty { null } ?: return@let null
                val desc = o.text("description")?.trim()?.ifEmpty { null }
                AskedQuestion.Option(label, desc)
            }
        }
        val multi = obj.text("is_multi_select") == "true" || obj.text("multiSelect") == "true"
        if (text.isNotEmpty() || opts.isNotEmpty()) AskedQuestion(text, opts, multi) else null
    }

    private fun formatQuestions(parsed: List<AskedQuestion>): String = parsed.joinToString("\n\n") { q ->
        val opts = q.options.mapIndexed { idx, opt ->
            "${idx + 1}. ${opt.label}" + (opt.description?.let { " — $it" }.orEmpty())
        }
        (listOf(q.question).filter { it.isNotEmpty() } + opts).joinToString("\n")
    }

    private companion object {
        /** All of it in a block of code, which may begin with how the command ended. */
        val FENCED = Regex("(`{3,})[a-z]*\\n(?:Exit code (\\d+)(?:\\n|(?=\\n`)))?([\\s\\S]*?)\\n?\\1\\s*")
        val GENERIC_QUESTION = Regex("^(?:Run )?(?:ask_question|AskUserQuestion)$", RegexOption.IGNORE_CASE)
    }
}

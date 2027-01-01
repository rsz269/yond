package app.yond.cli

import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.Conversation
import app.yond.core.Permission
import app.yond.core.RpcException
import app.yond.core.Update
import app.yond.core.clean
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One conversation in the terminal. Without a [sessionId], it begins with the first message, in the folder [cwd]. */
@OptIn(ExperimentalUuidApi::class)
class Chat(private val client: Client, private var sessionId: String?, private val cwd: String, private val terminal: Terminal, private val agent: String? = null) {
    private sealed interface Event {
        class Pressed(val keys: List<Key>) : Event
        data object Resized : Event
        data object InputEnded : Event
        class Updated(val update: Update) : Event
        class Connection(val state: Client.State) : Event
        class Delivered(val message: Outgoing) : Event
        class NotDelivered(val message: Outgoing, val why: Exception) : Event
        class Failed(val why: Exception, val fatal: Boolean) : Event
    }

    private class Outgoing(val id: String, val text: String)

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val conversation = Conversation()
    private val transcript = Transcript(conversation)
    private val editor = Editor()
    private val screen = Screen()
    private val outgoing = ArrayList<Outgoing>()
    private val notes = ArrayList<String>() // of ours, to print
    private val creating = Mutex()
    private var state: Client.State = Client.State.Connecting
    private var opening = sessionId != null // until its history is here
    private var old = opening // until that is printed
    private var hint = ""
    private var answered: String? = null // the request we have just answered

    /** Returns when the user leaves, with the conversation's id if there is one. */
    suspend fun run(): String? = coroutineScope {
        terminal.open()
        try {
            launch { client.state.collect { events.send(Event.Connection(it)) } }
            launch(Dispatchers.IO) { readKeys() }
            sessionId?.let { follow(it) }
            draw()
            var going = true
            while (going) {
                going = handle(events.receive())
                // What came in the meantime is drawn at once.
                while (going) going = handle(events.tryReceive().getOrNull() ?: break)
                if (going) draw()
            }
        } finally {
            terminal.write(screen.leave(terminal.size().width))
            terminal.close()
            coroutineContext.cancelChildren()
        }
        sessionId
    }

    private suspend fun CoroutineScope.readKeys() {
        val decoder = KeyDecoder()
        var size = terminal.size()
        while (isActive) {
            val bytes = terminal.read(if (decoder.unfinished) 50 else 250)
            val keys = if (bytes == null) null else if (bytes.isEmpty()) decoder.flushIfUnfinished() else decoder.decode(bytes)
            if (keys == null) {
                events.send(Event.InputEnded)
                return
            }
            if (keys.isNotEmpty()) events.send(Event.Pressed(keys))
            // Instead of a signal handler, in which next to nothing is allowed.
            val now = terminal.size()
            if (now != size) events.send(Event.Resized)
            size = now
        }
    }

    private fun KeyDecoder.flushIfUnfinished() = if (unfinished) flush() else emptyList()

    private fun CoroutineScope.follow(id: String) = launch {
        try {
            client.follow(id).collect { events.send(Event.Updated(it)) }
        } catch (e: RpcException) {
            events.send(Event.Failed(e, fatal = true))
        } catch (e: ConnectionException) {
            events.send(Event.Failed(e, fatal = true))
        }
    }

    /** Returns false to leave. */
    private fun CoroutineScope.handle(event: Event): Boolean {
        when (event) {
            is Event.Pressed -> for (key in event.keys) if (!press(key)) return false
            Event.Resized -> Unit
            Event.InputEnded -> return false
            is Event.Updated -> {
                if (event.update == Update.Deleted) throw Problem("This conversation has been deleted.")
                if (event.update == Update.Reset) throw Problem("The daemon was set up anew while you were connected. Start again.")
                if (!opening && (event.update as? Update.Event)?.startsOver == true) throw Problem("This conversation has gone on in a terminal. Open it again to see all of it.")
                conversation.apply(event.update)
                if (conversation.complete) opening = false
                outgoing.removeAll { conversation.has(it.id) }
            }
            is Event.Connection -> state = event.state
            is Event.Delivered -> outgoing.remove(event.message)
            is Event.NotDelivered -> {
                outgoing.remove(event.message)
                notes += "Not sent: ${event.why.message}"
                if (editor.text.isEmpty()) editor.set(event.message.text) else notes += event.message.text
            }
            is Event.Failed -> {
                if (event.fatal) throw event.why
                notes += event.why.message.orEmpty()
                answered = null // ask again
            }
        }
        return true
    }

    private fun CoroutineScope.press(key: Key): Boolean {
        hint = ""
        val question = question()
        when (key) {
            is Key.Text -> {
                val option = key.text.singleOrNull()?.digitToIntOrNull()?.let { question?.options?.getOrNull(it - 1) }
                if (option != null && editor.text.isEmpty()) answer(question!!, option) else editor.insert(key.text)
            }
            is Key.Paste -> editor.insert(key.text)
            Key.Special.ENTER -> if (editor.text.isNotBlank()) send(editor.take())
            Key.Special.ESCAPE -> if (conversation.running) stop()
            Key.Special.INTERRUPT -> when {
                editor.text.isNotEmpty() -> editor.set("")
                conversation.running -> stop()
                else -> return false
            }
            Key.Special.END_OF_INPUT -> if (editor.text.isEmpty()) return false else editor.press(Key.Special.DELETE)
            Key.Special.REDRAW -> terminal.write("\u001b[2J\u001b[H")
            is Key.Special -> editor.press(key)
        }
        return true
    }

    private fun question(): Permission? = conversation.waiting?.takeIf { it.requestId != answered }

    private fun CoroutineScope.answer(request: Permission, option: Permission.Option) {
        answered = request.requestId
        attempt { client.answer(sessionId!!, request.requestId, option.id) }
    }

    private fun CoroutineScope.stop() {
        hint = "stopping…"
        attempt { client.cancel(sessionId!!) }
    }

    private fun CoroutineScope.attempt(action: suspend () -> Unit) = launch {
        try {
            action()
        } catch (e: RpcException) {
            events.send(Event.Failed(e, fatal = false))
        } catch (_: ConnectionException) {
            events.send(Event.Failed(Problem("Not connected."), fatal = false))
        }
    }

    private fun CoroutineScope.send(text: String) {
        val message = Outgoing(Uuid.random().toString(), text)
        outgoing += message
        val chat = this
        launch {
            try {
                val id = creating.withLock {
                    sessionId ?: client.newSession(cwd, agent).id.also {
                        sessionId = it
                        chat.follow(it)
                    }
                }
                client.send(id, text, message.id)
                events.send(Event.Delivered(message))
            } catch (e: RpcException) {
                events.send(Event.NotDelivered(message, e))
            } catch (_: ConnectionException) {
                events.send(Event.NotDelivered(message, Problem("no connection")))
            }
        }
    }

    private fun draw() {
        val (width, height) = terminal.size()
        val finished = ArrayList<Row>()
        if (!opening) {
            finished += transcript.finished(width)
            if (old && finished.size > HISTORY_ROWS) {
                val skipped = finished.size - HISTORY_ROWS
                finished.subList(0, skipped).clear()
                finished.add(0, Row("… $skipped earlier lines", DIM))
            }
            old = false
        }
        for (note in notes) finished += wrap(clean(note), width, style = RED)
        notes.clear()

        val input = editor.layout(width, maxOf(1, height / 3))
        val bottom = ArrayList<Row>()
        if (!opening) {
            bottom += transcript.unfinished(width)
            if (conversation.running && conversation.plan.isNotEmpty()) bottom += listOf(Row("")) + transcript.plan(width)
        }
        val fixed = ArrayList<Row>()
        question()?.let { fixed += listOf(Row("")) + transcript.question(it, width) }
        for (message in outgoing) fixed += Row(shorten("> " + clean(message.text), width), DIM)
        fixed += Row("")
        fixed += Row(shorten(status(), width), DIM)

        val room = height - 1 - input.rows.size - fixed.size
        val shown = if (room > 0) bottom.takeLast(room) else emptyList()
        if (room < 0) { // a request too long to show whole, which must not go unnoticed
            fixed.subList(0, -room + 1).clear()
            fixed.add(0, Row(shorten("The beginning does not fit. Enlarge the window before you answer.", width), RED))
        }
        val above = shown + fixed
        terminal.write(screen.update(finished, above + input.rows, above.size + input.cursorRow, input.cursorColumn, width))
    }

    private fun status(): String {
        val connection = when (val state = state) {
            Client.State.Connecting -> "connecting…"
            is Client.State.Connected -> if (state.banner.agentReady) "" else if (state.banner.agent == null) "starting the agent…" else "restarting the agent…"
            is Client.State.Offline -> "offline, trying again…"
        }
        val activity = when {
            opening -> "loading…"
            question() != null -> "press ${question()!!.options.indices.joinToString(" or ") { "${it + 1}" }} to answer, esc to stop"
            hint.isNotEmpty() && conversation.running -> hint
            conversation.running -> "working, esc to stop"
            else -> "ctrl-d to leave"
        }
        return listOf(connection, activity, clean(conversation.title ?: cwd)).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    private companion object {
        const val HISTORY_ROWS = 1000
    }
}

package app.yond

import app.yond.core.Attachment
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.Context
import app.yond.core.Conversation
import app.yond.core.Limit
import app.yond.core.Permission
import app.yond.core.Picture
import app.yond.core.RpcException
import app.yond.core.Setting
import app.yond.core.Step
import app.yond.core.Update
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A picture that the user sends, and how it is known once it has arrived. */
class Attached(val data: Attachment) {
    val picture = Picture(blob = sha256(data.data))
}

/** One open conversation: what there is of it in the cache, then what comes, and what the user does. */
class Chat internal constructor(
    id: String?,
    private val cwd: String,
    private val agent: String?, // for a new one
    private val backend: Backend,
    private val cache: Cache,
    parent: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    /** Called after something has changed. */
    interface Listener {
        /** These rows have. */
        fun onRows(change: Change)

        /** Anything else has. */
        fun onStatus()
    }

    internal class Outgoing(val id: String, val text: String, val attached: List<Attached>) {
        /** When it has come back as a part of the conversation. */
        val arrival = CompletableDeferred<Unit>()
    }
    private class Live(val client: Client, val scope: CoroutineScope)

    /** Null until the first message of a new conversation has got through. */
    var id: String? = id
        private set

    /** Rows to show, and whether they are all there is. */
    val rows: List<Row> get() = transcript.rows
    var loading = id != null
        private set
    val running get() = conversation.running
    val plan: List<Step> get() = if (running) conversation.plan else emptyList()
    val title: String? get() = conversation.title
    /** Whether a terminal has it open. Until that closes, we can only read. */
    val terminal: Boolean get() = conversation.terminal
    val context: Context? get() = conversation.context

    /** What is left of the quota; empty until we know. */
    var limits: List<Limit> = emptyList()
        private set

    /** The model and how much it thinks. */
    val model: String? get() {
        val listed = if (conversation.model == null) backend.sessions.value?.find { it.id == id } else null
        return listOfNotNull(conversation.model ?: listed?.model, conversation.thinking ?: listed?.thinking).joinToString(" · ").ifEmpty { null }
    }
    var isDeleted = false
        private set

    /** What the agent asks, for the user to [answer]. */
    val question: Permission? get() = conversation.waiting?.takeIf { it.requestId != answered }
    fun describe(question: Permission): Question = transcript.question(question)

    /** What went wrong last, until [send] or [clearError]. */
    var error: String? = null
        private set

    /** What [loadSettings] got. */
    var settings: List<Setting>? = null
        private set

    /** Whether a [choose] is under way. */
    var choosing = false
        private set

    /** What goes with the next message. */
    var attached: List<Attached> = emptyList()
        private set

    /** Text that could not be sent, to go on editing. */
    var returned: String? = null
        private set
    var listener: Listener? = null
        set(value) {
            field = value
            if (value != null) limitsWanted.trySend(Unit)
        }
    private val limitsWanted = Channel<Unit>(Channel.CONFLATED)

    private val job = Job(parent.coroutineContext[Job])
    private val scope = parent + job
    private var conversation = Conversation(cwd)
    private var transcript = Transcript(conversation)
    private val outgoing = ArrayList<Outgoing>()
    private val creating = Mutex()
    private var live: Live? = null
    private var answered: String? = null
    private var users = 0
    private var isNew = false // we have started it

    init {
        scope.launch {
            if (id != null) load(id)
            backend.client.collectLatest { client ->
                if (client == null) return@collectLatest
                coroutineScope {
                    live = Live(client, this)
                    try {
                        this@Chat.id?.let { launch { follow(client, it) } }
                        launch { watchLimits(client) }
                        for (message in outgoing.toList()) launch { deliver(client, this@coroutineScope, message) }
                        awaitCancellation()
                    } finally {
                        live = null
                    }
                }
            }
        }
    }

    internal fun retain() { users++ }

    /** What is on its way is still delivered. If the user is [done] and has said nothing, there is nothing to keep. */
    fun release(done: Boolean = false) {
        users--
        val id = id
        if (done && users <= 0 && isNew && id != null && rows.isEmpty() && outgoing.isEmpty()) backend.discard(id)
        closeIfDone()
    }

    private fun closeIfDone() { if (users <= 0 && outgoing.isEmpty()) close() }

    internal fun close() {
        backend.ended(this)
        job.cancel()
    }

    internal fun deleted() {
        isDeleted = true
        listener?.onStatus()
        close()
    }

    fun attach(picture: Attached) {
        if (attached.size < MAX_ATTACHED && attached.none { it.picture == picture.picture }) attached += picture
        listener?.onStatus()
    }

    fun detach(picture: Attached) {
        attached -= picture
        listener?.onStatus()
    }

    /** With what is [attached]. */
    fun send(text: String) {
        val message = Outgoing(UUID.randomUUID().toString(), text.trim('\n'), attached)
        attached = emptyList()
        outgoing += message
        error = null
        show()
        live?.let { it.scope.launch { deliver(it.client, it.scope, message) } }
    }

    fun answer(question: Permission, option: Permission.Option) {
        answered = question.requestId
        act { it.answer(id!!, question.requestId, option.id) }
        listener?.onStatus()
    }

    /** A conversation has settings once it exists, so a new one is started. */
    fun loadSettings() {
        val live = live ?: return fail("Not connected.")
        act {
            settings = it.settings(start(live))
            listener?.onStatus()
        }
    }

    fun choose(setting: String, value: String) {
        val live = live ?: return fail("Not connected.")
        error = null
        choosing = true
        listener?.onStatus()
        live.scope.launch {
            try {
                settings = live.client.set(start(live), setting, value)
                limitsWanted.trySend(Unit) // other models have others
            } catch (e: RpcException) {
                error = e.message
            } catch (_: ConnectionException) {
                error = "Not connected."
            } finally {
                choosing = false
                listener?.onStatus()
            }
        }
    }

    /** Gets what has been said in the terminal. */
    fun refresh() = act { it.refresh(id!!) }

    fun stop() = act { it.cancel(id!!) }

    /** Shows all of a tool call, or less of it again. */
    fun toggle(row: Row.Call) { transcript.toggle(row.item)?.let { listener?.onRows(it) } }

    fun clearError() { error = null }
    fun takeReturned(): String? = returned.also { returned = null }

    private fun act(action: suspend (Client) -> Unit) {
        val live = live ?: return fail("Not connected.")
        live.scope.launch {
            try {
                action(live.client)
            } catch (e: RpcException) {
                fail(e.message.orEmpty())
            } catch (_: ConnectionException) {
                fail("Not connected.")
            }
        }
    }

    private fun fail(message: String) {
        error = message
        answered = null // ask again
        listener?.onStatus()
    }

    private suspend fun load(id: String) {
        // Put together elsewhere, since it may be long. Nobody else has it yet.
        val loaded = Conversation(cwd)
        val rows = Transcript(loaded)
        withContext(io) {
            attempt { cache.history(id).read(loaded::apply) }
            rows.update(emptyList())
        }
        conversation = loaded
        transcript = rows
        if (rows.rows.isNotEmpty()) {
            loading = false
            listener?.onRows(Change(0, 0, rows.rows.size))
        }
        show()
    }

    /** Writes what comes to the cache and then shows it, as much at once as there is. */
    private suspend fun follow(client: Client, id: String): Unit = coroutineScope {
        val updates = Channel<Update>(Channel.UNLIMITED)
        val following = launch {
            while (true) {
                try {
                    client.follow(id, conversation.lastSeq).collect(updates::send)
                } catch (e: RpcException) {
                    if (e.code == NOT_FOUND) return@launch deleted()
                    fail(e.message.orEmpty()) // the agent may be starting
                    delay(RETRY_MS)
                } catch (_: ConnectionException) {
                    return@launch // for good; the backend's state tells
                }
            }
        }
        val history = cache.history(id)
        var caching = true // until something is missing in it
        try {
            while (true) {
                val batch = arrayListOf(updates.receive())
                while (batch.size < MAX_BATCH) batch += updates.tryReceive().getOrNull() ?: break
                caching = caching && withContext(NonCancellable + io) { attempt { write(history, batch) } }
                if (Update.Deleted in batch) return@coroutineScope deleted()
                val wasRunning = running
                batch.forEach(conversation::apply)
                if (wasRunning && !running) limitsWanted.trySend(Unit)
                if (conversation.complete) {
                    if (loading) error = null
                    loading = false
                }
                outgoing.removeAll { message -> conversation.has(message.id).also { if (it) message.arrival.complete(Unit) } }
                show()
                closeIfDone()
            }
        } finally {
            following.cancel()
            withContext(NonCancellable + io) { attempt { history.close() } }
        }
    }

    /** Asks for them now and then while somebody looks, and when a turn has ended. */
    private suspend fun watchLimits(client: Client) {
        while (true) {
            var wait = LIMITS_MS
            val id = id
            if (id != null && listener != null) {
                try {
                    limits = client.usage(id)
                    listener?.onStatus()
                } catch (_: RpcException) { // the agent may be starting
                    wait = RETRY_MS * 3
                } catch (_: ConnectionException) {
                    wait = RETRY_MS
                }
            }
            withTimeoutOrNull(wait) { limitsWanted.receive() }
        }
    }

    private fun write(history: History, batch: List<Update>) {
        val events = ArrayList<Update.Event>()
        for (update in batch) {
            if (update == Update.Reset || (update is Update.Event && update.startsOver)) {
                events.clear()
                history.clear()
            }
            if (update is Update.Event) events += update
        }
        history.add(events)
    }

    private suspend fun deliver(client: Client, live: CoroutineScope, message: Outgoing) {
        try {
            val id = start(Live(client, live))
            withContext(Dispatchers.Default) { client.send(id, message.text, message.id, message.attached.map { it.data }) } // returns when the agent is done
            withTimeoutOrNull(ARRIVAL_MS) { message.arrival.await() } // or it would be gone from the screen until then
        } catch (e: RpcException) {
            returned = listOfNotNull(returned, message.text).joinToString("\n\n")
            attached = (message.attached + attached).take(MAX_ATTACHED)
            fail("Not sent: ${e.message}")
        } catch (_: ConnectionException) {
            return // for good: it stays, in case the user pairs again
        }
        outgoing.remove(message)
        show()
        closeIfDone()
    }

    /** Makes sure that the conversation exists, and returns its id. */
    private suspend fun start(live: Live): String = creating.withLock {
        id ?: live.client.newSession(cwd, agent).id.also {
            id = it
            isNew = true
            backend.started(this, it)
            live.scope.launch { follow(live.client, it) }
            limitsWanted.trySend(Unit)
        }
    }

    private fun show() {
        transcript.update(outgoing.map { Draft(it.text, it.attached.map(Attached::picture)) })?.let { listener?.onRows(it) }
        listener?.onStatus()
    }

    companion object {
        const val MAX_ATTACHED = 10
        private const val NOT_FOUND = -32002
        private const val RETRY_MS = 3_000L
        private const val ARRIVAL_MS = 10_000L
        private const val LIMITS_MS = 60_000L
        private const val MAX_BATCH = 2_000
    }
}

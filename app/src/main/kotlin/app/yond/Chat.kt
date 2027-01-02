package app.yond

import app.yond.core.Attachment
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.Context
import app.yond.core.Conversation
import app.yond.core.Limit
import app.yond.core.PendingQuestions
import app.yond.core.Permission
import app.yond.core.Picture
import app.yond.core.RpcException
import app.yond.core.Session
import app.yond.core.Setting
import app.yond.core.Step
import app.yond.core.Update
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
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

    /** Whether that is since we are still reading the cache. Otherwise we wait for the daemon. */
    var reading = id != null
        private set

    /** Whether much is coming from the daemon, which is shown once it is all there. */
    var fetching = false
        private set

    /** How much of that has come, in percent, if we can tell. */
    var fetched: Int? = null
        private set

    /** Whether the daemon is looking what has been said elsewhere. */
    val updating: Boolean get() = latest?.updating == true

    /** Whether there are older messages than those in [rows]. See [loadOlder]. */
    var hasOlder = false
        private set
    val running get() = conversation.running
    val plan: List<Step> get() = if (running) conversation.plan else emptyList()
    val title: String? get() = conversation.title
    /** Whether a terminal has it open. Until that closes, we can only read. */
    val terminal: Boolean get() = conversation.terminal
    val backgroundShells: Int get() = conversation.backgroundShells
    val context: Context? get() = conversation.context

    /** What is left of the quota; empty until we know. */
    var limits: List<Limit> = emptyList()
        private set

    /** The name of its agent, or the id for a new conversation; null if we cannot tell. */
    val agentName: String? get() = latest?.agent ?: backend.sessions.value?.find { it.id == id }?.agent ?: agent

    /** Its folder as seen from the root folder the agent is confined to, if known. */
    val folder: String? get() = latest?.folder ?: backend.sessions.value?.find { it.id == id }?.folder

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

    /** Unanswered multiple-choice questions from an ask_question / AskUserQuestion tool call. */
    val pendingQuestions: PendingQuestions? get() = if (outgoing.isEmpty()) conversation.pendingQuestions else null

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
    private var transcript = Transcript(conversation, backend.showThoughts, backend.strings)
    private var latest: Session? = null // as the daemon has described it last
    private var size = FIRST_SIZE // how much of the cache we have read
    private var behind = false // the cache has more at its end than we do
    private var widening: Job? = null
    private var meanwhile = ArrayList<Update>() // what has come while that runs
    private val outgoing = ArrayList<Outgoing>()
    private val creating = Mutex()
    private var live: Live? = null
    private var answered: String? = null
    private var users = 0
    private var starting = false // creating the new session on the daemon

    init {
        scope.launch {
            if (id != null) load(id)
            backend.client.collectLatest { client ->
                if (client == null) return@collectLatest
                coroutineScope {
                    live = Live(client, this)
                    try {
                        val current = this@Chat.id
                        if (current != null) launch { follow(client, current) }
                        else if (outgoing.isEmpty()) launch {
                            try {
                                start(Live(client, this@coroutineScope))
                            } catch (e: RpcException) {
                                if (outgoing.isEmpty()) fail(e.message.orEmpty())
                            } catch (_: ConnectionException) {
                                // retried on the next connection
                            }
                        }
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

    /** What is on its way is still delivered. */
    fun release(done: Boolean = false) {
        users--
        closeIfDone()
    }

    private fun closeIfDone() { if (users <= 0 && outgoing.isEmpty() && !starting) close() }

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
        val live = live ?: return fail(backend.strings.notConnected)
        act {
            settings = it.settings(start(live))
            listener?.onStatus()
        }
    }

    fun choose(setting: String, value: String) {
        val live = live ?: return fail(backend.strings.notConnected)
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
                error = backend.strings.notConnected
            } finally {
                choosing = false
                listener?.onStatus()
            }
        }
    }

    /** Gives the conversation a title of the user's own. */
    fun rename(title: String) {
        val live = live ?: return fail(backend.strings.notConnected)
        act { it.rename(start(live), title) }
    }

    /** Gets what has been said in the terminal. */
    fun refresh() = act { it.refresh(id!!) }

    fun stop() = act { it.cancel(id!!) }

    /** Shows all of a tool call, or less of it again. */
    fun toggle(row: Row.Call) { transcript.toggle(row.item)?.let { listener?.onRows(it) } }

    /** Expands or collapses a coalesced group of tool calls. */
    fun toggle(row: Row.CallGroup) { transcript.toggleGroup(row.firstItem)?.let { listener?.onRows(it) } }

    internal fun showThoughts(show: Boolean) { transcript.showThoughts(show)?.let { listener?.onRows(it) } }

    fun clearError() { error = null }
    fun takeReturned(): String? = returned.also { returned = null }

    private fun act(action: suspend (Client) -> Unit) {
        val live = live ?: return fail(backend.strings.notConnected)
        live.scope.launch {
            try {
                action(live.client)
            } catch (e: RpcException) {
                fail(e.message.orEmpty())
            } catch (_: ConnectionException) {
                fail(backend.strings.notConnected)
            }
        }
    }

    private fun fail(message: String) {
        error = message
        answered = null // ask again
        listener?.onStatus()
    }

    private class Opened(val conversation: Conversation, val transcript: Transcript, val isAll: Boolean)

    /** Reads the end of the cache. Put together elsewhere, since it may be long. Nobody else has it yet. */
    private suspend fun open(id: String, size: Long): Opened = withContext(io) {
        val end = try {
            cache.history(id).readEnd(size)
        } catch (_: IOException) {
            History.End(emptyList(), emptyList(), isAll = true)
        }
        val conversation = Conversation(cwd, partial = !end.isAll)
        val thoughts = backend.showThoughts
        end.before.forEach(conversation::apply)
        end.events.forEach(conversation::apply)
        Opened(conversation, Transcript(conversation, thoughts, backend.strings).also { it.update(emptyList()) }, end.isAll)
    }

    private fun use(opened: Opened) {
        latest?.let { opened.conversation.apply(Update.Changed(it)) }
        opened.transcript.showThoughts(backend.showThoughts) // in case that has changed meanwhile
        val change = opened.transcript.replace(transcript, drafts())
        conversation = opened.conversation
        transcript = opened.transcript
        hasOlder = !opened.isAll
        if (rows.isNotEmpty() || conversation.complete) loading = false
        if (change != null) listener?.onRows(change)
        listener?.onStatus()
    }

    private suspend fun load(id: String) {
        use(open(id, size))
        reading = false
        listener?.onStatus()
    }

    /** Gets more of the conversation from the cache, if it [hasOlder]. */
    fun loadOlder() {
        val id = id ?: return
        if (!hasOlder || fetching || widening?.isActive == true) return
        meanwhile = ArrayList()
        widening = scope.launch {
            val more = open(id, size * 4)
            size *= 4
            for (update in meanwhile) if (update !is Update.Event || update.seq > more.conversation.lastSeq) more.conversation.apply(update)
            use(more)
        }
    }

    /** Writes what comes to the cache and then shows it, as much at once as there is. */
    private suspend fun follow(client: Client, id: String): Unit = coroutineScope {
        if (behind) {
            use(open(id, size))
            behind = false
        }
        val updates = Channel<Update>(Channel.UNLIMITED)
        val following = launch {
            while (true) {
                try {
                    client.follow(id, conversation.lastSeq, atOnce = true).collect(updates::send)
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
        var replaced = 0L // the event since which everything is new
        var from = conversation.lastSeq
        var received = from
        try {
            while (true) {
                val batch = arrayListOf(updates.receive())
                while (batch.size < MAX_BATCH) batch += updates.tryReceive().getOrNull() ?: break
                caching = caching && withContext(NonCancellable + io) { attempt { write(history, batch) } }
                if (Update.Deleted in batch) return@coroutineScope deleted()
                for (update in batch) when (update) {
                    is Update.Changed -> latest = update.session
                    is Update.Event -> {
                        received = update.seq
                        if (update.startsOver) replaced = update.seq
                    }
                    Update.Reset -> {
                        replaced = 1
                        received = 0
                        latest = null
                    }
                    Update.Deleted -> Unit
                }
                val last = latest?.lastSeq?.takeIf { it >= replaced } // of those we know to exist
                val startsOver = replaced > 0 && batch.any { it == Update.Reset || (it is Update.Event && it.startsOver) }
                if (!fetching && caching && (startsOver || maxOf(last ?: 0, received) - conversation.lastSeq > MANY)) {
                    // Showing it bit by bit would take most of the time, and nobody could read it.
                    widening?.cancelAndJoin()
                    from = if (replaced > 0) replaced else conversation.lastSeq
                    fetching = true
                }
                if (fetching && caching && (last == null || received < last)) {
                    fetched = last?.let { ((received - from) * 100 / maxOf(1, it - from)).toInt().coerceIn(0, 99) }
                    listener?.onStatus()
                    continue
                }
                val wasRunning = running
                if (fetching) {
                    size = FIRST_SIZE
                    val opened = open(id, size)
                    fetching = false
                    fetched = null
                    replaced = 0
                    use(opened)
                }
                if (!caching) hasOlder = false // the cache no longer goes on to what we have
                for (update in batch) {
                    if (update is Update.Event && update.seq <= conversation.lastSeq) continue // it was in the cache
                    conversation.apply(update)
                    if (widening?.isActive == true) meanwhile += update
                }
                if (wasRunning && !running) limitsWanted.trySend(Unit)
                if (conversation.complete) {
                    if (loading) error = null
                    loading = false
                }
                outgoing.removeAll { message -> conversation.has(message.id).also { if (it) message.arrival.complete(Unit) } }
                show()
                // A question may be older than what we have read.
                if (conversation.complete && conversation.waiting == null && (latest?.pendingPermissions ?: 0) > 0) loadOlder()
                closeIfDone()
            }
        } finally {
            behind = fetching
            fetching = false
            fetched = null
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
            fail(backend.strings.notSent(e.message.orEmpty()))
        } catch (_: ConnectionException) {
            return // for good: it stays, in case the user pairs again
        }
        outgoing.remove(message)
        show()
        closeIfDone()
    }

    /** Makes sure that the conversation exists, and returns its id. */
    private suspend fun start(live: Live): String = creating.withLock {
        id ?: run {
            starting = true
            try {
                live.client.newSession(cwd, agent).id.also {
                    id = it
                    backend.started(this, it)
                    live.scope.launch { follow(live.client, it) }
                    limitsWanted.trySend(Unit)
                    listener?.onStatus()
                }
            } finally {
                starting = false
                closeIfDone()
            }
        }
    }

    private fun show() {
        transcript.update(drafts())?.let { listener?.onRows(it) }
        listener?.onStatus()
    }

    private fun drafts() = outgoing.map { Draft(it.text, it.attached.map(Attached::picture)) }

    companion object {
        const val MAX_ATTACHED = 10
        private const val NOT_FOUND = -32002
        private const val RETRY_MS = 3_000L
        private const val ARRIVAL_MS = 10_000L
        private const val LIMITS_MS = 60_000L
        private const val MAX_BATCH = 2_000
        private const val MANY = 200 // events
        private const val FIRST_SIZE = 500_000L // bytes
    }
}

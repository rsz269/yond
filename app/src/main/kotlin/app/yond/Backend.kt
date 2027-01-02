package app.yond

import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.Folder
import app.yond.core.PairedServer
import app.yond.core.PairingLink
import app.yond.core.Picture
import app.yond.core.RpcException
import app.yond.core.Session
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where the pairing is kept, and what the user has chosen for the app. */
interface ServerStore {
    var showThoughts: Boolean
    fun load(): PairedServer?
    fun save(server: PairedServer?)
}

/**
 * The daemon we are paired with and its conversations, for the whole app. Everything here and in [Chat] happens on
 * [scope]'s one thread, and nothing blocks it. [folder] is where the caches go, one for each daemon.
 */
class Backend(
    private val store: ServerStore,
    private val folder: File,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1), // so that files are used in order
    private val lingerMs: Long = 5_000,
    internal val strings: Strings = Strings.Default,
) {
    private val _server = MutableStateFlow(store.load())
    private val _client = MutableStateFlow<Client?>(null)
    private val _state = MutableStateFlow<Client.State?>(null)
    private val _sessions = MutableStateFlow<List<Session>?>(null)
    private val chats = HashMap<String, Chat>()
    /** Whether conversations also show what the agents think. */
    @Volatile var showThoughts = store.showThoughts
        set(value) {
            field = value
            store.showThoughts = value
            for (chat in chats.values) chat.showThoughts(value)
        }
    private var cache = _server.value?.let(::cacheOf)
    private var wanted = false
    private var stopping: Job? = null
    private var listing: Job? = null

    val server: StateFlow<PairedServer?> = _server

    /** The connection, while there should be one. */
    val client: StateFlow<Client?> = _client
    val state: StateFlow<Client.State?> = _state

    /** All conversations, the latest first. Null until we know. */
    val sessions: StateFlow<List<Session>?> = _sessions

    init {
        scope.launch {
            _client.collectLatest { client ->
                if (client == null) _state.value = null else client.state.collect { _state.value = it }
            }
        }
        list()
    }

    /** Whether the app is on the screen. Only then are we connected, and a little longer in case it comes back. */
    fun setWanted(wanted: Boolean) {
        this.wanted = wanted
        stopping?.cancel()
        if (wanted) {
            connect()
        } else {
            stopping = scope.launch {
                delay(lingerMs)
                disconnect()
            }
        }
    }

    /** Fails with a [ConnectionException] or an [RpcException]. */
    suspend fun pair(link: PairingLink, deviceName: String) {
        val server = app.yond.core.pair(link, deviceName)
        store.save(server)
        use(server)
    }

    /** Forgets the daemon and everything from it. */
    fun unpair() {
        val cache = cache
        store.save(null)
        use(null)
        if (cache != null) scope.launch(io) { cache.deleteAll() }
    }

    /** The conversation [id], or a new one in the folder [cwd], with [agent]. Call [Chat.release] when it is no longer shown. */
    fun chat(id: String?, cwd: String, agent: String? = null): Chat {
        chats[id]?.let { return it.also(Chat::retain) }
        val chat = Chat(id, cwd, agent, this, checkNotNull(cache) { "not paired" }, scope, io)
        if (id != null) chats[id] = chat
        chat.retain()
        return chat
    }

    internal fun started(chat: Chat, id: String) { chats[id] = chat }
    internal fun ended(chat: Chat) { chats.values.remove(chat) }

    /** Where a new conversation can take place: first where there are some, the latest first, then everywhere else. */
    suspend fun folders(): List<Folder> {
        val used = sessions.value.orEmpty().map { Folder(it.cwd, it.folder ?: it.cwd) }
        val all = try {
            withTimeoutOrNull(FOLDERS_MS) { _client.value?.folders() }
        } catch (_: ConnectionException) {
            null
        } catch (_: RpcException) { // an older daemon
            null
        }
        return (used + all.orEmpty()).distinctBy { it.cwd }
    }

    /** Fails with a [ConnectionException] or an [RpcException]. */
    suspend fun rename(id: String, title: String) {
        val client = _client.value ?: throw ConnectionException(ConnectionException.Reason.UNREACHABLE)
        client.rename(id, title) // we are told of it like everybody else
    }

    /** Fails with a [ConnectionException] or an [RpcException]. */
    suspend fun delete(id: String) {
        val client = _client.value ?: throw ConnectionException(ConnectionException.Reason.UNREACHABLE)
        client.delete(id) // we are told of it like everybody else
    }

    /**
     * A small version of a picture in the conversation [id]. What we have got once stays as it is, even if the file changes
     * or goes. Otherwise it takes as long as it takes to get a connection, and may fail with an [RpcException].
     */
    suspend fun thumbnail(id: String, picture: Picture): ByteArray {
        val cache = checkNotNull(cache) { "not paired" }
        val name = sha256("${picture.blob} ${picture.occasion} ${picture.path}".toByteArray())
        withContext(io) { cache.picture(id, name) }?.let { return it }
        return picture(id, picture, THUMBNAIL_HEIGHT).also { withContext(io) { attempt { cache.savePicture(id, name, it) } } }
    }

    /** The whole picture, as [thumbnail] but never from the cache. */
    suspend fun picture(id: String, picture: Picture): ByteArray = picture(id, picture, null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun picture(id: String, picture: Picture, height: Int?): ByteArray =
        _client.filterNotNull().mapLatest { it.picture(id, picture, height) }.first()

    /** Gets the list anew. Fails with a [ConnectionException]. */
    suspend fun refresh() {
        withTimeoutOrNull(REFRESH_MS) { _client.value?.refresh() } ?: throw ConnectionException(ConnectionException.Reason.UNREACHABLE)
    }

    private fun cacheOf(server: PairedServer) = Cache(File(folder, server.id.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "server" }))

    private fun use(server: PairedServer?) {
        disconnect()
        for (chat in chats.values.toList()) chat.close()
        cache = server?.let(::cacheOf)
        _sessions.value = null
        _server.value = server
        list()
        if (wanted) connect()
    }

    private fun connect() {
        if (_client.value != null) return
        // Not on our thread: it talks to the network.
        _client.value = Client((_server.value ?: return).endpoint(), CoroutineScope(Dispatchers.Default))
    }

    private fun disconnect() {
        _client.value?.close()
        _client.value = null
    }

    /** Keeps the list up to date, in memory and on disk. */
    private fun list() {
        listing?.cancel()
        val cache = cache ?: return
        listing = scope.launch {
            _sessions.value = withContext(io) { cache.sessions() }.ifEmpty { null }
            launch {
                _sessions.collect { sessions ->
                    if (sessions != null) withContext(io) { attempt { cache.saveSessions(sessions) } }
                }
            }
            _client.collectLatest { client ->
                try {
                    client?.watchSessions()?.collect { now ->
                        val gone = _sessions.value.orEmpty().map { it.id } - now.mapTo(HashSet()) { it.id }
                        _sessions.value = now
                        for (id in gone) {
                            chats[id]?.deleted()
                            launch(io) { cache.delete(id) }
                        }
                    }
                } catch (_: ConnectionException) { // for good; `state` tells
                } catch (_: RpcException) { // not our daemon's way
                }
            }
        }
    }

    private companion object {
        const val REFRESH_MS = 15_000L
        const val FOLDERS_MS = 3_000L
        const val THUMBNAIL_HEIGHT = 400 // pixels
    }
}

internal fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).toHexString()

/** For writing to the cache: without room on the disk we just remember less. */
internal inline fun attempt(action: () -> Unit): Boolean = try {
    action()
    true
} catch (_: IOException) {
    false
}

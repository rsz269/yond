package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Stays connected to a daemon until [close], or until [scope] ends. */
class Client(
    private val endpoint: Endpoint,
    scope: CoroutineScope,
    private val retryDelaysMs: List<Long> = listOf(500, 1_000, 2_000, 5_000, 10_000, 30_000),
) {
    sealed interface State {
        data object Connecting : State
        data class Connected(val banner: Banner) : State

        /** If [final], trying again is pointless, and so everything fails with the same [reason]. */
        data class Offline(val reason: Reason, val final: Boolean) : State
    }

    private class Link(val state: State, val socket: RpcSocket? = null)

    /** What a follower or watcher receives: updates, and the end of each connection. */
    private sealed interface Delivery {
        class Of(val id: String, val update: Update) : Delivery
        class Lost(val socket: RpcSocket) : Delivery

        /** Somebody wants the list anew, and to know when it has come. */
        class Refresh(val done: CompletableDeferred<Unit>) : Delivery
    }

    private val link = MutableStateFlow(Link(State.Connecting))
    private val followers = MutableStateFlow(emptyMap<String, Channel<Delivery>>())
    private val watchers = MutableStateFlow(emptyList<Channel<Delivery>>())
    @kotlin.concurrent.Volatile private var agentNews: JsonObject? = null // the last that this connection has told of the agent
    private val hurry = Channel<Unit>(Channel.CONFLATED) // do not wait before the next try
    private val job = scope.launch { stayConnected() }

    val state: Flow<State> = link.map { it.state }.distinctUntilChanged()

    fun close() = job.cancel()

    suspend fun sessions(): List<Session> =
        socket().call("session/list").sessions()

    private fun JsonObject.sessions() = list("sessions").orEmpty().mapNotNull { Session.fromJson(it as? JsonObject) }

    /** All conversations, the latest first, and again whenever something about one changes, across lost connections. */
    fun watchSessions(): Flow<List<Session>> = flow {
        val deliveries = Channel<Delivery>(Channel.UNLIMITED)
        watchers.update { it + deliveries }
        var socket: RpcSocket? = null
        val refreshing = ArrayList<CompletableDeferred<Unit>>()
        try {
            while (true) {
                if (refreshing.isEmpty()) socket = socket(otherThan = socket)
                val known = try {
                    socket!!.call("session/list").sessions().associateByTo(HashMap()) { it.id }
                } catch (_: ConnectionException) {
                    refreshing.clear() // who waits notices by themselves
                    continue
                }
                var changed = true
                while (true) {
                    val delivery = deliveries.tryReceive().getOrNull() ?: run {
                        if (changed) emit(known.values.sortedByDescending { it.updatedAt })
                        changed = false
                        refreshing.forEach { it.complete(Unit) }
                        refreshing.clear()
                        deliveries.receive()
                    }
                    if (delivery is Delivery.Lost && delivery.socket === socket) break
                    if (delivery is Delivery.Refresh) {
                        refreshing += delivery.done
                        break
                    }
                    if (delivery !is Delivery.Of) continue
                    val session = (delivery.update as? Update.Changed)?.session
                    if (session == null) {
                        known.remove(delivery.id)
                    } else if (session.lastSeq >= (known[session.id]?.lastSeq ?: 0)) { // or it is from before the list
                        known[session.id] = session
                    }
                    changed = true
                }
            }
        } finally {
            watchers.update { it - deliveries }
        }
    }

    /**
     * Has [watchSessions] ask for the list again, for what the daemon is not told of, and returns when that is done.
     * Without a connection, tries to get one now. Fails with a [ConnectionException] if there is none.
     */
    suspend fun refresh() {
        val before = link.value
        if (before.socket == null) {
            hurry.trySend(Unit)
            val now = link.first { it.socket != null || (it !== before && it.state is State.Offline) || (it.state as? State.Offline)?.final == true }
            if (now.socket == null) throw ConnectionException((now.state as State.Offline).reason)
            return // it asks for the list by itself
        }
        val asked = watchers.value.map { watcher -> CompletableDeferred<Unit>().also { watcher.trySend(Delivery.Refresh(it)) } }
        coroutineScope {
            val lost = launch {
                link.first { it.socket !== before.socket }
                throw ConnectionException(Reason.UNREACHABLE)
            }
            asked.awaitAll()
            lost.cancel()
        }
    }

    /** The folder that the agents are confined to and those in it. None if they are not confined. */
    suspend fun folders(): List<Folder> {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        return socket.call("_yond/folders").list("folders").orEmpty().mapNotNull {
            Folder(it.text("cwd") ?: return@mapNotNull null, it.text("folder").orEmpty())
        }
    }

    /** Starts a conversation in a folder on the daemon's computer, with one of its [Banner.agents] or else the first. */
    suspend fun newSession(cwd: String, agent: String? = null): Session {
        val params = buildJsonObject {
            put("cwd", cwd)
            if (agent != null) put("agent", agent)
        }
        val answer = socket().call("session/new", params)
        return Session.fromJson(answer.obj("session")) ?: throw ConnectionException(Reason.PROTOCOL, "unexpected answer")
    }

    /**
     * The conversation from the event after [after] on, and then as it goes on, across lost connections.
     * No event is missing or comes twice. One follower per conversation at a time. With [atOnce], the daemon does not
     * look first whether the conversation has gone on elsewhere, but tells of that later.
     */
    fun follow(id: String, after: Long = 0, atOnce: Boolean = false): Flow<Update> = flow {
        val deliveries = Channel<Delivery>(Channel.UNLIMITED) // or a slow follower would hold up everything else
        followers.update {
            check(id !in it) { "already followed" }
            it + (id to deliveries)
        }
        var seq = after
        var socket: RpcSocket? = null
        try {
            while (true) {
                socket = socket(otherThan = socket)
                val answer = try {
                    socket.call("_yond/session/subscribe", params(id) {
                        put("after", seq)
                        if (atOnce) put("atOnce", true)
                    })
                } catch (_: ConnectionException) {
                    continue
                }
                if (answer.text("reset") == "true") {
                    seq = 0
                    emit(Update.Reset)
                }
                Session.fromJson(answer.obj("session"))?.let { emit(Update.Changed(it)) }
                for (delivery in deliveries) {
                    if (delivery is Delivery.Lost && delivery.socket === socket) break
                    val update = (delivery as? Delivery.Of)?.update ?: continue
                    if (update is Update.Event) {
                        if (update.seq <= seq) continue
                        seq = update.seq
                    }
                    emit(update)
                }
            }
        } finally {
            followers.update { it - id }
            withContext(NonCancellable) {
                try {
                    if (socket != null && link.value.socket === socket) socket.call("_yond/session/unsubscribe", params(id))
                } catch (_: ConnectionException) {
                } catch (_: RpcException) {
                }
            }
        }
    }

    /**
     * Sends a message, however long it takes to get a connection, and returns when the agent is done with it.
     * An [RpcException] means that it did not arrive. What comes of it is told to followers, with [messageId],
     * a new unique one.
     */
    suspend fun send(id: String, text: String, messageId: String, pictures: List<Attachment> = emptyList()) {
        val params = params(id) {
            put("messageId", messageId) // the daemon ignores what it already has, so we can repeat it
            putJsonArray("prompt") {
                if (text.isNotEmpty() || pictures.isEmpty()) addJsonObject {
                    put("type", "text")
                    put("text", text)
                }
                for (picture in pictures) addJsonObject {
                    put("type", "image")
                    put("mimeType", picture.mimeType)
                    put("data", Base64.encode(picture.data))
                }
            }
        }
        persistently { it.call("session/prompt", params) }
    }

    /**
     * The file of a picture in the conversation, or with [height] a small version of it, that high at most. Takes as
     * long as it takes to get a connection. An [RpcException] tells why there is none.
     */
    suspend fun picture(id: String, picture: Picture, height: Int? = null): ByteArray {
        val params = params(id) {
            if (picture.blob != null) put("blob", picture.blob) else put("path", picture.path)
            if (height != null) put("height", height)
        }
        val answer = persistently { it.call("_yond/picture", params) }
        return try {
            Base64.decode(answer.text("data").orEmpty())
        } catch (e: IllegalArgumentException) {
            throw ConnectionException(Reason.PROTOCOL, "unexpected answer", e)
        }
    }

    /** Stops what the agent is doing. */
    suspend fun cancel(id: String) {
        // Not later: by then it might be doing something else.
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        socket.call("session/cancel", params(id))
    }

    /** The limits that apply to the conversation's model, if the agent tells. */
    suspend fun usage(id: String): List<Limit> {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        return socket.call("_yond/usage", params(id)).list("limits").orEmpty().mapNotNull {
            val kind = when (it.text("kind")) {
                "session" -> Limit.Kind.SESSION
                "week" -> Limit.Kind.WEEK
                else -> return@mapNotNull null
            }
            Limit(kind, it.int("remaining") ?: return@mapNotNull null, it.text("resetsAt"))
        }
    }

    /** What the conversation is set to. */
    suspend fun settings(id: String): List<Setting> {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        return settings(socket.call("_yond/session/options", params(id)))
    }

    /** Changes a setting, and returns what all are then: others may have to change with it. */
    suspend fun set(id: String, setting: String, value: String): List<Setting> {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        return settings(
            socket.call("session/set_config_option", params(id) {
                put("configId", setting)
                put("value", value)
            }),
        )
    }

    private fun settings(answer: JsonObject) = answer.list("configOptions").orEmpty().mapNotNull { option ->
        val choices = option.list("options").orEmpty().mapNotNull { choice -> choice.text("value")?.let { Setting.Choice(it, choice.text("name") ?: it) } }
        val kind = when (option.text("category")) {
            "model" -> Setting.Kind.MODEL
            "thought_level" -> Setting.Kind.THINKING
            "mode" -> Setting.Kind.MODE
            else -> null
        }
        option.text("id")?.let { Setting(it, kind, option.text("currentValue"), choices) }
    }

    /** Has the daemon look whether the conversation has gone on in a terminal. Followers are told. */
    suspend fun refresh(id: String) {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        socket.call("_yond/session/refresh", params(id))
    }

    /** Gives the conversation a title of the user's own, which the agent does not overwrite. */
    suspend fun rename(id: String, title: String): Session {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        val answer = socket.call("_yond/session/rename", params(id) { put("title", title) })
        return Session.fromJson(answer.obj("session")) ?: throw ConnectionException(Reason.PROTOCOL, "unexpected answer")
    }

    /** Deletes the daemon's record. The agent may keep its own. */
    suspend fun delete(id: String) {
        val socket = link.value.socket ?: throw ConnectionException(Reason.UNREACHABLE)
        try {
            socket.call("_yond/session/delete", params(id))
        } catch (e: RpcException) {
            if (e.code != NOT_FOUND) throw e
        }
    }

    /** Does nothing if the request has been answered already. */
    suspend fun answer(id: String, requestId: String, optionId: String) {
        val params = params(id) {
            put("requestId", requestId)
            put("optionId", optionId)
        }
        try {
            persistently { it.call("_yond/permission/answer", params) }
        } catch (e: RpcException) {
            if (e.code != NOT_FOUND) throw e
        }
    }

    private suspend fun stayConnected() {
        var failures = 0
        while (true) {
            var socket: RpcSocket? = null
            val reason = try {
                agentNews = null
                socket = RpcSocket.open(endpoint, ::deliver)
                val banner = socket.banner()
                failures = 0
                link.value = Link(State.Connected(banner), socket)
                agentNews?.let(::tellAgent) // came just after the daemon had answered
                socket.awaitEnd().reason
            } catch (e: ConnectionException) {
                e.reason
            } catch (_: RpcException) {
                Reason.PROTOCOL
            } finally {
                withContext(NonCancellable) { socket?.close() }
            }
            val final = reason == Reason.NOT_PAIRED || reason == Reason.WRONG_CERTIFICATE
            link.value = Link(State.Offline(reason, final))
            if (socket != null) (followers.value.values + watchers.value).forEach { it.trySend(Delivery.Lost(socket)) }
            if (final) return
            withTimeoutOrNull(retryDelaysMs[minOf(failures++, retryDelaysMs.lastIndex)]) { hurry.receive() }
        }
    }

    private fun tellAgent(news: JsonObject) = link.update {
        if (it.state !is State.Connected) return@update it
        val banner = it.state.banner
        Link(State.Connected(banner.copy(agentReady = news.text("ready") == "true", agent = agentName(news) ?: banner.agent)), it.socket)
    }

    private fun deliver(method: String, params: JsonObject) {
        if (method == "_yond/agent") {
            agentNews = params
            return tellAgent(params)
        }
        val (id, update) = when (method) {
            "session/update" -> {
                val data = params.obj("update") ?: return
                (params.text("sessionId") ?: return) to Update.Event(params.obj("_meta").long("seq") ?: return, data)
            }
            "_yond/session/changed" -> Session.fromJson(params.obj("session"))?.let { it.id to Update.Changed(it) } ?: return
            "_yond/session/deleted" -> (params.text("sessionId") ?: return) to Update.Deleted
            else -> return
        }
        val delivery = Delivery.Of(id, update)
        followers.value[id]?.trySend(delivery)
        if (update !is Update.Event) watchers.value.forEach { it.trySend(delivery) }
    }

    /** The connection, once there is one. */
    private suspend fun socket(otherThan: RpcSocket? = null): RpcSocket {
        val found = link.first { (it.socket != null && it.socket !== otherThan) || (it.state as? State.Offline)?.final == true }
        return found.socket ?: throw ConnectionException((found.state as State.Offline).reason)
    }

    private suspend fun <T> persistently(call: suspend (RpcSocket) -> T): T {
        var socket: RpcSocket? = null
        while (true) {
            socket = socket(otherThan = socket)
            try {
                return call(socket)
            } catch (_: ConnectionException) {
            }
        }
    }

    private fun params(id: String, more: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("sessionId", id)
        more()
    }

    private companion object {
        const val NOT_FOUND = -32002
    }
}

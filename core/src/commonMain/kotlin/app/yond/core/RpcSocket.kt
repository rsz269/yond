package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A way to reach a daemon. Without a [token], all one can do over the network is pair. */
class Endpoint(internal val host: String, internal val token: String?, internal val connect: () -> ByteStream) {
    companion object {
        fun remote(host: String, port: Int, fingerprint: String, token: String?): Endpoint {
            val name = if (':' in host) "[$host]" else host
            return Endpoint("$name:$port", token) { connectTls(host, port, fingerprint, CONNECT_TIMEOUT_MS) }
        }
    }
}

/** The daemon answered a call with an error. */
class RpcException(val code: Int, message: String) : Exception(message)

/**
 * One connection to a daemon, for JSON-RPC calls. Once closed, it is finished.
 * [onNotification] is called on the thread that receives, one at a time, and must not block.
 */
class RpcSocket private constructor(private val web: WebSocket, private val onNotification: (method: String, params: JsonObject) -> Unit) {
    private val lock = Mutex() // guards the next three
    private val pending = HashMap<Int, CompletableDeferred<JsonObject>>()
    private var nextId = 1
    private var ended: ConnectionException? = null
    private val end = CompletableDeferred<ConnectionException>()

    private val reader = CoroutineScope(blocking).launch {
        val reason = try {
            while (true) handle(web.receive())
            @Suppress("UNREACHABLE_CODE") error("")
        } catch (e: ConnectionException) {
            e
        }
        val waiting = lock.withLock {
            ended = reason
            pending.values.toList()
        }
        waiting.forEach { it.completeExceptionally(reason) }
        web.release()
        end.complete(reason)
    }

    /** Waits for the connection to end, and returns why. */
    suspend fun awaitEnd(): ConnectionException = end.await()

    /** Fails with an [RpcException] or a [ConnectionException]. */
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject {
        val answer = CompletableDeferred<JsonObject>()
        val id = lock.withLock {
            ended?.let { throw ConnectionException(it.reason, cause = it) }
            nextId++.also { pending[it] = answer }
        }
        try {
            val request = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            }
            try {
                withContext(blocking) { web.send(request.toString()) }
            } catch (_: ConnectionException) {
                // The reader is about to find out too, and may know better why.
            }
            return answer.await()
        } finally {
            withContext(NonCancellable) { lock.withLock { pending.remove(id) } }
        }
    }

    suspend fun close() {
        withContext(blocking) { web.close() }
        reader.join()
    }

    private suspend fun handle(text: String) {
        try {
            val message = Json.parseToJsonElement(text).jsonObject
            message["method"]?.let {
                onNotification(it.jsonPrimitive.content, message["params"]?.jsonObject ?: JsonObject(emptyMap()))
                return
            }
            val answer = lock.withLock { pending[message["id"]?.jsonPrimitive?.intOrNull] } ?: return
            val error = message["error"]?.jsonObject
            if (error != null) {
                answer.completeExceptionally(RpcException(error.getValue("code").jsonPrimitive.int, error.getValue("message").jsonPrimitive.content))
            } else {
                answer.complete(message.getValue("result") as? JsonObject ?: JsonObject(emptyMap()))
            }
        } catch (e: SerializationException) {
            throw ConnectionException(Reason.PROTOCOL, "not JSON", e)
        } catch (e: IllegalArgumentException) {
            throw ConnectionException(Reason.PROTOCOL, "not JSON-RPC", e)
        } catch (e: NoSuchElementException) {
            throw ConnectionException(Reason.PROTOCOL, "not JSON-RPC", e)
        }
    }

    companion object {
        /** Fails with a [ConnectionException]. */
        suspend fun open(endpoint: Endpoint, onNotification: (method: String, params: JsonObject) -> Unit = { _, _ -> }): RpcSocket {
            var opened: RpcSocket? = null
            try {
                return withContext(blocking) {
                    val stream = endpoint.connect()
                    try {
                        val web = WebSocket(stream)
                        stream.readTimeoutMs = CONNECT_TIMEOUT_MS
                        web.handshake(endpoint.host, endpoint.token)
                        stream.readTimeoutMs = IDLE_TIMEOUT_MS
                        RpcSocket(web, onNotification).also { opened = it }
                    } catch (e: ConnectionException) {
                        stream.close()
                        throw e
                    }
                }
            } catch (e: CancellationException) { // perhaps just after it had opened
                withContext(NonCancellable) { opened?.close() }
                throw e
            }
        }
    }
}

private const val CONNECT_TIMEOUT_MS = 10_000

/** The daemon pings every 20 seconds, so a longer silence means that it, or the network, is gone. */
private const val IDLE_TIMEOUT_MS = 45_000

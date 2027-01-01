package app.yond.net

import java.util.concurrent.Executor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One WebSocket to a T3 server, speaking its RPC protocol (Effect RPC as JSON):
 *
 *     -> {"_tag":"Request","id":"1","tag":"server.probe","payload":{},"headers":[]}
 *     <- {"_tag":"Exit","requestId":"1","exit":{"_tag":"Success","value":...}}
 *
 * Never reopens: after [onClosed] it is finished. Everything runs on [worker], which must be a single thread.
 */
class RpcSocket(
    http: OkHttpClient,
    server: Server,
    key: ProofKey,
    private val worker: Executor,
    private val onOpen: () -> Unit,
    private val onClosed: (Failure) -> Unit,
) {
    private val pending = HashMap<String, (JSONObject?) -> Unit>()
    private var nextId = 1
    private var closed = false
    private val socket: WebSocket

    init {
        val url = server.url.newBuilder()
            .addPathSegment("ws")
            .addQueryParameter("orchestrationProtocol", ServerAuth.PROTOCOL_VERSION.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "DPoP ${server.accessToken}")
            .header("DPoP", key.signer().proof("GET", url, server.accessToken))
            .build()
        socket = http.newWebSocket(request, Listener())
    }

    /** Calls a method that answers once. [onResult] gets the value wrapped as {"value": ...}, or null on failure. */
    fun call(method: String, payload: JSONObject = JSONObject(), onResult: (JSONObject?) -> Unit) {
        if (closed) return onResult(null)
        val id = nextId++.toString()
        pending[id] = onResult
        socket.send(
            JSONObject()
                .put("_tag", "Request")
                .put("id", id)
                .put("tag", method)
                .put("payload", payload)
                .put("headers", JSONArray())
                .toString(),
        )
    }

    /** Closes without calling [onClosed]. */
    fun close() {
        if (closed) return
        finish()
        if (!socket.close(1000, null)) socket.cancel()
    }

    /** Gives up on the socket and reports why. Does nothing if it is already closed. */
    fun fail(failure: Failure) {
        if (closed) return
        finish()
        socket.cancel()
        onClosed(failure)
    }

    private fun finish() {
        closed = true
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it(null) }
    }

    private fun receive(text: String) {
        if (closed) return
        val message = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return fail(Failure.SERVER)
        }
        when (message.optString("_tag")) {
            "Exit" -> {
                val exit = message.optJSONObject("exit")
                pending.remove(message.optString("requestId"))?.invoke(exit?.takeIf { it.optString("_tag") == "Success" })
            }
            "Defect", "ClientProtocolError" -> fail(Failure.SERVER)
            // "Pong" is the server's keep-alive. "Chunk" belongs to streams, which nothing opens yet.
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = worker.execute { if (!closed) onOpen() }
        override fun onMessage(webSocket: WebSocket, text: String) = worker.execute { receive(text) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = worker.execute { fail(Failure.UNREACHABLE) }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            // A response means the server refused the upgrade; read it before OkHttp closes it.
            val failure = response?.let { ServerAuth.authFailure(it, Failure.PAIRING_LOST) } ?: Failure.UNREACHABLE
            worker.execute { fail(failure) }
        }
    }
}

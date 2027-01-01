package app.yond.net

import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

class FakeKey : ProofKey {
    @Volatile var deleted = false
    private val signer = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }.let { DpopSigner(it.private, it.public as ECPublicKey) }

    override fun signer() = signer
    override fun delete() { deleted = true }
}

class FakeStore(@Volatile var server: Server? = null) : ServerStore {
    override fun load() = server
    override fun save(server: Server) { this.server = server }
    override fun clear() { server = null }
}

/** Plays a T3 server. Change the vars to make it misbehave. */
class FakeT3 : Dispatcher() {
    @Volatile var protocol = 2
    @Volatile var tokenResponse: () -> MockResponse = { json("""{"access_token":"token-${++tokens}","token_type":"DPoP","expires_in":3600}""") }
    @Volatile var refuseUpgrade: MockResponse? = null
    @Volatile var probeExit = """{"_tag":"Success","value":{}}"""
    private var tokens = 0

    val tokenRequests = LinkedBlockingQueue<RecordedRequest>()
    val upgrades = LinkedBlockingQueue<RecordedRequest>()
    val rpcs = LinkedBlockingQueue<JSONObject>()
    val sockets = LinkedBlockingQueue<WebSocket>()
    val closings = LinkedBlockingQueue<Int>()

    override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
        "/.well-known/t3/environment" ->
            json("""{"environmentId":"env-1","label":"box","orchestrationProtocolVersion":$protocol,"capabilities":{"sessionKeyPairing":true}}""")
        "/oauth/token" -> { tokenRequests.add(request); tokenResponse() }
        "/ws" -> {
            upgrades.add(request)
            refuseUpgrade ?: MockResponse.Builder().webSocketUpgrade(Listener()).build()
        }
        else -> MockResponse(code = 404)
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { sockets.add(webSocket) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            rpcs.add(message)
            webSocket.send("""{"_tag":"Pong"}""")
            webSocket.send("""{"_tag":"Exit","requestId":"${message.getString("id")}","exit":$probeExit}""")
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closings.add(code)
            webSocket.close(1000, null)
        }
    }
}

fun json(body: String, code: Int = 200) =
    MockResponse.Builder().code(code).addHeader("content-type", "application/json").body(body).build()

fun authInvalid(extra: String = "") =
    json("""{"_tag":"EnvironmentAuthInvalidError","code":"auth_invalid","reason":"invalid_credential"$extra,"traceId":"t"}""", 401)

fun RecordedRequest.form(): Map<String, String> = body!!.utf8().split("&").associate { pair ->
    val (name, value) = pair.split("=").map { java.net.URLDecoder.decode(it, "UTF-8") }
    name to value
}

/** What the request's DPoP proof claims. */
fun RecordedRequest.proof() = JSONObject(String(Base64.getUrlDecoder().decode(headers["DPoP"]!!.split(".")[1])))

fun <T : Any> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: throw AssertionError("nothing arrived")

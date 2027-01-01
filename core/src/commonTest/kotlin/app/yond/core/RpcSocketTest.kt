package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class RpcSocketTest {
    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(10_000) { block() } }

    private suspend fun open(server: FakeServer, token: String? = null) = RpcSocket.open(Endpoint("box:1", token) { server })

    /** Answers each call with what [answer] makes of it. */
    private fun answering(answer: FakeServer.(JsonObject) -> Unit) = FakeServer { opcode, data ->
        if (opcode == 1) answer(Json.parseToJsonElement(data.decodeToString()).jsonObject)
    }

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private suspend fun assertFails(reason: Reason, block: suspend () -> Unit) =
        assertEquals(reason, assertFailsWith<ConnectionException> { block() }.reason)

    @Test fun handshake() = test {
        val server = FakeServer()
        open(server, token = "secret").close()
        assertTrue(server.request.startsWith("GET / HTTP/1.1\r\nHost: box:1\r\n"))
        assertTrue("\r\nAuthorization: Bearer secret\r\n" in server.request)
        assertTrue(server.closed)
        assertFalse("Authorization" in FakeServer().also { open(it).close() }.request)
    }

    @Test fun refusedHandshakes() = test {
        suspend fun refused(reason: Reason, response: (String) -> String) {
            val server = FakeServer(response)
            assertFails(reason) { open(server) }
            assertTrue(server.closed)
        }
        refused(Reason.NOT_PAIRED) { "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n" }
        refused(Reason.PROTOCOL) { "HTTP/1.1 200 OK\r\n\r\nhello" }
        refused(Reason.PROTOCOL) { FakeServer.accepted("wrong") }
        refused(Reason.PROTOCOL) { "SSH-2.0-OpenSSH\r\n\r\n" }
        refused(Reason.PROTOCOL) { "x".repeat(10_000) }
    }

    @Test fun callsAreMatchedWithTheirAnswers() = test {
        val held = ArrayList<JsonObject>()
        val socket = open(answering { call ->
            send("""{"jsonrpc":"2.0","method":"_yond/agent","params":{}}""") // notifications in between do no harm
            held += call
            if (held.size == 2) for (each in held.reversed()) send("""{"id":${each.text("id")},"result":{"to":"${each.text("method")}"}}""")
        })
        val answers = runBlocking { listOf("one", "two").map { async { socket.call(it).text("to") } }.map { it.await() } }
        assertEquals(listOf("one", "two"), answers)
        socket.close()
    }

    @Test fun errors() = test {
        val socket = open(answering { send("""{"id":${it.text("id")},"error":{"code":-32002,"message":"No such session"}}""") })
        val error = assertFailsWith<RpcException> { socket.call("x") }
        assertEquals(-32002, error.code)
        assertEquals("No such session", error.message)
        socket.close()
    }

    @Test fun messagesOfAllSizes() = test {
        // Around the borders of the three length formats and of the read buffer.
        for (size in listOf(0, 100, 125, 126, 127, 65_535, 65_536, 200_000)) {
            val text = "é".repeat(size / 2) + "x".repeat(size % 2)
            val socket = open(answering { send("""{"id":1,"result":{"echo":${it.getValue("params").jsonObject.getValue("text")}}}""") })
            assertEquals(text, socket.call("echo", JsonObject(mapOf("text" to kotlinx.serialization.json.JsonPrimitive(text)))).text("echo"))
            socket.close()
        }
    }

    @Test fun messagesInPiecesAndPings() = test {
        val pong = CompletableDeferred<String>()
        val socket = open(FakeServer { opcode, data ->
            if (opcode == 1) {
                val json = """{"id":1,"result":{"a":"é"}}""".encodeToByteArray()
                val cut = json.indexOf(0xc3.toByte()) + 1 // in the middle of a character
                sendRaw(frame(1, json.copyOf(cut), last = false))
                sendRaw(frame(9, "are you there".encodeToByteArray()))
                for (byte in frame(0, json.copyOfRange(cut, json.size))) sendRaw(byteArrayOf(byte)) // and byte by byte
            }
            if (opcode == 10) pong.complete(data.decodeToString())
        })
        assertEquals("é", socket.call("x").text("a"))
        assertEquals("are you there", pong.await())
        socket.close()
    }

    @Test fun nonsenseEndsTheConnection() = test {
        val bad = listOf<FakeServer.() -> Unit>(
            { send("nonsense") },
            { send("[]") },
            { send("""{"id":1}""") },
            { send("""{"id":1,"error":{}}""") },
            { sendRaw(byteArrayOf(0x81.toByte(), 0x80.toByte(), 0, 0, 0, 0)) }, // masked
            { sendRaw(byteArrayOf(0xc1.toByte(), 0)) }, // compressed, which we did not offer
            { sendRaw(byteArrayOf(0x80.toByte(), 0)) }, // a continuation of nothing
            { sendRaw(byteArrayOf(0x81.toByte(), 127, 0x7f, -1, -1, -1, -1, -1, -1, -1)) }, // absurdly long
            { sendRaw(byteArrayOf(0x81.toByte(), 127, -1, -1, -1, -1, -1, -1, -1, -1)) }, // negative
        )
        for ((i, act) in bad.withIndex()) {
            val server = answering { act() }
            val socket = open(server)
            assertEquals(Reason.PROTOCOL, assertFailsWith<ConnectionException>("$i") { socket.call("x") }.reason, "$i")
            socket.close()
            assertTrue(server.closed)
        }
    }

    @Test fun beingUnpairedFailsCallsNowAndLater() = test {
        val socket = open(answering { sendRaw(frame(8, byteArrayOf(0x11, 0x31))) }) // 4401
        assertFails(Reason.NOT_PAIRED) { socket.call("x") }
        assertFails(Reason.NOT_PAIRED) { socket.call("y") }
        socket.close()
    }

    @Test fun theConnectionDrops() = test {
        val socket = open(answering { hangUp() })
        assertFails(Reason.UNREACHABLE) { socket.call("x") }
        socket.close()
    }

    @Test fun closingFailsPendingCalls() = test {
        val asked = CompletableDeferred<Unit>()
        val socket = open(answering { asked.complete(Unit) })
        runBlocking {
            val call = async { assertFails(Reason.UNREACHABLE) { socket.call("x") } }
            asked.await()
            socket.close()
            call.await()
        }
    }

    @Test fun banner() = test {
        suspend fun bannerFrom(json: String) = open(answering { send("""{"id":1,"result":$json}""") }).run { try { banner() } finally { close() } }
        val common = """"agentInfo":{"name":"yondd","version":"2"},"_meta":{"serverId":"S","serverName":"box","agent":"""
        assertEquals(Banner("S", "box", "2", true, "agy 1"), bannerFrom("""{$common{"ready":true,"name":"agy","version":"1"}}}"""))
        val agents = ""","agents":[{"id":"claude","name":"Claude"},{}]}}"""
        assertEquals(listOf(Banner.Agent("claude", "Claude")), bannerFrom("""{$common{"ready":false}$agents""").agents)
        assertEquals(Banner("S", "box", "2", false, null), bannerFrom("""{$common{"ready":false}}}"""))
        assertFails(Reason.PROTOCOL) { bannerFrom("{}") }
    }

    @Test fun savedServers() {
        val server = PairedServer("S", "a \"box\"", "fe80::1", 7458, "ab", "T")
        assertEquals(server, PairedServer.fromJson(server.toJson()))
        for (json in listOf("", "{}", "[]", "nonsense", """{"id":1,"port":"x"}""")) assertEquals(null, PairedServer.fromJson(json))
    }
}

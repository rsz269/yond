package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class ClientTest {
    private val calls = ArrayList<String>()

    /** What each connection answers, in order: gets the method, its params, and how to answer. Null refuses the connection. */
    private fun test(
        vararg connections: (FakeServer.(method: String, params: JsonObject?, answer: (String) -> Unit) -> Unit)?,
        retryDelaysMs: List<Long> = listOf(1),
        block: suspend CoroutineScope.(Client) -> Unit,
    ) = runBlocking {
        withTimeout(10_000) {
            var count = 0
            val client = Client(Endpoint("box", null) {
                val serve = connections.getOrNull(count++) ?: throw ConnectionException(Reason.UNREACHABLE)
                FakeServer { opcode, data ->
                    if (opcode != 1) return@FakeServer
                    val call = Json.parseToJsonElement(data.decodeToString()).jsonObject
                    val method = call.text("method")!!
                    val answer = { result: String -> send("""{"id":${call.text("id")},$result}""") }
                    if (method == "initialize") {
                        answer(""""result":{"agentInfo":{"version":"1"},"_meta":{"serverId":"S","serverName":"box","agent":{"ready":true}}}""")
                    } else {
                        calls += method
                        serve(method, call.obj("params"), answer)
                    }
                }
            }, this, retryDelaysMs)
            try { block(client) } finally { client.close() }
        }
    }

    private fun session(lastSeq: Int, running: Boolean = false) =
        """{"sessionId":"s1","cwd":"/p","title":"T","updatedAt":"2026-01-01T00:00:00Z","_meta":{"lastSeq":$lastSeq,"running":$running,"pendingPermissions":0}}"""

    private fun FakeServer.event(seq: Int, session: String = "s1") =
        send("""{"method":"session/update","params":{"sessionId":"$session","update":{"n":$seq},"_meta":{"seq":$seq,"ts":0}}}""")

    private suspend fun seqs(client: Client, until: Long) =
        client.follow("s1").takeWhile { it !is Update.Event || it.seq < until }.toList().filterIsInstance<Update.Event>().map { it.seq }

    @Test fun tellsWhetherTheAgentIsReady() = test(
        { method, params, answer ->
            val ready = params.text("sessionId")
            if (method == "session/cancel") send("""{"method":"_yond/agent","params":{"ready":$ready,"name":"fake","version":"2"}}""")
            answer(""""result":{}""")
        },
    ) { client ->
        suspend fun until(ready: Boolean) = client.state.first { it is Client.State.Connected && it.banner.agentReady == ready }
        until(true)
        client.cancel("false")
        until(false)
        assertEquals("fake 2", (client.state.first() as Client.State.Connected).banner.agent)
        client.cancel("true") // on the same connection
        until(true)
        assertEquals(listOf("session/cancel", "session/cancel"), calls)
    }

    @Test fun watchesSessionsAcrossConnections() = test(
        { _, _, answer ->
            send("""{"method":"_yond/session/changed","params":{"session":${session(3, running = true)}}}""") // older than the list
            answer(""""result":{"sessions":[${session(7)}]}""")
            send("""{"method":"_yond/session/changed","params":{"session":${session(8, running = true)}}}""")
            send("""{"method":"_yond/session/changed","params":{"session":${session(1).replace("s1", "s2").replace("2026", "2027")}}}""")
            send("""{"method":"_yond/session/deleted","params":{"sessionId":"s1"}}""")
            hangUp()
        },
        { _, _, answer -> answer(""""result":{"sessions":[${session(9)}]}""") },
    ) { client ->
        val seen = client.watchSessions().map { list -> list.map { "${it.id} ${it.lastSeq}" } }
        val all = ArrayList<List<String>>()
        seen.first { all += it; it == listOf("s1 9") }
        // How much comes at once varies, but not what comes of it.
        val possible = listOf(listOf("s1 7"), listOf("s1 8"), listOf("s2 1", "s1 8"), listOf("s2 1"), listOf("s1 9"))
        assertEquals(all, possible.filter { it in all })
    }

    @Test fun refreshes() {
        var list = 0
        test({ _, _, answer -> answer(""""result":{"sessions":[${session(++list)}]}""") }) { client ->
            val seen = ArrayList<Long>()
            val watching = launch { client.watchSessions().collect { seen += it.single().lastSeq } }
            while (seen.isEmpty()) delay(1)
            client.refresh()
            client.refresh()
            assertEquals(listOf(1L, 2L, 3L), seen)
            watching.cancel()
        }
    }

    @Test fun refreshingConnectsAtOnce() = test(null, null, { _, _, _ -> }, retryDelaysMs = listOf(60_000)) { client ->
        client.state.first { it is Client.State.Offline }
        assertEquals(Reason.UNREACHABLE, assertFailsWith<ConnectionException> { client.refresh() }.reason)
        client.refresh()
        assertTrue(client.state.first() is Client.State.Connected)
    }

    @Test fun refreshingFailsWithTheConnection() = test({ _, _, answer -> if (calls.size == 1) answer(""""result":{"sessions":[]}""") else hangUp() }) { client ->
        val listed = CompletableDeferred<Unit>()
        val watching = launch { client.watchSessions().collect { listed.complete(Unit) } }
        listed.await()
        assertFailsWith<ConnectionException> { client.refresh() }
        watching.cancel()
    }

    @Test fun renames() = test({ method, params, answer ->
        assertEquals("_yond/session/rename", method)
        assertEquals("s1" to "Renamed", params.text("sessionId") to params.text("title"))
        answer(""""result":{"session":${session(1).replace(""""title":"T"""", """"title":"Renamed"""")}}""")
    }) { client ->
        client.state.first { it is Client.State.Connected }
        assertEquals("Renamed", client.rename("s1", "Renamed").title)
    }

    @Test fun deletes() = test({ method, params, answer ->
        if (params.text("sessionId") == "gone") answer(""""error":{"code":-32002,"message":"no"}""") else answer(""""result":{}""")
        assertEquals("_yond/session/delete", method)
    }) { client ->
        client.state.first { it is Client.State.Connected }
        client.delete("s1")
        client.delete("gone")
        assertEquals(2, calls.size)
    }

    @Test fun listsSessions() = test({ _, _, answer -> answer(""""result":{"sessions":[${session(7, running = true)},{"broken":1}]}""") }) { client ->
        assertEquals(listOf(Session("s1", "/p", "T", "2026-01-01T00:00:00Z", 7, true, 0)), client.sessions())
    }

    @Test fun followsAcrossConnections() = test(
        { _, params, answer ->
            assertEquals(0, params.long("after"))
            answer(""""result":{"session":${session(3)},"reset":false}""")
            for (i in 1..2) event(i)
            event(9, session = "other")
            hangUp()
        },
        null, // not back yet
        { method, params, answer ->
            if (method == "_yond/session/subscribe") {
                assertEquals(2, params.long("after"))
                hangUp() // while we ask
            } else answer(""""result":{}""")
        },
        { _, params, answer ->
            answer(""""result":{"session":${session(5)},"reset":false}""")
            if (params.long("after") == 2L) for (i in 2..5) event(i) // one we have
        },
    ) { client -> assertEquals(listOf(1L, 2L, 3L, 4L), seqs(client, until = 5)) }

    @Test fun startsOverWhenTheDaemonDid() = test(
        { _, _, answer ->
            answer(""""result":{"session":${session(2)},"reset":false}""")
            for (i in 1..2) event(i)
            hangUp()
        },
        { _, _, answer ->
            answer(""""result":{"session":${session(1)},"reset":true}""")
            event(1)
        },
    ) { client ->
        val seen = client.follow("s1").take(6).toList().map { if (it is Update.Event) it.seq else it::class.simpleName }
        assertEquals(listOf<Any?>("Changed", 1L, 2L, "Reset", "Changed", 1L), seen)
    }

    @Test fun stopsFollowing() = test({ method, _, answer ->
        answer(""""result":{"session":${session(1)}}""")
        if (method == "_yond/session/subscribe") event(1)
    }) { client ->
        repeat(2) { client.follow("s1").first { it is Update.Event } }
        assertEquals(listOf("subscribe", "unsubscribe", "subscribe", "unsubscribe"), calls.map { it.substringAfterLast("/") })
    }

    @Test fun messagesAreSentAgainWithTheSameId() {
        val ids = ArrayList<String?>()
        test(
            { _, params, _ -> ids += params.text("messageId"); hangUp() },
            null,
            { _, params, answer -> ids += params.text("messageId"); answer(""""result":{}""") },
        ) { client -> client.send("s1", "hello", "m1") }
        assertEquals(listOf<String?>("m1", "m1"), ids)
    }

    @Test fun refusedMessagesAreNot() = test({ _, _, answer -> answer(""""error":{"code":-32010,"message":"no agent"}""") }) { client ->
        assertEquals("no agent", assertFailsWith<RpcException> { client.send("s1", "hello", "m1") }.message)
        assertEquals(1, calls.size)
    }

    @Test fun cancelIsNotSentLater() = test(null, null) { client ->
        client.state.first { it is Client.State.Offline }
        assertFailsWith<ConnectionException> { client.cancel("s1") }
    }

    @Test fun anAnswerThatCameTooLateIsFine() = test({ _, _, answer -> answer(""""error":{"code":-32002,"message":"answered"}""") }) { client ->
        client.answer("s1", "r", "yes")
    }

    @Test fun givesUpWhenNoLongerPaired() = runBlocking {
        withTimeout(10_000) {
            var tries = 0
            val client = Client(Endpoint("box", null) { tries++; FakeServer({ "HTTP/1.1 401 Unauthorized\r\n\r\n" }) }, this, listOf(1))
            val following = async { assertFailsWith<ConnectionException> { client.follow("s1").toList() } }
            assertEquals(Reason.NOT_PAIRED, assertFailsWith<ConnectionException> { client.sessions() }.reason)
            assertEquals(Reason.NOT_PAIRED, following.await().reason)
            assertEquals(Client.State.Offline(Reason.NOT_PAIRED, final = true), client.state.first())
            assertTrue(tries == 1)
        }
    }
}

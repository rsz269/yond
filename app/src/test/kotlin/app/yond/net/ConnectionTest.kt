package app.yond.net

import app.yond.net.ConnectionState.Connected
import app.yond.net.ConnectionState.Connecting
import app.yond.net.ConnectionState.Offline
import app.yond.net.ConnectionState.Unpaired
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectionTest {
    private val t3 = FakeT3()
    private val web = MockWebServer().apply { dispatcher = t3 }
    private val key = FakeKey()
    private val store = FakeStore()
    private val states = LinkedBlockingQueue<ConnectionState>()

    @Before fun start() = web.start()
    @After fun stop() = web.close()

    private fun paired(expiresIn: Long = 3_600_000) =
        Server("env-1", "box", web.url("/"), "stored", System.currentTimeMillis() + expiresIn)

    private fun connection(lingerMs: Long = 50) =
        Connection(store, key, "Pixel", main = { it.run() }, lingerMs = lingerMs, firstRetryMs = 20)
            .apply { onStateChanged = states::add }

    private fun assertStates(vararg expected: ConnectionState) = expected.forEach { assertEquals(it, states.next()) }

    private fun assertQuiet() = assertNull(states.poll(200, TimeUnit.MILLISECONDS))

    @Test fun handshake() {
        store.server = paired()
        connection().setWanted(true)
        assertStates(Connecting("box"), Connected("box"))

        val upgrade = t3.upgrades.next()
        assertEquals("2", upgrade.url.queryParameter("orchestrationProtocol"))
        assertEquals("DPoP stored", upgrade.headers["Authorization"])
        assertEquals("GET", upgrade.proof().getString("htm"))
        assertEquals(web.url("/ws").toString(), upgrade.proof().getString("htu"))
        assertTrue(upgrade.proof().has("ath"))
        val rpc = t3.rpcs.next()
        assertEquals("Request", rpc.getString("_tag"))
        assertEquals("server.probe", rpc.getString("tag"))
        assertEquals("a token that is still good is not renewed", 0, t3.tokenRequests.size)
    }

    @Test fun renewsAnExpiredTokenFirst() {
        store.server = paired(expiresIn = -1)
        connection().setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        assertEquals("DPoP token-1", t3.upgrades.next().headers["Authorization"])
        assertEquals("token-1", store.server?.accessToken)
    }

    @Test fun withoutAPairing() {
        connection().setWanted(true)
        assertStates(Unpaired)
        assertQuiet()
    }

    @Test fun pairingConnectsAndIsRemembered() {
        val connection = connection()
        connection.setWanted(true)
        assertStates(Unpaired)
        val results = LinkedBlockingQueue<String>()
        connection.pair(PairingLink.parse("${web.url("/pair")}#token=CODE")!!) { results.add(it?.name ?: "paired") }
        assertEquals("paired", results.next())
        assertStates(Connecting("box"), Connected("box"))
        assertEquals("env-1", store.server?.environmentId)
    }

    @Test fun aFailedPairingKeepsTheOldOne() {
        store.server = paired()
        val connection = connection()
        connection.setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        t3.tokenResponse = { authInvalid() }
        val results = LinkedBlockingQueue<String>()
        connection.pair(PairingLink.parse("${web.url("/pair")}#token=OLD")!!) { results.add(it?.name ?: "paired") }
        assertEquals("REJECTED", results.next())
        assertEquals("stored", store.server?.accessToken)
        assertQuiet()
    }

    @Test fun reconnectsWhenTheSocketDrops() {
        store.server = paired()
        connection().setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        t3.sockets.next().close(1001, "restarting")
        assertStates(Offline("box", Failure.UNREACHABLE), Connecting("box"), Connected("box"))
    }

    @Test fun retriesWhenTheServerFailsTheHandshake() {
        store.server = paired()
        t3.probeExit = """{"_tag":"Failure","cause":[]}"""
        connection().setWanted(true)
        assertStates(Connecting("box"), Offline("box", Failure.SERVER))
        t3.probeExit = """{"_tag":"Success","value":{}}"""
        do { val state = states.next() } while (state != Connected("box"))
    }

    @Test fun aRevokedPairingIsNotRetried() {
        store.server = paired()
        t3.refuseUpgrade = authInvalid(""","credentialFailureReason":"session_revoked"""")
        connection().setWanted(true)
        assertStates(Connecting("box"), Offline("box", Failure.PAIRING_LOST))
        assertQuiet()
        assertEquals(1, t3.upgrades.size)
    }

    @Test fun aWrongClockIsNotMistakenForALostPairing() {
        store.server = paired()
        t3.refuseUpgrade = authInvalid(""","dpopFailureReason":"time_window"""")
        connection().setWanted(true)
        assertStates(Connecting("box"), Offline("box", Failure.CLOCK))
    }

    @Test fun disconnectsAfterLeavingTheScreenForAWhile() {
        store.server = paired()
        val connection = connection()
        connection.setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        connection.setWanted(false)
        assertEquals(1000, t3.closings.next())
        connection.setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
    }

    @Test fun aShortAbsenceKeepsTheSocket() {
        store.server = paired()
        val connection = connection(lingerMs = 60_000)
        connection.setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        connection.setWanted(false)
        connection.setWanted(true)
        assertQuiet()
        assertEquals(1, t3.upgrades.size)
    }

    @Test fun unpairingForgetsEverything() {
        store.server = paired()
        val connection = connection()
        connection.setWanted(true)
        assertStates(Connecting("box"), Connected("box"))
        connection.unpair()
        assertStates(Unpaired)
        assertNull(store.server)
        assertTrue(key.deleted)
        assertEquals(1000, t3.closings.next())
    }
}

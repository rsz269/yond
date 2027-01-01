package app.yond.net

import java.util.concurrent.LinkedBlockingQueue
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Checks our idea of the protocol against a real T3 server; scripts/test-live.sh runs it. Skipped otherwise. */
class LiveServerTest {
    @Test fun pairsRenewsAndConnects() {
        val url = System.getenv("T3_PAIRING_URL")
        assumeTrue(url != null)
        val link = PairingLink.parse(url!!)!!
        val key = FakeKey()
        val auth = ServerAuth(OkHttpClient(), key, "live test")

        val paired = auth.pair(link)
        val renewed = auth.renew(paired)
        assertEquals(paired.environmentId, renewed.environmentId)
        assertNotEquals(paired.accessToken, renewed.accessToken)

        val states = LinkedBlockingQueue<ConnectionState>()
        val connection = Connection(FakeStore(renewed), key, "live test", main = { it.run() })
        connection.onStateChanged = states::add
        connection.setWanted(true)
        assertEquals(ConnectionState.Connecting(paired.label), states.next())
        assertEquals(ConnectionState.Connected(paired.label), states.next())

        try {
            auth.pair(link)
            throw AssertionError("a code should work only once")
        } catch (e: ServerException) {
            assertEquals(Failure.REJECTED, e.failure)
        }

        // Someone else's key must not be able to use the token.
        val stolen = Connection(FakeStore(renewed), FakeKey(), "thief", main = { it.run() })
        val stolenStates = LinkedBlockingQueue<ConnectionState>()
        stolen.onStateChanged = stolenStates::add
        stolen.setWanted(true)
        assertEquals(ConnectionState.Connecting(paired.label), stolenStates.next())
        assertEquals(ConnectionState.Offline(paired.label, Failure.PAIRING_LOST), stolenStates.next())
        connection.unpair()
        stolen.unpair()
    }
}

package app.yond.net

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerAuthTest {
    private val t3 = FakeT3()
    private val web = MockWebServer().apply { dispatcher = t3 }
    private val auth = ServerAuth(OkHttpClient(), FakeKey(), "Pixel")
    private val link get() = PairingLink.parse(web.url("/pair").toString() + "#token=CODE")!!

    @Before fun start() = web.start()
    @After fun stop() = web.close()

    private fun failure(block: () -> Unit): Failure = try {
        block()
        throw AssertionError("should have failed")
    } catch (e: ServerException) {
        e.failure
    }

    @Test fun pairs() {
        val before = System.currentTimeMillis()
        val server = auth.pair(link)

        assertEquals("env-1", server.environmentId)
        assertEquals("box", server.label)
        assertEquals(web.url("/"), server.url)
        assertEquals("token-1", server.accessToken)
        assertTrue(server.tokenExpiresAt >= before + 3_600_000)

        val request = t3.tokenRequests.next()
        val form = request.form()
        assertEquals("CODE", form["subject_token"])
        assertEquals("urn:t3:params:oauth:token-type:environment-bootstrap", form["subject_token_type"])
        assertEquals("orchestration:read orchestration:operate", form["scope"])
        assertEquals("yond (Pixel)", form["client_label"])
        assertEquals("POST", request.proof().getString("htm"))
        assertEquals(web.url("/oauth/token").toString(), request.proof().getString("htu"))
    }

    @Test fun renewsWithTheOldToken() {
        val paired = auth.pair(link)
        t3.tokenRequests.next()
        val renewed = auth.renew(paired)

        assertEquals("token-2", renewed.accessToken)
        assertEquals(paired.environmentId, renewed.environmentId)
        val form = t3.tokenRequests.next().form()
        assertEquals("token-1", form["subject_token"])
        assertEquals("urn:ietf:params:oauth:token-type:access_token", form["subject_token_type"])
        assertFalse("the server refuses renewals that name scopes", "scope" in form)
    }

    @Test fun anIncompatibleServerDoesNotUseUpTheCode() {
        t3.protocol = 3
        assertEquals(Failure.INCOMPATIBLE, failure { auth.pair(link) })
        assertEquals(0, t3.tokenRequests.size)
    }

    @Test fun explainsRefusals() {
        val paired = auth.pair(link)
        t3.tokenResponse = { authInvalid() }
        assertEquals(Failure.REJECTED, failure { auth.pair(link) })
        assertEquals(Failure.PAIRING_LOST, failure { auth.renew(paired) })
        t3.tokenResponse = { authInvalid(""","dpopFailureReason":"time_window"""") }
        assertEquals(Failure.CLOCK, failure { auth.pair(link) })
        t3.tokenResponse = { json("{}", 500) }
        assertEquals(Failure.SERVER, failure { auth.renew(paired) })
        t3.tokenResponse = { json("{}") }
        assertEquals(Failure.SERVER, failure { auth.renew(paired) })
    }

    @Test fun otherWebServers() {
        web.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = MockResponse(body = "<html>hello</html>")
        }
        assertEquals(Failure.NOT_T3, failure { auth.pair(link) })
    }

    @Test fun unreachable() {
        val gone = link
        web.close()
        assertEquals(Failure.UNREACHABLE, failure { auth.pair(gone) })
    }
}

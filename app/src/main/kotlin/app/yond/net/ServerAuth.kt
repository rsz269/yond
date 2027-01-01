package app.yond.net

import androidx.annotation.StringRes
import app.yond.R
import java.io.IOException
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

/** Why talking to the server failed, in terms the user can act on. */
enum class Failure(@StringRes val message: Int) {
    BAD_LINK(R.string.failure_bad_link),
    UNREACHABLE(R.string.failure_unreachable),
    NOT_T3(R.string.failure_not_t3),
    INCOMPATIBLE(R.string.failure_incompatible),
    REJECTED(R.string.failure_rejected),
    PAIRING_LOST(R.string.failure_pairing_lost),
    CLOCK(R.string.failure_clock),
    SERVER(R.string.failure_server),
}

class ServerException(val failure: Failure, cause: Throwable? = null) : Exception(failure.name, cause)

/** T3's pairing and token endpoints. Calls block and throw [ServerException]. */
class ServerAuth(
    private val http: OkHttpClient,
    private val key: ProofKey,
    private val deviceName: String,
) {

    /** Trades the one-time code for an access token bound to this device's key. */
    fun pair(link: PairingLink): Server {
        // First, so that a server we cannot talk to does not use up the code.
        val description = describe(link.server)
        val token = requestToken(link.server, link.code, "urn:t3:params:oauth:token-type:environment-bootstrap", Failure.REJECTED) {
            add("scope", SCOPES)
            add("client_label", "yond ($deviceName)")
            add("client_device_type", "mobile")
            add("client_os", "Android")
        }
        return Server(description.environmentId, description.label, link.server, token.value, token.expiresAt)
    }

    /** Gets a fresh token. Works with an expired one too, for as long as the pairing itself lasts. */
    fun renew(server: Server): Server {
        val token = requestToken(server.url, server.accessToken, ACCESS_TOKEN, Failure.PAIRING_LOST) {}
        return server.copy(accessToken = token.value, tokenExpiresAt = token.expiresAt)
    }

    private class Description(val environmentId: String, val label: String)

    private fun describe(server: HttpUrl): Description {
        val request = Request.Builder().url(server.newBuilder().addPathSegments(".well-known/t3/environment").build()).build()
        return execute(request) { response ->
            if (!response.isSuccessful) throw ServerException(Failure.NOT_T3)
            val json = try {
                JSONObject(response.body.string())
            } catch (e: JSONException) {
                throw ServerException(Failure.NOT_T3, e)
            }
            val id = json.optString("environmentId").ifEmpty { throw ServerException(Failure.NOT_T3) }
            // Without session keys, tokens cannot be renewed.
            val capabilities = json.optJSONObject("capabilities")
            if (json.optInt("orchestrationProtocolVersion") != PROTOCOL_VERSION ||
                capabilities?.optBoolean("sessionKeyPairing") != true
            ) throw ServerException(Failure.INCOMPATIBLE)
            Description(id, json.optString("label").ifEmpty { server.host })
        }
    }

    private class Token(val value: String, val expiresAt: Long)

    private fun requestToken(
        server: HttpUrl,
        subject: String,
        subjectType: String,
        onRejected: Failure,
        extra: FormBody.Builder.() -> Unit,
    ): Token {
        val url = server.newBuilder().addPathSegments("oauth/token").build()
        val body = FormBody.Builder()
            .add("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
            .add("subject_token", subject)
            .add("subject_token_type", subjectType)
            .add("requested_token_type", ACCESS_TOKEN)
            .apply(extra)
            .build()
        val request = Request.Builder().url(url).post(body).header("DPoP", key.signer().proof("POST", url)).build()
        return execute(request) { response ->
            if (!response.isSuccessful) throw ServerException(authFailure(response, onRejected))
            try {
                val json = JSONObject(response.body.string())
                Token(json.getString("access_token"), System.currentTimeMillis() + json.getLong("expires_in") * 1000)
            } catch (e: JSONException) {
                throw ServerException(Failure.SERVER, e)
            }
        }
    }

    private fun <T> execute(request: Request, read: (Response) -> T): T = try {
        http.newCall(request).execute().use(read)
    } catch (e: IOException) {
        throw ServerException(Failure.UNREACHABLE, e)
    }

    companion object {
        const val PROTOCOL_VERSION = 2 // T3's ORCHESTRATION_PROTOCOL_VERSION

        private const val ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token"

        /** Read conversations, and act in them: send messages, answer approvals. Nothing else. */
        private const val SCOPES = "orchestration:read orchestration:operate"

        /** What an error response to an authenticated request means. */
        fun authFailure(response: Response, onRejected: Failure): Failure = when (response.code) {
            401 -> {
                val reason = try {
                    JSONObject(response.body.string()).optString("dpopFailureReason")
                } catch (_: JSONException) {
                    ""
                } catch (_: IOException) {
                    ""
                }
                if (reason == "time_window") Failure.CLOCK else onRejected
            }
            426 -> Failure.INCOMPATIBLE
            else -> Failure.SERVER
        }
    }
}

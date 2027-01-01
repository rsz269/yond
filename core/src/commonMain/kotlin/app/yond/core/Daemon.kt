package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** How the daemon introduces itself. */
data class Banner(
    val serverId: String, // lasting, whatever its address
    val serverName: String,
    val version: String,
    val agentReady: Boolean,
    val agent: String?, // name and version; null until the agent has run once
    val agents: List<Agent> = emptyList(), // to have conversations with
) {
    data class Agent(val id: String, val name: String)
}

/** A daemon this device is paired with. The [token] is a secret. */
data class PairedServer(val id: String, val name: String, val host: String, val port: Int, val fingerprint: String, val token: String) {
    fun endpoint() = Endpoint.remote(host, port, fingerprint, token)

    fun toJson(): String = buildJsonObject {
        put("id", id)
        put("name", name)
        put("host", host)
        put("port", port)
        put("fingerprint", fingerprint)
        put("token", token)
    }.toString()

    companion object {
        /** Null if [json] is not from [toJson]. */
        fun fromJson(json: String): PairedServer? = try {
            val fields = Json.parseToJsonElement(json).jsonObject
            PairedServer(
                fields.string("id"), fields.string("name"), fields.string("host"), fields.getValue("port").jsonPrimitive.int,
                fields.string("fingerprint"), fields.string("token"),
            )
        } catch (_: IllegalArgumentException) { // includes SerializationException
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }
}

const val NOT_PAIRED = -32011 // the daemon's error code

suspend fun RpcSocket.banner(): Banner = read(call("initialize")) { answer ->
    val meta = answer.getValue("_meta").jsonObject
    val agent = meta.getValue("agent").jsonObject
    Banner(
        serverId = meta.string("serverId"),
        serverName = meta.string("serverName"),
        version = answer.getValue("agentInfo").jsonObject.string("version"),
        agentReady = agent.getValue("ready").jsonPrimitive.boolean,
        agent = agentName(agent),
        agents = meta.list("agents").orEmpty().mapNotNull { Banner.Agent(it.text("id") ?: return@mapNotNull null, it.text("name") ?: return@mapNotNull null) },
    )
}

/** From what the daemon says about its agent. */
internal fun agentName(agent: JsonObject): String? = agent.text("name")?.let { "$it ${agent.text("version").orEmpty()}".trim() }

/** Uses up the link's code. [deviceName] is how the daemon will list this device. */
suspend fun pair(link: PairingLink, deviceName: String): PairedServer {
    val socket = RpcSocket.open(Endpoint.remote(link.host, link.port, link.fingerprint, token = null))
    try {
        val params = buildJsonObject {
            put("code", link.code)
            put("name", deviceName)
        }
        return read(socket.call("_yond/pair", params)) {
            PairedServer(it.string("serverId"), it.string("serverName"), link.host, link.port, link.fingerprint, it.string("token"))
        }
    } finally {
        socket.close()
    }
}

private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

private fun <T> read(answer: JsonObject, parse: (JsonObject) -> T): T = try {
    parse(answer)
} catch (e: IllegalArgumentException) {
    throw ConnectionException(Reason.PROTOCOL, "unexpected answer", e)
} catch (e: NoSuchElementException) {
    throw ConnectionException(Reason.PROTOCOL, "unexpected answer", e)
}

package app.yond.cli

import app.yond.core.Banner
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.ConnectionException.Reason
import app.yond.core.Endpoint
import app.yond.core.NOT_PAIRED
import app.yond.core.PairedServer
import app.yond.core.PairingLink
import app.yond.core.RpcException
import app.yond.core.RpcSocket
import app.yond.core.Session
import app.yond.core.banner
import app.yond.core.connectUnix
import app.yond.core.pair
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val USAGE = """Usage:
  yond [new [FOLDER]]     start a conversation, in this folder unless you say otherwise
  yond --agent NAME ...   the same with another agent, such as claude; `yond status` lists them
  yond open ID            go on with one; the first characters of its id are enough
  yond rename ID TITLE    give a conversation a title of your own
  yond -c                 go on with the latest one in this folder
  yond list [--all]       show conversations, the latest first
  yond status             show what the daemon says about itself
  yond pair LINK          pair with a daemon on another computer; `yondd pair` there shows the link

With --remote, yond uses the paired daemon even if one runs on this computer. FOLDER is then one over there.
On the computer where the daemon runs, no pairing is needed."""

class Problem(message: String) : Exception(message)

private val home = environment("HOME") ?: "."
private val localSocket = (environment("YOND_HOME") ?: "$home/.local/share/yond") + "/yondd.sock"
private val serverFile = (environment("XDG_CONFIG_HOME") ?: "$home/.config") + "/yond/server.json"

fun main(args: Array<String>) {
    val problem = try {
        runBlocking { run(args.filter { it != "--remote" }, remote = "--remote" in args) }
        return
    } catch (e: Problem) {
        e.message
    } catch (e: FileException) {
        e.message
    } catch (_: TimeoutCancellationException) {
        "The daemon does not answer."
    } catch (e: ConnectionException) {
        when (e.reason) {
            Reason.UNREACHABLE -> "Could not reach the daemon. Is `yondd run` running?"
            Reason.WRONG_CERTIFICATE -> "Another daemon, or something posing as it, answers at that address. If you set it up anew, pair again."
            Reason.NOT_PAIRED -> "The daemon no longer knows this computer. Pair again."
            Reason.PROTOCOL -> "Something other than yondd answered."
        }
    } catch (e: RpcException) {
        if (e.code == NOT_PAIRED) e.message else "The daemon reported an error: ${e.message}"
    }
    printError(problem.orEmpty())
    exitProcess(1)
}

private suspend fun run(given: List<String>, remote: Boolean) {
    val option = given.indexOf("--agent")
    val agent = if (option >= 0) given.getOrNull(option + 1) ?: throw Problem(USAGE) else null
    val args = if (option >= 0) given.take(option) + given.drop(option + 2) else given
    val daemon = { if (!remote && exists(localSocket)) local() else remote() }
    val command = args.firstOrNull()
    when {
        args.isEmpty() || (command == "new" && args.size <= 2) -> chat(daemon(), folder = args.getOrNull(1), agent = agent)
        agent != null -> throw Problem(USAGE)
        command == "open" && args.size == 2 -> chat(daemon()) { find(it, args[1]) }
        command == "rename" && args.size >= 3 -> connected(daemon()) { client ->
            val session = find(client.latest(), args[1])
            client.rename(session.id, args.drop(2).joinToString(" "))
        }
        args == listOf("-c") -> chat(daemon()) { sessions ->
            sessions.firstOrNull { it.cwd == currentFolder() } ?: throw Problem("There is no conversation in this folder yet.")
        }
        command == "list" && (args.size == 1 || args == listOf("list", "--all")) -> connected(daemon()) { client ->
            print(listing(client.latest(), all = args.size == 2, home, Clock.System.now()))
        }
        args == listOf("status") -> show(daemon())
        command == "pair" && args.size == 2 -> pairWith(args[1])
        args == listOf("--help") || args == listOf("-h") -> println(USAGE)
        else -> throw Problem(USAGE)
    }
}

private suspend fun chat(endpoint: Endpoint, folder: String? = null, agent: String? = null, choose: ((List<Session>) -> Session)? = null) {
    if (!Terminal.isPresent()) throw Problem("yond needs a terminal for this.")
    val cwd = folder?.let { if (it.startsWith("/")) it else fullPath(it) } ?: currentFolder()
    val id = connected(endpoint) { client ->
        val known = (client.state.first() as? Client.State.Connected)?.banner?.agents.orEmpty()
        if (agent != null && known.none { it.id == agent }) throw Problem("There is no such agent. There is: ${known.joinToString { it.id }}")
        val session = choose?.invoke(client.latest())
        Chat(client, session?.id, session?.cwd ?: cwd, Terminal(), agent).run()
    }
    if (id != null) println("To go on: yond open ${id.take(ID_LENGTH)}")
}

private suspend fun Client.latest() = withTimeout(30_000) { sessions() }.sortedByDescending { it.updatedAt }

private suspend fun <T> connected(endpoint: Endpoint, block: suspend (Client) -> T): T = coroutineScope {
    val client = Client(endpoint, this)
    try {
        val state = client.state.first { it != Client.State.Connecting }
        if (state is Client.State.Offline) throw ConnectionException(state.reason)
        block(client)
    } finally {
        client.close()
    }
}

private fun local() = Endpoint("localhost", token = null) { connectUnix(localSocket) }

private fun remote(): Endpoint {
    val saved = readFile(serverFile) ?: throw Problem("No daemon runs on this computer, and it is not paired with another. See `yond --help`.")
    return PairedServer.fromJson(saved)?.endpoint() ?: throw Problem("$serverFile is damaged. Pair again.")
}

private suspend fun pairWith(text: String) {
    val link = PairingLink.parse(text) ?: throw Problem("That is not a pairing link. It starts with yond:// and needs quotes in the shell.")
    val server = withTimeout(30_000) { pair(link, "yond on ${hostName()}") }
    writePrivateFile(serverFile, server.toJson())
    println("Paired with ${server.name}.")
    show(server.endpoint())
}

private suspend fun show(endpoint: Endpoint) = withTimeout(30_000) {
    val socket = RpcSocket.open(endpoint)
    try {
        println(describe(socket.banner()))
    } finally {
        socket.close()
    }
}

private fun describe(banner: Banner) = """
    yondd ${banner.version} on ${banner.serverName}
    agent: ${banner.agent ?: "none yet"}, ${if (banner.agentReady) "ready" else "not running"}
""".trimIndent() + if (banner.agents.size > 1) "\nconversations with: " + banner.agents.joinToString { it.id } else ""

package app.yond.core

import app.yond.core.ConnectionException.Reason
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/** What Android will use to connect, against the real daemon. The native side is tested in cli/tests. */
class DaemonTest {
    @Test fun pairsAndConnects() {
        val yondd = File(System.getProperty("backend"), ".venv/bin/yondd")
        assumeTrue("run `uv sync` in backend/ first", yondd.exists())
        val home = Files.createTempDirectory("yondd").toFile()
        fun run(vararg args: String) = ProcessBuilder(yondd.path, *args)
            .redirectError(File(home, "log")).apply { environment()["YOND_HOME"] = home.path }.start()

        val daemon = run("run", "--host", "127.0.0.1", "--port", "0", "--no-sandbox", "--agent", "false")
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while ("listening" !in File(home, "log").readText()) {
                check(System.nanoTime() < deadline && daemon.isAlive) { File(home, "log").readText() }
                Thread.sleep(20)
            }
            val link = PairingLink.parse(run("pair", "--address", "127.0.0.1").inputStream.bufferedReader().readLines().first { it.startsWith("yond://") })!!
            runBlocking {
                suspend fun reason(block: suspend () -> Unit) = assertFailsWith<ConnectionException> { block() }.reason
                assertEquals(Reason.WRONG_CERTIFICATE, reason { pair(link.copy(fingerprint = "00".repeat(32)), "x") })
                val server = pair(link, "jvm") // so the failure above did not give the code away
                assertEquals(NOT_PAIRED, assertFailsWith<RpcException> { pair(link, "again") }.code)

                val socket = RpcSocket.open(server.endpoint())
                assertEquals(server.id, socket.banner().serverId)
                socket.close()
                assertEquals(Reason.NOT_PAIRED, reason { RpcSocket.open(server.copy(token = "wrong").endpoint()) })
                assertEquals(Reason.UNREACHABLE, reason { RpcSocket.open(server.copy(port = 1).endpoint()) })
            }
        } finally {
            daemon.destroy()
            daemon.waitFor(5, TimeUnit.SECONDS)
            home.deleteRecursively()
        }
    }
}

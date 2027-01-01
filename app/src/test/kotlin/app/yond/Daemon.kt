package app.yond

import app.yond.core.PairedServer
import app.yond.core.PairingLink
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue

/** The real daemon, with the fake agent from backend/tests. */
class Daemon : AutoCloseable {
    val home: File = Files.createTempDirectory("yond-app-test").toFile()
    val project = File(home, "project").apply { mkdir() }
    private val backend = File(System.getProperty("backend")!!)
    private var port = 0
    private var process: Process? = null

    private fun run(vararg args: String): Process = ProcessBuilder(File(backend, ".venv/bin/yondd").path, *args)
        .redirectError(File(home, "log")).apply {
            environment()["YOND_HOME"] = File(home, "data").path
            environment()["FAKE_AGENT_STATE"] = File(home, "agent.json").path
        }.start()

    fun start() {
        assumeTrue("run `uv sync` in backend/ first", File(backend, ".venv/bin/yondd").exists())
        val agent = "$backend/.venv/bin/python $backend/tests/fake_agent.py"
        val started = run("run", "--host", "127.0.0.1", "--port", "$port", "--no-sandbox", "--agent", agent)
        process = started
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val listening = Regex("listening on [^ ]*:(\\d+)")
        while (true) {
            val log = File(home, "log").readText()
            port = listening.find(log)?.groupValues?.get(1)?.toInt() ?: 0
            if (port != 0) break
            check(System.nanoTime() < deadline && started.isAlive) { log }
            Thread.sleep(20)
        }
    }

    fun stop() {
        process?.destroyForcibly()?.waitFor(5, TimeUnit.SECONDS)
        process = null
    }

    fun link() = PairingLink.parse(run("pair", "--address", "127.0.0.1").inputStream.bufferedReader().readLines().first { it.startsWith("yond://") })!!

    override fun close() {
        stop()
        home.deleteRecursively()
    }
}

class MemoryStore(var server: PairedServer? = null) : ServerStore {
    override fun load() = server
    override fun save(server: PairedServer?) { this.server = server }
}

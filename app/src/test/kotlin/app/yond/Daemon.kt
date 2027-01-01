package app.yond

import app.yond.core.PairedServer
import app.yond.core.PairingLink
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue

/** The real daemon, with the fake agent from backend/tests. */
class Daemon(private val sandbox: Boolean = false) : AutoCloseable {
    val home: File = Files.createTempDirectory("yond-app-test").toFile()
    val project = File(home, "prj/project").apply { mkdirs() }
    private val backend = File(System.getProperty("backend")!!)
    private val state = File(home, "prj/agent.json")
    private var port = 0
    private var process: Process? = null

    private fun run(vararg args: String): Process = ProcessBuilder(File(backend, ".venv/bin/yondd").path, *args)
        .redirectError(File(home, "log")).apply {
            environment()["HOME"] = home.path
            environment()["XDG_CONFIG_HOME"] = File(home, "config").path
            environment()["YOND_HOME"] = File(home, "data").path
            environment()["FAKE_AGENT_STATE"] = state.path
        }.start()

    /** With [held], the first agent does not get ready until [release]. */
    fun start(held: Boolean = false) {
        assumeTrue("run `uv sync` in backend/ first", File(backend, ".venv/bin/yondd").exists())
        if (held) program("prj/held", "while [ ! -e $home/prj/go ]; do sleep 0.05; done; exec \"\$@\"")
        val agent = (if (held) "$home/prj/held " else "") + "env FAKE_AGENT_STATE=$state /usr/bin/python3 $backend/tests/fake_agent.py"
        File(home, "config/yondd").mkdirs()
        File(home, "config/yondd/config.toml").writeText("root = \"$home/prj\"\nread_only = [\"$backend\"]\nclaude = \"$home/claude\"\n")
        program("claude/node_modules/.bin/claude-agent-acp", "exec env FAKE_AGENT_STATE=$state /usr/bin/python3 $backend/tests/fake_agent.py claude")
        program(".local/bin/claude", "exit 1")
        val how = if (sandbox) emptyArray() else arrayOf("--no-sandbox")
        val started = run("run", "--host", "127.0.0.1", "--port", "$port", *how, "--agent", agent)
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

    fun release() = File(home, "prj/go").writeText("")

    private fun program(name: String, script: String) = File(home, name).run {
        parentFile!!.mkdirs()
        writeText("#!/bin/sh\n$script\n")
        setExecutable(true)
    }

    fun stop() {
        process?.destroyForcibly()?.waitFor(5, TimeUnit.SECONDS)
        process = null
    }

    /** Something that holds the lock by which agy in a terminal shows that it has the conversation open. */
    fun terminal(id: String): Process {
        val lock = File(home, ".gemini/antigravity-cli/presence/$id.lock").apply { parentFile!!.mkdirs() }
        return ProcessBuilder("flock", lock.path, "cat").start()
    }

    /** Somebody says something to the agent in that terminal. */
    fun sayInTerminal(id: String, text: String) {
        val script = """
            import json, os, sqlite3, sys
            state, folder, id, text = sys.argv[1:]
            found = json.load(open(state))
            found["sessions"][id]["history"] += [["user_message_chunk", text], ["agent_message_chunk", "answer to " + text]]
            json.dump(found, open(state, "w"))
            os.makedirs(folder, exist_ok=True)
            db = sqlite3.connect(folder + "/" + id + ".db")
            db.execute("CREATE TABLE IF NOT EXISTS steps (idx integer primary key, step_type integer, metadata blob)")
            db.execute("INSERT INTO steps (step_type, metadata) VALUES (14, ?)", (text,))
            db.commit()
        """.trimIndent()
        val done = ProcessBuilder("/usr/bin/python3", "-c", script, state.path, File(home, ".gemini/antigravity-cli/conversations").path, id, text).inheritIO().start()
        check(done.waitFor() == 0)
    }

    /** Puts a long history in place of a conversation's: [turns] times a question, two commands and an answer. */
    fun fill(id: String, turns: Int) {
        val script = """
            import sys
            from yondd.store import Store
            path, id, turns = sys.argv[1:]
            def turn(i):
                yield {"sessionUpdate": "user_message_chunk", "messageId": f"u{i}", "content": {"type": "text", "text": f"question {i}"}}
                for call in (f"a{i}", f"b{i}"):
                    yield {"sessionUpdate": "tool_call", "toolCallId": call, "title": f"run {call}", "kind": "execute", "status": "pending"}
                    yield {"sessionUpdate": "tool_call_update", "toolCallId": call, "status": "completed", "content": [{"type": "content", "content": {"type": "text", "text": f"output of {call}\n" + "x" * 2000}}]}
                yield {"sessionUpdate": "agent_message_chunk", "messageId": f"m{i}", "content": {"type": "text", "text": f"answer {i}"}}
            Store(path).replace_events(id, [update for i in range(int(turns)) for update in turn(i)])
        """.trimIndent()
        val done = ProcessBuilder(File(backend, ".venv/bin/python").path, "-c", script, File(home, "data/yondd.db").path, id, "$turns").inheritIO().start()
        check(done.waitFor() == 0)
    }

    fun link() = PairingLink.parse(run("pair", "--address", "127.0.0.1").inputStream.bufferedReader().readLines().first { it.startsWith("yond://") })!!

    override fun close() {
        stop()
        home.deleteRecursively()
    }
}

class MemoryStore(var server: PairedServer? = null, override var showThoughts: Boolean = false) : ServerStore {
    override fun load() = server
    override fun save(server: PairedServer?) { this.server = server }
}

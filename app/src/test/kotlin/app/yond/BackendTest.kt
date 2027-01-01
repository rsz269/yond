package app.yond

import app.yond.core.Block
import app.yond.core.Client
import app.yond.core.ConnectionException
import app.yond.core.RpcException
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackendTest {
    @get:Rule val temporary = TemporaryFolder()
    private val daemon = Daemon()
    private val store = MemoryStore()

    @After fun stop() = daemon.close()

    private suspend fun until(what: String, condition: () -> Boolean) {
        withTimeoutOrNull(10_000) { while (!condition()) delay(5) } ?: throw AssertionError("not in time: $what")
    }

    /** Runs the app, as it were. Ends like a killed process. */
    private fun app(pair: Boolean = false, block: suspend CoroutineScope.(Backend) -> Unit) = runBlocking {
        val job = Job()
        val backend = Backend(store, temporary.root, CoroutineScope(coroutineContext + job), lingerMs = 50)
        try {
            if (pair) backend.pair(daemon.link(), "test")
            block(backend)
        } finally {
            backend.setWanted(false)
            delay(100)
            job.cancelAndJoin()
        }
    }

    private fun Chat.texts() = rows.map {
        when (it) {
            is Row.User -> "> ${it.text}" + if (it.sending) " …" else ""
            is Row.Said -> (it.block as Block.Paragraph).text.text
            is Row.Call -> "* ${it.title} ${it.result}".trimEnd()
            is Row.Note -> "- ${it.text}"
        }
    }
    private val path get() = daemon.project.path

    @Test fun aConversationAndItsCache() {
        daemon.start()
        var id = ""
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            assertFalse(chat.loading)
            chat.send("hello")
            assertEquals(listOf("> hello …"), chat.texts())
            until("the answer") { chat.texts() == listOf("> hello", "you said hello") && !chat.running }
            until("the list") { backend.sessions.value?.any { it.id == chat.id && it.title == "A title" } == true }
            id = chat.id!!
            assertTrue(chat === backend.chat(id, path))
        }
        daemon.stop()
        app { backend -> // offline
            backend.setWanted(true)
            until("the stored list") { backend.sessions.value?.any { it.id == id } == true }
            val chat = backend.chat(id, path)
            until("the stored conversation") { chat.texts() == listOf("> hello", "you said hello") }
            until("offline") { (backend.state.value as? Client.State.Offline)?.final == false }
            chat.stop()
            until("an error") { chat.error == "Not connected." }
            chat.send("again")
            assertEquals("> again …", chat.texts().last())
            chat.release() // it is still sent
            daemon.start()
            until("its arrival") { "> again" in chat.texts() }
        }
        app { backend -> // only what is new is asked for, and nothing is there twice
            backend.setWanted(true)
            val chat = backend.chat(id, path)
            until("everything") { chat.texts() == listOf("> hello", "you said hello", "> again", "you said again") }
        }
    }

    @Test fun questions() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("work")
            until("a question") { chat.question != null }
            val question = chat.question!!
            assertEquals("cat a.txt", chat.describe(question).title)
            assertEquals("Look", chat.plan.first().title)
            chat.answer(question, question.options[0])
            assertNull(chat.question)
            until("the end") { !chat.running && chat.texts().last() == "All done." }
            assertEquals(listOf("> work", "Hmm.", "* cat a.txt", "- Allow: cat a.txt", "* Edit /p/a.txt +1 -1", "All done."), chat.texts())
            chat.send("wait")
            until("work") { chat.running }
            chat.stop()
            until("the stop") { chat.texts().last() == "- Stopped." }
        }
    }

    @Test fun deleting() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, path)
            chat.send("hello")
            until("the answer") { chat.texts().size == 2 && !chat.running }
            val id = chat.id!!
            fun files() = temporary.root.walk().filter { it.name == "$id.jsonl" }.count()
            until("the list") { backend.sessions.value?.any { it.id == id } == true }
            assertEquals(1, files())
            backend.delete(id)
            until("its end") { chat.isDeleted && backend.sessions.value!!.none { it.id == id } && files() == 0 }
        }
    }

    @Test fun whatCannotBeSentComesBack() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            val chat = backend.chat(null, "/no/such/folder")
            chat.send("hello")
            until("the error") { chat.error != null }
            assertTrue(chat.error!!, "Not a folder" in chat.error!!)
            assertEquals("hello", chat.takeReturned())
            assertEquals(emptyList<Row>(), chat.rows)
        }
    }

    @Test fun refreshing() {
        daemon.start()
        app(pair = true) { backend ->
            backend.setWanted(true)
            until("the list") { backend.sessions.value != null }
            backend.refresh()
            daemon.stop()
            until("offline") { backend.state.value is Client.State.Offline }
            delay(2_000) // the waits between tries get longer
            assertTrue(runCatching { backend.refresh() }.exceptionOrNull() is ConnectionException)
            daemon.start()
            backend.refresh()
            until("the connection") { backend.state.value is Client.State.Connected }
        }
    }

    @Test fun pairing() {
        daemon.start()
        app(pair = true) { backend ->
            assertNull(backend.client.value)
            backend.setWanted(true)
            until("the connection") { backend.state.value is Client.State.Connected }
            backend.setWanted(false)
            backend.setWanted(true)
            delay(100)
            assertTrue(backend.state.value is Client.State.Connected) // a short absence does no harm
            backend.setWanted(false)
            until("the end of it") { backend.client.value == null && backend.state.value == null }
            backend.setWanted(true)
            until("the list") { backend.sessions.value != null }
            val link = daemon.link()
            backend.pair(link, "again")
            assertTrue(runCatching { backend.pair(link, "used") }.exceptionOrNull() is RpcException)
            until("the list again") { backend.sessions.value != null }
            backend.unpair()
            assertNull(store.server)
            assertNull(backend.sessions.value)
            until("nothing left") { temporary.root.list()!!.isEmpty() }
        }
    }
}

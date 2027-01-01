package app.yond

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.yond.ui.ConversationActivity
import app.yond.ui.PairActivity
import app.yond.ui.SessionsActivity
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The screens, as Android itself lays them out and draws them, with the real daemon behind. Pictures go to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w400dp-h800dp-xhdpi")
class ScreensTest {
    private val daemon = Daemon(sandbox = true)
    private val open = ArrayList<ActivityController<out Activity>>()

    @After fun stop() {
        for (each in open.reversed()) each.pause().stop().destroy()
        daemon.close()
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.nanoTime() > deadline) throw AssertionError("not in time: $what\n" + open.joinToString("\n---\n") { texts(it.get()) })
            Thread.sleep(5)
        }
    }

    private fun <A : Activity> start(type: Class<A>, intent: Intent? = null): A {
        open.lastOrNull()?.pause()
        val started = Robolectric.buildActivity(type, intent).also { open += it }.setup()
        open.getOrNull(open.size - 2)?.stop()
        return started.get()
    }

    private fun views(view: View): List<View> =
        if (view.visibility != View.VISIBLE) emptyList() else listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
    private fun texts(activity: Activity) = views(activity.window.decorView).filterIsInstance<TextView>().joinToString("\n") { it.text }
    private fun shows(activity: Activity, text: String) = until(text) { text in texts(activity) }
    private fun tap(activity: Activity, text: String) =
        assertTrue(views(activity.window.decorView).filterIsInstance<TextView>().last { text in it.text }.let { view -> generateSequence<View>(view) { it.parent as? View }.first { it.hasOnClickListeners() }.performClick() })
    private fun type(activity: Activity, text: String) {
        activity.findViewById<EditText>(R.id.input).setText(text)
        activity.findViewById<View>(R.id.send).performClick()
    }

    private fun picture(activity: Activity, name: String) {
        shadowOf(Looper.getMainLooper()).idle()
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    private fun pairByLink(): SessionsActivity {
        val link = daemon.link()
        val uri = "yond://pair?host=${link.host}:${link.port}&code=${link.code}&fp=${link.fingerprint}"
        val pairing = start(PairActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        shows(pairing, "This link is for 127.0.0.1")
        picture(pairing, "pair")
        pairing.findViewById<View>(R.id.pair).performClick()
        until("pairing") { pairing.isFinishing }
        return start(SessionsActivity::class.java)
    }

    private fun follow(activity: Activity): Intent = shadowOf(activity).nextStartedActivity

    @Test fun fromPairingToAnAnswer() {
        val first = start(SessionsActivity::class.java)
        shows(first, "Talk to the coding agent")
        picture(first, "unpaired")
        daemon.start()
        val sessions = pairByLink()
        shows(sessions, "No conversations yet")

        // With nothing to choose from, a folder has to be typed.
        shadowOf(sessions).clickMenuItem(1)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        views(dialog.window!!.decorView).filterIsInstance<EditText>().single().setText("project")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val conversation = start(ConversationActivity::class.java, follow(sessions))
        shows(conversation, "What should the agent do?")

        type(conversation, "work")
        shows(conversation, "Step 1 of 2: Look")
        shows(conversation, "Deny")
        picture(conversation, "question")
        tap(conversation, "Allow")
        shows(conversation, "All done.")
        until("the end") { conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        for (text in listOf("work", "Hmm.", "▸ cat a.txt", "Allow: cat a.txt", "▸ Edit /p/a.txt", "+1 -1", "Gemini Neon · High", "Context 8%")) assertTrue(text, text in texts(conversation))
        assertTrue("one\ntwo" !in texts(conversation) && "2 + 2" !in texts(conversation))
        shows(conversation, "Session 5%")
        shows(conversation, "Week 90%")
        picture(conversation, "work")
        conversation.findViewById<View>(R.id.usage).performClick()
        val usage = views((ShadowDialog.getLatestDialog() as AlertDialog).window!!.decorView).filterIsInstance<TextView>().joinToString("\n") { it.text }
        for (text in listOf("79,041 of 1,048,576 tokens", "Weekly limit: 90% used\nResets ")) assertTrue(usage, text in usage)
        ShadowDialog.getLatestDialog().dismiss()
        tap(conversation, "▸ cat a.txt")
        shows(conversation, "▾ cat a.txt")
        shows(conversation, "one\ntwo")
        tap(conversation, "▸ Edit")
        shows(conversation, "2 + 2")
        picture(conversation, "work-open")
        tap(conversation, "▾ cat a.txt")
        until("it to close") { "one\ntwo" !in texts(conversation) }
        assertEquals("", conversation.findViewById<EditText>(R.id.input).text.toString())

        // Turning the phone keeps it all.
        open.last().recreate()
        val turned = open.last().get()
        shows(turned, "All done.")

        open.last().pause().stop().destroy()
        open.removeAt(open.lastIndex)
        open.last().restart().start().resume()
        shows(sessions, "A title")
        until("the folder") { "project" in texts(sessions).lines() }
        assertTrue(daemon.home.path !in texts(sessions))
        picture(sessions, "sessions")
        assertTrue("●" !in texts(sessions))
        tap(sessions, "A title")
        val opening = follow(sessions)
        val terminal = daemon.terminal(opening.getStringExtra("id")!!)
        shows(sessions, "● Open in a terminal")
        picture(sessions, "sessions")
        terminal.outputStream.close()
        until("the terminal to close") { "●" !in texts(sessions) }
        daemon.stop()
        val again = start(ConversationActivity::class.java, opening)
        shows(again, "All done.")
        until("offline") { "Cannot reach" in again.actionBar!!.subtitle }
    }

    @Test fun scanningWithoutGooglePlay() {
        val pairing = start(PairActivity::class.java)
        repeat(2) {
            pairing.findViewById<TextView>(R.id.status).text = ""
            pairing.findViewById<View>(R.id.scan).performClick()
            shows(pairing, "You can paste the link instead.")
        }
        picture(pairing, "scan")
    }

    @Test fun linksThatAreNotWhole() {
        val pairing = start(PairActivity::class.java)
        for ((text, answer) in listOf("yond://pair?host=192.168.1.18:7458" to "Part of the link is missing", "https://example.com" to "not a pairing link")) {
            pairing.findViewById<EditText>(R.id.link).setText(text)
            pairing.findViewById<View>(R.id.pair).performClick()
            shows(pairing, answer)
        }
    }

    @Test fun longTitles() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(conversation, "long")
        shows(conversation, "All done.")
        shows(conversation, "Week 90%")
        picture(conversation, "long")
        val titles = views(conversation.window.decorView).filterIsInstance<TextView>().filter { it.text.startsWith("▸") }
        assertEquals(2, titles.size)
        for (title in titles) assertTrue(title.text.toString(), title.lineCount == 1 && title.layout.getEllipsisCount(0) > 0)
        for (result in listOf("exit code 1", "+1 -1")) assertTrue(result in texts(conversation))
        tap(conversation, "▸ cd some")
        shows(conversation, "--continue --quiet")
    }

    @Test fun olderConversations() {
        val sessions = listOf("first", "second").joinToString { """"$it": {"cwd": "${daemon.project}", "title": "The $it", "history": []}""" }
        File(daemon.home, "prj/agent.json").writeText("""{"starts": 0, "sessions": {$sessions}}""")
        daemon.start()
        val list = pairByLink()
        shows(list, "▸ 2 older conversations")
        assertTrue("The first" !in texts(list) && "No conversations" !in texts(list))
        tap(list, "2 older")
        shows(list, "The first")
        shows(list, "▾ 2 older conversations")
        picture(list, "older")
        open.last().recreate() // turning the phone keeps it open
        val turned = open.last().get()
        shows(turned, "The second")
        tap(turned, "2 older")
        until("them to hide") { "The second" !in texts(turned) }
        val terminal = daemon.terminal("first") // no longer inactive
        shows(turned, "▸ 1 older conversation")
        shows(turned, "● Open in a terminal")
        terminal.outputStream.close()
    }

    @Test fun besideATerminal() {
        daemon.start()
        pairByLink()
        val conversation = start(ConversationActivity::class.java, ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path))
        type(conversation, "hello")
        shows(conversation, "you said hello")
        val terminal = daemon.terminal("s1")
        shows(conversation, "Read-only: a terminal")
        for (id in listOf(R.id.input, R.id.send)) assertEquals(View.GONE, conversation.findViewById<View>(id).visibility)
        daemon.sayInTerminal("s1", "one")
        tap(conversation, "Refresh")
        shows(conversation, "answer to one")
        assertEquals(1, texts(conversation).split("you said hello").size - 1)
        picture(conversation, "terminal")
        daemon.sayInTerminal("s1", "two")
        terminal.outputStream.close()
        shows(conversation, "answer to two")
        until("the input") { conversation.findViewById<View>(R.id.input).visibility == View.VISIBLE }
        assertTrue("Read-only" !in texts(conversation))
        type(conversation, "three")
        shows(conversation, "you said three")

        // The same from the cache.
        open.last().pause().stop().destroy()
        open.removeAt(open.lastIndex)
        daemon.stop()
        val again = start(ConversationActivity::class.java, conversation.intent.putExtra("id", "s1"))
        shows(again, "you said three")
        for (text in listOf("you said hello", "answer to one", "answer to two")) assertEquals(text, 2, texts(again).split(text).size)
    }

    @Test fun icon() {
        val icon = RuntimeEnvironment.getApplication().getDrawable(R.mipmap.ic_launcher)!!
        val bitmap = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, 432, 432)
        icon.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("icon.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
        assertEquals(0xFFDAFA00.toInt(), bitmap.getPixel(216, 216))
    }

    @Test fun markdown() = showMarkdown("markdown")

    @Test @Config(qualifiers = "+night") fun markdownAtNight() = showMarkdown("markdown-night")

    private fun showMarkdown(name: String) {
        daemon.start()
        pairByLink()
        val intent = ConversationActivity.intent(RuntimeEnvironment.getApplication(), daemon.project.path)
        val conversation = start(ConversationActivity::class.java, intent)
        type(conversation, MARKDOWN)
        shows(conversation, "────") // the table, in the answer
        until("the end") { conversation.findViewById<View>(R.id.stop).visibility == View.GONE }
        val list = conversation.findViewById<RecyclerView>(R.id.list)
        until("the end in view") { !list.canScrollVertically(1) }
        picture(conversation, name)
        type(conversation, "wait")
        until("an answer to scroll to") { "waiting" in texts(conversation) && !list.canScrollVertically(1) }
        conversation.findViewById<View>(R.id.stop).performClick()
        shows(conversation, "Stopped.")
    }

    private companion object {
        val MARKDOWN = """


## What I changed

The **retry loop** in `client.kt` gave up *too early*. See [the docs](https://kotlinlang.org/docs/flow.html).
Nothing is lost: `agy` keeps its history, and `a/long/path/that/does/not/fit/on/one/line/Client.kt` is **`bold`**.

1. Wait before each try:
   - first 1 s, which is enough when the phone only switches networks
   - then twice as long
2. Stop after ~~5~~ **8** tries

```kotlin
val wait = minOf(30, 1 shl tries)
delay(wait.seconds) // a long line that does not fit on the screen of a phone
```

| Case | Before | After |
|---|--:|--:|
| Wi-Fi lost | 5 s | 30 s |
| `offline` | 1 s | 2 s |

> Not tested on a phone yet.""".trimEnd()
    }
}

package app.yond

import app.yond.core.Session
import app.yond.core.Update
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * What we know of one daemon's conversations, in [folder]: the list of them, and every event of those that have been
 * opened. A conversation stays until it is deleted. Functions block; those that write fail with an [IOException].
 */
class Cache(private val folder: File) {
    private val list = File(folder, "sessions.json")

    fun sessions(): List<Session> = try {
        (Json.parseToJsonElement(list.readText()) as JsonArray).mapNotNull { Session.fromJson(it as? JsonObject) }
    } catch (_: IOException) {
        emptyList()
    } catch (_: RuntimeException) { // not what we wrote
        emptyList()
    }

    fun saveSessions(sessions: List<Session>) {
        folder.mkdirs()
        val new = File(folder, "sessions.new")
        new.writeText(JsonArray(sessions.map { it.toJson() }).toString())
        if (!new.renameTo(list)) throw IOException("cannot replace $list")
    }

    fun history(id: String) = History(file(id))

    /** What [savePicture] has kept of a conversation's pictures. */
    fun picture(id: String, name: String): ByteArray? = try {
        File(pictures(id), name).readBytes()
    } catch (_: IOException) {
        null
    }

    fun savePicture(id: String, name: String, data: ByteArray) {
        val file = File(pictures(id).apply { mkdirs() }, name)
        val new = File(file.path + ".new")
        new.writeBytes(data)
        if (!new.renameTo(file)) throw IOException("cannot replace $file")
    }

    fun delete(id: String) {
        file(id).delete()
        pictures(id).deleteRecursively()
    }

    fun deleteAll() { folder.deleteRecursively() }

    private fun pictures(id: String) = File(file(id).path.removeSuffix(".jsonl") + ".pictures")

    /** Ids come from elsewhere, and must not lead to other folders. */
    private fun file(id: String): File {
        val name = if (SAFE.matches(id)) id else "+" + MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).toHexString()
        return File(folder, "$name.jsonl")
    }

    private companion object {
        val SAFE = Regex("[A-Za-z0-9_-]{1,100}")
    }
}

/** The events of one conversation, a line for each. Read it before you add to it. */
class History(private val file: File) {
    private var output: FileOutputStream? = null

    /** Gives all there is to [each], in order. */
    fun read(each: (Update.Event) -> Unit) { readEnd(Long.MAX_VALUE).events.forEach(each) }

    /**
     * About the last [size] bytes, or more, so that they begin with a message or a tool call. Going through all of a
     * long conversation would take seconds.
     */
    fun readEnd(size: Long): End {
        if (!file.exists()) return End(emptyList(), emptyList(), isAll = true)
        RandomAccessFile(file, "rw").use { input ->
            val start = if (size >= input.length()) 0 else input.length() - size
            val bytes = ByteArray((input.length() - start).toInt())
            input.seek(start)
            input.readFully(bytes)
            val events = ArrayList<Update.Event>()
            val places = ArrayList<Int>() // where they begin
            var good = if (start == 0L) 0 else lineEnd(bytes, 0) + 1
            while (true) {
                val end = lineEnd(bytes, good)
                if (end >= bytes.size) break // a line without an end was cut off while we wrote it
                events += parse(String(bytes, good, end - good, Charsets.UTF_8))?.takeIf { it.seq > (events.lastOrNull()?.seq ?: 0) } ?: break
                places += good
                good = end + 1
            }
            val first = if (start == 0L) 0 else events.indices.firstOrNull { it > 0 && begins(events[it], events[it - 1]) } ?: -1
            // Something is wrong, or it is one long answer.
            if (start > 0 && (first < 0 || lineEnd(bytes, good) < bytes.size)) return readEnd(if (size > Long.MAX_VALUE / 4) size else size * 4)
            // Whatever comes after is asked for again.
            if (good < bytes.size) input.setLength(start + good)
            return End(if (start == 0L) emptyList() else earlier(input, start + places[first]), events.subList(first, events.size), isAll = start == 0L)
        }
    }

    /** [events], and of those [before] them the last ones that tell how things are. Unless it [isAll], there is more. */
    class End(val before: List<Update.Event>, val events: List<Update.Event>, val isAll: Boolean)

    private fun begins(event: Update.Event, previous: Update.Event): Boolean {
        fun kind(of: Update.Event) = (of.data["sessionUpdate"] as? JsonPrimitive)?.content
        return kind(event) == "tool_call" || (kind(event) == "user_message_chunk" && kind(previous) != "user_message_chunk")
    }

    /** The last of each of [STATES] in the last few megabytes before [end], where a line begins. */
    private fun earlier(input: RandomAccessFile, end: Long): List<Update.Event> {
        val bytes = ByteArray(minOf(end, EARLIER).toInt())
        input.seek(end - bytes.size)
        input.readFully(bytes)
        val text = String(bytes, Charsets.ISO_8859_1) // of which only whole lines are used, as bytes
        return STATES.mapNotNull { state ->
            val at = text.lastIndexOf(state).takeIf { it >= 0 } ?: return@mapNotNull null
            val from = text.lastIndexOf('\n', at) + 1
            val to = text.indexOf('\n', at)
            if (from == 0 && end > bytes.size) null else parse(String(bytes, from, to - from, Charsets.UTF_8))
        }.sortedBy { it.seq }
    }

    private fun lineEnd(bytes: ByteArray, from: Int): Int {
        var end = from
        while (end < bytes.size && bytes[end] != NEW_LINE) end++
        return end
    }

    fun add(events: List<Update.Event>) {
        if (events.isEmpty()) return
        val lines = events.joinToString("") { event ->
            buildJsonObject {
                put("seq", event.seq)
                put("data", event.data)
            }.toString() + "\n"
        }
        val output = output ?: run {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).also { output = it }
        }
        output.write(lines.toByteArray())
    }

    fun clear() {
        close()
        if (file.exists() && !file.delete()) throw IOException("cannot delete $file")
    }

    fun close() {
        output?.close()
        output = null
    }

    private fun parse(line: String): Update.Event? = try {
        val fields = Json.parseToJsonElement(line).jsonObject
        Update.Event(fields.getValue("seq").jsonPrimitive.long, fields.getValue("data").jsonObject)
    } catch (_: RuntimeException) {
        null
    }

    private companion object {
        const val NEW_LINE = '\n'.code.toByte()
        const val EARLIER = 4_000_000L
        /** In text within JSON, the quotes would be escaped. */
        val STATES = listOf("\"sessionUpdate\":\"usage_update\"", "\"sessionUpdate\":\"plan\"")
    }
}

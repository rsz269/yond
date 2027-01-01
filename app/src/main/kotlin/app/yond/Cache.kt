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
    fun read(each: (Update.Event) -> Unit) {
        if (!file.exists()) return
        var good = 0 // bytes
        var last = 0L
        val bytes = file.readBytes()
        while (true) {
            var end = good
            while (end < bytes.size && bytes[end] != NEW_LINE) end++
            if (end == bytes.size) break // a line without an end was cut off while we wrote it
            val event = parse(String(bytes, good, end - good, Charsets.UTF_8))?.takeIf { it.seq > last } ?: break
            each(event)
            last = event.seq
            good = end + 1
        }
        // Whatever comes after is asked for again.
        if (good < bytes.size) RandomAccessFile(file, "rw").use { it.setLength(good.toLong()) }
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
    }
}

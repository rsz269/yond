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

    fun delete(id: String) { file(id).delete() }

    fun deleteAll() { folder.deleteRecursively() }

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
        var good = 0L // bytes
        var last = 0L
        file.inputStream().buffered(1 shl 16).use { input ->
            val line = java.io.ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) break // a line without an end was cut off while we wrote it
                if (byte != '\n'.code) {
                    line.write(byte)
                    continue
                }
                val event = parse(line.toString("UTF-8"))?.takeIf { it.seq > last } ?: break
                each(event)
                last = event.seq
                good += line.size() + 1
                line.reset()
            }
        }
        // Whatever comes after is asked for again.
        if (good < file.length()) RandomAccessFile(file, "rw").use { it.setLength(good) }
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
}

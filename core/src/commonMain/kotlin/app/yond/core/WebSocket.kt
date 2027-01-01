package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlin.io.encoding.Base64
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The client side of a WebSocket (RFC 6455), for text messages, without extensions.
 * Functions block, so call them on [blocking]. One coroutine receives; any number may send.
 */
@OptIn(ExperimentalUuidApi::class)
internal class WebSocket(private val stream: ByteStream) {
    private val buffer = ByteArray(64 * 1024)
    private var position = 0
    private var limit = 0
    private val sending = Mutex()
    private var closed = false // guarded by `sending`

    fun handshake(host: String, token: String?) {
        val key = Base64.encode(randomBytes())
        val request = buildString {
            append("GET / HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n")
            if (token != null) append("Authorization: Bearer $token\r\n")
            append("\r\n")
        }
        stream.write(request.encodeToByteArray())

        val status = readLine().split(" ").getOrNull(1)
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine().ifEmpty { break }
            headers[line.substringBefore(":").trim().lowercase()] = line.substringAfter(":").trim()
            if (headers.size > 100) throw ConnectionException(Reason.PROTOCOL, "too many headers")
        }
        if (status == "401") throw ConnectionException(Reason.NOT_PAIRED)
        val accept = Base64.encode(sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()))
        if (status != "101" || headers["sec-websocket-accept"] != accept) {
            throw ConnectionException(Reason.PROTOCOL, "not a WebSocket (status $status)")
        }
    }

    suspend fun send(text: String) = sendFrame(TEXT, text.encodeToByteArray())

    /** Waits for the next message. Fails when the connection ends, for whatever reason. */
    suspend fun receive(): String {
        var message: ByteArray? = null // the parts so far, if it comes in parts
        while (true) {
            val first = readByte()
            val opcode = first and 0x0f
            if (first and 0x70 != 0) throw ConnectionException(Reason.PROTOCOL, "unknown extension")
            val last = first and 0x80 != 0
            val second = readByte()
            if (second and 0x80 != 0) throw ConnectionException(Reason.PROTOCOL, "masked frame")
            val length = when (second) {
                126 -> readNumber(2)
                127 -> readNumber(8)
                else -> second.toLong()
            }
            if (length < 0 || length + (message?.size ?: 0) > MAX_MESSAGE) throw ConnectionException(Reason.PROTOCOL, "message too big")
            val data = readBytes(length.toInt())
            when (opcode) {
                TEXT, CONTINUATION -> {
                    if ((opcode == TEXT) != (message == null)) throw ConnectionException(Reason.PROTOCOL, "parts out of order")
                    message = if (message == null) data else message + data
                    if (last) return message.decodeToString()
                }
                PING -> sendFrame(PONG, data)
                PONG -> Unit
                CLOSE -> {
                    val code = if (data.size >= 2) (data[0].toInt() and 0xff shl 8) or (data[1].toInt() and 0xff) else 0
                    try {
                        sendFrame(CLOSE, data.copyOf(minOf(data.size, 2)))
                    } catch (_: ConnectionException) {
                    }
                    throw ConnectionException(if (code == CODE_NOT_PAIRED) Reason.NOT_PAIRED else Reason.UNREACHABLE, "closed with code $code")
                }
                else -> throw ConnectionException(Reason.PROTOCOL, "unknown frame")
            }
        }
    }

    /** Says goodbye and makes [receive] fail. */
    suspend fun close() {
        try {
            sendFrame(CLOSE, byteArrayOf(0x03, 0xe8.toByte())) // 1000, normal
        } catch (_: ConnectionException) {
        }
        sending.withLock { if (!closed) stream.abort() }
    }

    /** Frees the connection, once nobody receives any more. */
    suspend fun release() = sending.withLock {
        closed = true
        stream.close()
    }

    private suspend fun sendFrame(opcode: Int, data: ByteArray) {
        val extended = when {
            data.size < 126 -> 0
            data.size < 65536 -> 2
            else -> 8
        }
        val frame = ByteArray(2 + extended + 4 + data.size)
        frame[0] = (0x80 or opcode).toByte()
        frame[1] = (0x80 or when (extended) { 0 -> data.size; 2 -> 126; else -> 127 }).toByte()
        for (i in 0 until extended) frame[2 + i] = (data.size.toLong() shr 8 * (extended - 1 - i)).toByte()
        val mask = randomBytes()
        val start = 2 + extended + 4
        mask.copyInto(frame, start - 4, 0, 4)
        for (i in data.indices) frame[start + i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        sending.withLock {
            if (closed) throw ConnectionException(Reason.UNREACHABLE, "closed")
            stream.write(frame)
        }
    }

    private fun readByte(): Int {
        if (position == limit) fill()
        return buffer[position++].toInt() and 0xff
    }

    private fun readNumber(bytes: Int): Long = (1..bytes).fold(0L) { number, _ -> (number shl 8) or readByte().toLong() }

    private fun readBytes(count: Int): ByteArray {
        val bytes = ByteArray(count)
        var done = 0
        while (done < count) {
            if (position == limit) {
                if (count - done >= buffer.size) { // big: straight to where it goes
                    val read = stream.read(bytes, done, count - done)
                    if (read < 0) throw ConnectionException(Reason.UNREACHABLE, "the connection ended")
                    done += read
                    continue
                }
                fill()
            }
            val part = minOf(count - done, limit - position)
            buffer.copyInto(bytes, done, position, position + part)
            position += part
            done += part
        }
        return bytes
    }

    private fun readLine(): String {
        val line = StringBuilder()
        while (true) {
            when (val byte = readByte()) {
                '\n'.code -> return line.removeSuffix("\r").toString()
                else -> line.append(byte.toChar())
            }
            if (line.length > 8192) throw ConnectionException(Reason.PROTOCOL, "header too long")
        }
    }

    private fun fill() {
        val read = stream.read(buffer, 0, buffer.size)
        if (read < 0) throw ConnectionException(Reason.UNREACHABLE, "the connection ended")
        position = 0
        limit = read
    }

    private companion object {
        const val CONTINUATION = 0
        const val TEXT = 1
        const val CLOSE = 8
        const val PING = 9
        const val PONG = 10
        const val CODE_NOT_PAIRED = 4401
        const val MAX_MESSAGE = 256L * 1024 * 1024

        /** 16 bytes; UUIDs are the standard library's one source of secure randomness. The first 6 are fully random. */
        fun randomBytes() = Uuid.random().toByteArray()
    }
}

package app.yond.core

import app.yond.core.ConnectionException.Reason
import kotlin.io.encoding.Base64
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** The far end of a [ByteStream]: does a WebSocket handshake, then hands each frame to [onFrame]. */
class FakeServer(
    private val response: ((accept: String) -> String)? = null,
    private val onFrame: FakeServer.(opcode: Int, data: ByteArray) -> Unit = { _, _ -> },
) : ByteStream {
    override var readTimeoutMs = 0
    var request = ""
    var closed = false
    private val toClient = Channel<ByteArray>(Channel.UNLIMITED)
    private var rest = ByteArray(0)

    fun sendRaw(bytes: ByteArray) { toClient.trySend(bytes) }
    fun send(text: String) = sendRaw(frame(1, text.encodeToByteArray()))
    fun hangUp() { toClient.close() }

    fun frame(opcode: Int, data: ByteArray, last: Boolean = true): ByteArray {
        val length = when {
            data.size < 126 -> byteArrayOf(data.size.toByte())
            data.size < 65536 -> byteArrayOf(126, (data.size shr 8).toByte(), data.size.toByte())
            else -> byteArrayOf(127, 0, 0, 0, 0, (data.size shr 24).toByte(), (data.size shr 16).toByte(), (data.size shr 8).toByte(), data.size.toByte())
        }
        return byteArrayOf(((if (last) 0x80 else 0) or opcode).toByte()) + length + data
    }

    override fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (rest.isEmpty()) {
            rest = runBlocking { withTimeoutOrNull(5_000) { toClient.receiveCatching() } }?.getOrNull() ?: return -1
        }
        val count = minOf(length, rest.size)
        rest.copyInto(into, offset, 0, count)
        rest = rest.copyOfRange(count, rest.size)
        return count
    }

    override fun write(bytes: ByteArray) {
        if (closed) throw ConnectionException(Reason.UNREACHABLE)
        if (request.isEmpty()) {
            request = bytes.decodeToString()
            val key = request.lines().first { it.startsWith("Sec-WebSocket-Key: ") }.substringAfter(": ")
            val accept = Base64.encode(sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray()))
            sendRaw((response?.invoke(accept) ?: accepted(accept)).encodeToByteArray())
            return
        }
        // Our client writes one whole frame at a time.
        check(bytes[1].toInt() and 0x80 != 0) { "clients must mask" }
        val start = when (bytes[1].toInt() and 0x7f) { 126 -> 4; 127 -> 10; else -> 2 }
        val data = ByteArray(bytes.size - start - 4) { (bytes[start + 4 + it].toInt() xor bytes[start + it % 4].toInt()).toByte() }
        onFrame(bytes[0].toInt() and 0x0f, data)
    }

    override fun abort() = hangUp()
    override fun close() { closed = true }

    companion object {
        fun accepted(accept: String) = "HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nSEC-WebSocket-Accept:$accept\r\n\r\n"
    }
}

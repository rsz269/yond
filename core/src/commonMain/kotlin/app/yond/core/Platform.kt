package app.yond.core

import kotlinx.coroutines.CoroutineDispatcher

/**
 * A connection, as each platform provides it. Functions block, and fail with a [ConnectionException].
 * One thread may read while another writes.
 */
interface ByteStream {
    /** How long [read] waits for data before it fails. */
    var readTimeoutMs: Int

    /** Returns how many bytes it read, at least one, or -1 at the end. */
    fun read(into: ByteArray, offset: Int, length: Int): Int
    fun write(bytes: ByteArray)

    /** Makes a blocked [read] and all later calls fail. May be called from any thread, any number of times. */
    fun abort()

    /** Frees the connection. Nothing may use it any more. */
    fun close()
}

/** Connects with TLS, accepting only the certificate whose SHA-256 is [fingerprint], in lower case hex. */
internal expect fun connectTls(host: String, port: Int, fingerprint: String, timeoutMs: Int): ByteStream

internal expect fun sha1(bytes: ByteArray): ByteArray

/** Threads that may block. */
internal expect val blocking: CoroutineDispatcher

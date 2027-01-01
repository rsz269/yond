@file:OptIn(ExperimentalForeignApi::class)

package app.yond.core

import app.yond.core.ConnectionException.Reason
import app.yond.openssl.ERR_clear_error
import app.yond.openssl.EVP_sha256
import app.yond.openssl.SHA1
import app.yond.openssl.SSL
import app.yond.openssl.SSL_CTX_ctrl
import app.yond.openssl.SSL_CTX_free
import app.yond.openssl.SSL_CTX_new
import app.yond.openssl.SSL_connect
import app.yond.openssl.SSL_free
import app.yond.openssl.SSL_get1_peer_certificate
import app.yond.openssl.SSL_get_error
import app.yond.openssl.SSL_new
import app.yond.openssl.SSL_read
import app.yond.openssl.SSL_set_fd
import app.yond.openssl.SSL_write
import app.yond.openssl.TLS_client_method
import app.yond.openssl.X509_digest
import app.yond.openssl.X509_free
import kotlin.concurrent.Volatile
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.linux.sockaddr_un
import platform.posix.*

internal actual val blocking: CoroutineDispatcher = Dispatchers.IO

internal actual fun sha1(bytes: ByteArray): ByteArray {
    val digest = UByteArray(20)
    bytes.asUByteArray().usePinned { from -> digest.usePinned { SHA1(from.addressOf(0), bytes.size.convert(), it.addressOf(0)) } }
    return digest.asByteArray()
}

private fun unreachable(detail: String) = ConnectionException(Reason.UNREACHABLE, detail)
private fun systemError(what: String) = unreachable("$what: ${strerror(errno)?.toKString()}")

/** Connects to a UNIX socket on this computer. */
fun connectUnix(path: String): ByteStream = memScoped {
    val address = alloc<sockaddr_un>()
    val bytes = path.encodeToByteArray()
    if (bytes.size >= sizeOf<sockaddr_un>() - 2) throw unreachable("the socket's path is too long")
    memset(address.ptr, 0, sizeOf<sockaddr_un>().convert())
    address.sun_family = AF_UNIX.convert()
    bytes.forEachIndexed { i, byte -> address.sun_path[i] = byte }
    val fd = socket(AF_UNIX, SOCK_STREAM, 0)
    if (fd < 0) throw systemError("socket")
    if (connect(fd, address.ptr.reinterpret(), sizeOf<sockaddr_un>().convert()) != 0) {
        throw systemError("connect").also { close(fd) }
    }
    PlainStream(fd)
}

internal actual fun connectTls(host: String, port: Int, fingerprint: String, timeoutMs: Int): ByteStream {
    signal(SIGPIPE, SIG_IGN) // OpenSSL has no other way to keep a write to a closed connection from ending the program
    val stream = TlsStream(connectTcp(host, port, timeoutMs))
    try {
        stream.readTimeoutMs = timeoutMs
        stream.handshake()
        if (stream.fingerprint() != fingerprint) throw ConnectionException(Reason.WRONG_CERTIFICATE)
        return stream
    } catch (e: ConnectionException) {
        stream.close()
        throw e
    }
}

private fun connectTcp(host: String, port: Int, timeoutMs: Int): Int = memScoped {
    val hints = alloc<addrinfo>()
    memset(hints.ptr, 0, sizeOf<addrinfo>().convert())
    hints.ai_socktype = SOCK_STREAM
    val found = allocPointerTo<addrinfo>()
    if (getaddrinfo(host, port.toString(), hints.ptr, found.ptr) != 0) throw unreachable("unknown host $host")
    try {
        var failure = unreachable("no address")
        var next = found.value
        while (next != null) {
            val candidate = next.pointed
            next = candidate.ai_next
            val fd = socket(candidate.ai_family, SOCK_STREAM, 0)
            if (fd < 0) continue
            setNonBlocking(fd)
            if (connect(fd, candidate.ai_addr, candidate.ai_addrlen) == 0 || (errno == EINPROGRESS && connected(fd, timeoutMs))) {
                val yes = alloc<IntVar> { value = 1 }
                setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, yes.ptr, sizeOf<IntVar>().convert())
                return fd
            }
            failure = systemError("connect")
            close(fd)
        }
        throw failure
    } finally {
        freeaddrinfo(found.value)
    }
}

private fun MemScope.connected(fd: Int, timeoutMs: Int): Boolean {
    if (!awaitReady(fd, POLLOUT, timeoutMs)) {
        set_posix_errno(ETIMEDOUT)
        return false
    }
    val error = alloc<IntVar>()
    val size = alloc<socklen_tVar> { value = sizeOf<IntVar>().convert() }
    getsockopt(fd, SOL_SOCKET, SO_ERROR, error.ptr, size.ptr)
    set_posix_errno(error.value)
    return error.value == 0
}

private fun setNonBlocking(fd: Int) { fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) or O_NONBLOCK) }

/** False if nothing happened in time. An error counts as ready: the next call on the socket reports it. */
private fun awaitReady(fd: Int, events: Int, timeoutMs: Int): Boolean = memScoped {
    val waiting = alloc<pollfd> {
        this.fd = fd
        this.events = events.convert()
    }
    while (true) {
        val ready = poll(waiting.ptr, 1u, timeoutMs)
        if (ready >= 0) return ready > 0
        if (errno != EINTR) throw systemError("poll")
    }
    @Suppress("UNREACHABLE_CODE") false
}

/** Sockets do not block; waiting is done in poll, which [abort] ends by shutting the socket down. */
private abstract class SocketStream(protected val fd: Int) : ByteStream {
    @Volatile override var readTimeoutMs = 0
    @Volatile private var aborted = false

    init {
        setNonBlocking(fd)
    }

    override fun abort() {
        aborted = true
        shutdown(fd, SHUT_RDWR)
    }

    override fun close() { close(fd) }

    protected fun await(events: Int) {
        if (aborted) throw unreachable("closed")
        if (!awaitReady(fd, events, readTimeoutMs)) throw unreachable("no answer in time")
    }
}

private class PlainStream(fd: Int) : SocketStream(fd) {
    override fun read(into: ByteArray, offset: Int, length: Int): Int = into.usePinned {
        while (true) {
            val count = recv(fd, it.addressOf(offset), length.convert(), 0)
            if (count >= 0) return if (count == 0L) -1 else count.toInt()
            when (errno) {
                EAGAIN -> await(POLLIN)
                EINTR -> Unit
                else -> throw systemError("read")
            }
        }
        @Suppress("UNREACHABLE_CODE") 0
    }

    override fun write(bytes: ByteArray) = bytes.usePinned {
        var done = 0
        while (done < bytes.size) {
            val count = send(fd, it.addressOf(done), (bytes.size - done).convert(), MSG_NOSIGNAL)
            if (count >= 0) done += count.toInt() else when (errno) {
                EAGAIN -> await(POLLOUT)
                EINTR -> Unit
                else -> throw systemError("write")
            }
        }
    }
}

/** OpenSSL's objects take one call at a time, so calls hold [lock], but waiting for the network happens outside it. */
private class TlsStream(fd: Int) : SocketStream(fd) {
    private val lock = nativeHeap.alloc<pthread_mutex_t>().also { pthread_mutex_init(it.ptr, null) }
    private val ssl: CPointer<SSL>

    init {
        val context = SSL_CTX_new(TLS_client_method()) ?: error("OpenSSL failed")
        SSL_CTX_ctrl(context, SSL_CTRL_SET_MIN_PROTO_VERSION, TLS1_2_VERSION, null)
        ssl = SSL_new(context) ?: error("OpenSSL failed")
        SSL_CTX_free(context) // `ssl` keeps it
        SSL_set_fd(ssl, fd)
    }

    fun handshake() { attempt { SSL_connect(ssl) } }

    /** Of the server's certificate. That the server also has its key is part of the handshake. */
    fun fingerprint(): String {
        val certificate = SSL_get1_peer_certificate(ssl) ?: return ""
        val digest = UByteArray(32)
        digest.usePinned { X509_digest(certificate, EVP_sha256(), it.addressOf(0), null) }
        X509_free(certificate)
        return digest.toHexString()
    }

    override fun read(into: ByteArray, offset: Int, length: Int): Int = into.usePinned { attempt { SSL_read(ssl, it.addressOf(offset), length) } }

    override fun write(bytes: ByteArray) = bytes.usePinned {
        var done = 0
        while (done < bytes.size) {
            // Repeating an unfinished write with the same arguments is what OpenSSL asks for.
            val count = attempt { SSL_write(ssl, it.addressOf(done), bytes.size - done) }
            if (count < 0) throw unreachable("the connection ended")
            done += count
        }
    }

    override fun close() {
        SSL_free(ssl)
        super.close()
        pthread_mutex_destroy(lock.ptr)
        nativeHeap.free(lock)
    }

    /** Repeats [call] until it succeeds, and returns its result, or -1 at the end of the stream. */
    private inline fun attempt(call: () -> Int): Int {
        while (true) {
            pthread_mutex_lock(lock.ptr)
            ERR_clear_error()
            val result = call()
            val error = if (result > 0) 0 else SSL_get_error(ssl, result)
            pthread_mutex_unlock(lock.ptr)
            when {
                result > 0 -> return result
                error == SSL_ERROR_WANT_READ -> await(POLLIN)
                error == SSL_ERROR_WANT_WRITE -> await(POLLOUT)
                error == SSL_ERROR_ZERO_RETURN -> return -1
                else -> throw unreachable("TLS error $error")
            }
        }
    }

    // OpenSSL defines these as macros.
    private companion object {
        const val SSL_CTRL_SET_MIN_PROTO_VERSION = 123
        const val TLS1_2_VERSION = 0x0303L
        const val SSL_ERROR_WANT_READ = 2
        const val SSL_ERROR_WANT_WRITE = 3
        const val SSL_ERROR_ZERO_RETURN = 6
    }
}

package app.yond.core

import app.yond.core.ConnectionException.Reason
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val blocking: CoroutineDispatcher = Dispatchers.IO

internal actual fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)

internal actual fun connectTls(host: String, port: Int, fingerprint: String, timeoutMs: Int): ByteStream {
    val plain = Socket()
    try {
        plain.connect(InetSocketAddress(host, port), timeoutMs)
        plain.tcpNoDelay = true
        plain.soTimeout = timeoutMs
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinnedCertificate(fingerprint)), null) }
        val socket = tls.socketFactory.createSocket(plain, host, port, true) as javax.net.ssl.SSLSocket
        socket.startHandshake() // checks the certificate, before we send anything
        return SocketStream(socket)
    } catch (e: IOException) {
        plain.close()
        val wrong = generateSequence<Throwable>(e) { it.cause }.any { it is WrongCertificateException }
        throw ConnectionException(if (wrong) Reason.WRONG_CERTIFICATE else Reason.UNREACHABLE, e.message, e)
    }
}

private class SocketStream(private val socket: Socket) : ByteStream {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    override var readTimeoutMs: Int by socket::soTimeout

    override fun read(into: ByteArray, offset: Int, length: Int): Int = attempt { input.read(into, offset, length) }
    override fun write(bytes: ByteArray) = attempt {
        output.write(bytes)
        output.flush()
    }

    override fun abort() = close()

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private inline fun <T> attempt(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw ConnectionException(Reason.UNREACHABLE, e.message, e)
    }
}

private class WrongCertificateException : CertificateException("not the certificate from the pairing link")

private class PinnedCertificate(private val fingerprint: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val actual = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded)
        if (actual.toHexString() != fingerprint) throw WrongCertificateException()
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
}

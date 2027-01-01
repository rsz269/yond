package app.yond.net

import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

sealed interface ConnectionState {
    /** Not known yet: the app is starting. */
    data object Starting : ConnectionState
    data object Unpaired : ConnectionState
    data class Connecting(val label: String) : ConnectionState
    data class Connected(val label: String) : ConnectionState
    data class Offline(val label: String, val failure: Failure) : ConnectionState
}

/**
 * Keeps the app connected to the paired server while it is on screen: renews the token when needed, opens the
 * socket, and retries when it drops. Public functions are for the main thread; the work happens on one worker thread.
 */
class Connection(
    private val store: ServerStore,
    private val key: ProofKey,
    deviceName: String,
    private val main: Executor,
    private val lingerMs: Long = 15_000,
    private val firstRetryMs: Long = 1_000,
) {
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "connection") }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS) // notices a dead network; only runs while connected
        .build()
    private val auth = ServerAuth(http, key, deviceName)

    // Main thread only.
    var state: ConnectionState = ConnectionState.Starting
        private set
    var onStateChanged: ((ConnectionState) -> Unit)? = null

    // Worker thread only.
    private var wanted = false
    private var server: Server? = null
    private var socket: RpcSocket? = null
    private var retry: ScheduledFuture<*>? = null
    private var linger: ScheduledFuture<*>? = null
    private var failures = 0

    init {
        worker.execute { server = store.load() }
    }

    /** Whether the app is on screen. The socket outlives a short absence, such as switching apps. */
    fun setWanted(value: Boolean) = worker.execute {
        linger?.cancel(false)
        linger = null
        if (value) {
            wanted = true
            failures = 0
            if (socket == null) connect()
        } else {
            linger = worker.schedule({
                wanted = false
                disconnect()
            }, lingerMs, TimeUnit.MILLISECONDS)
        }
    }

    /** Pairs and connects, replacing any earlier pairing. [onDone] gets null on success. */
    fun pair(link: PairingLink, onDone: (Failure?) -> Unit) = worker.execute {
        val failure = try {
            val paired = auth.pair(link)
            store.save(paired)
            server = paired
            null
        } catch (e: ServerException) {
            e.failure
        }
        if (failure == null) {
            disconnect()
            failures = 0
            if (wanted) connect()
        }
        main.execute { onDone(failure) }
    }

    fun unpair() = worker.execute {
        disconnect()
        server = null
        store.clear()
        key.delete()
        publish(ConnectionState.Unpaired)
    }

    private fun connect() {
        retry?.cancel(false)
        retry = null
        var target = server ?: return publish(ConnectionState.Unpaired)
        publish(ConnectionState.Connecting(target.label))
        if (target.tokenExpiresAt - System.currentTimeMillis() < RENEW_BEFORE_MS) {
            target = try {
                auth.renew(target)
            } catch (e: ServerException) {
                return failed(e.failure)
            }
            server = target
            store.save(target)
        }
        lateinit var opened: RpcSocket
        opened = RpcSocket(
            http, target, key, worker,
            // The handshake is complete once the server answers a call.
            onOpen = {
                opened.call("server.probe") { result ->
                    if (result != null) {
                        failures = 0
                        publish(ConnectionState.Connected(target.label))
                    } else {
                        opened.fail(Failure.SERVER)
                    }
                }
            },
            onClosed = ::failed,
        )
        socket = opened
    }

    private fun disconnect() {
        retry?.cancel(false)
        retry = null
        socket?.close()
        socket = null
    }

    private fun failed(failure: Failure) {
        socket = null
        val label = server?.label ?: return
        publish(ConnectionState.Offline(label, failure))
        // These do not get better by themselves.
        if (failure == Failure.PAIRING_LOST || failure == Failure.INCOMPATIBLE) return
        if (wanted) {
            val delay = minOf(firstRetryMs shl minOf(failures++, 5), MAX_RETRY_MS)
            retry = worker.schedule(::connect, delay, TimeUnit.MILLISECONDS)
        }
    }

    private fun publish(next: ConnectionState) {
        main.execute {
            if (state != next) {
                state = next
                onStateChanged?.invoke(next)
            }
        }
    }

    private companion object {
        const val MAX_RETRY_MS = 30_000L
        const val RENEW_BEFORE_MS = 5 * 60_000L
    }
}

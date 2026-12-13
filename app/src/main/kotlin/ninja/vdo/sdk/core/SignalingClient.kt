/* Copyright (c) 2025-2026 Steve Seguin. SPDX-License-Identifier: MPL-2.0 */
package ninja.vdo.sdk.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Signaling WebSocket (OkHttp) with reconnect and exponential backoff.
 *
 * The engine owns the protocol; this class moves JSON objects and reports
 * connection state. Callbacks run on OkHttp's reader thread or the scheduler.
 * `onOpen(reconnect)` fires after every successful connection so the engine
 * can restore its intent (room, seed, plays).
 */
class SignalingClient(
    val url: String,
    private val maxReconnectAttempts: Int = 5,
    private val reconnectDelayMs: Long = 1000,
    private val clientId: String? = null,
    private val log: ((String) -> Unit)? = null,
    private val http: OkHttpClient = OkHttpClient.Builder().dns(com.byd.extend.Apn3Network.DNS).pingInterval(25, TimeUnit.SECONDS).build(),
    val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vdoninja-timer").apply { isDaemon = true }
    },
) {
    var onOpen: ((reconnect: Boolean) -> Unit)? = null
    var onClose: ((intentional: Boolean) -> Unit)? = null
    var onReconnecting: ((attempt: Int) -> Unit)? = null
    var onReconnectFailed: ((Throwable?) -> Unit)? = null
    var onMessage: ((JSONObject) -> Unit)? = null

    private val lock = Any()
    private var socket: WebSocket? = null
    private var pendingOpen: CountDownLatch? = null
    @Volatile var connected: Boolean = false
        private set
    @Volatile private var intentional = false
    private var everConnected = false
    private var attempts = 0
    @Volatile private var reconnectFailure: Throwable? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private val generation = AtomicInteger()

    /** Opens the socket; blocks until open or [timeoutMs] elapsed. Rejects an overlapping handshake. */
    @Throws(java.io.IOException::class)
    fun connect(timeoutMs: Long = 15_000) {
        intentional = false
        if (connected) return
        synchronized(lock) { reconnectTask?.cancel(false); reconnectTask = null }
        val err = open(timeoutMs, reconnect = false)
        if (err != null) throw err
    }

    /** Returns null on success, otherwise preserves the original failure. */
    private fun open(timeoutMs: Long, reconnect: Boolean, expectedGeneration: Int? = null): Throwable? {
        val latch = CountDownLatch(1)
        val gen = synchronized(lock) {
            if (intentional || (expectedGeneration != null && expectedGeneration != generation.get()))
                return java.io.IOException("connection cancelled")
            if (pendingOpen != null) return java.io.IOException("connection already in progress")
            pendingOpen = latch
            generation.incrementAndGet()
        }
        var error: Throwable? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (gen != generation.get()) { webSocket.cancel(); return }
                    socket = webSocket
                    connected = true
                    everConnected = true
                    attempts = 0
                    reconnectFailure = null
                }
                latch.countDown()
                log?.invoke("signaling connected")
                onOpen?.invoke(reconnect)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation.get()) return
                log?.invoke("signaling message received (payload omitted)")
                val obj = try { JSONObject(text) } catch (_: Exception) { return }
                onMessage?.invoke(obj)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                com.byd.extend.remote.CameraViewingDiagnostics.failure(
                    "signaling_websocket_http_${response?.code ?: 0}", "vdo", t)
                error = t
                log?.invoke("signaling error; see redacted diagnostic")
                handleClosed(gen)
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleClosed(gen)
                latch.countDown()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
        val openingSocket = synchronized(lock) {
            if (intentional || gen != generation.get()) {
                if (pendingOpen === latch) pendingOpen = null
                return java.io.IOException("connection cancelled before socket creation")
            }
            try {
                val client = if (http.dns === com.byd.extend.Apn3Network.DNS) {
                    http.newBuilder().dns(object : okhttp3.Dns {
                        override fun lookup(hostname: String) =
                            com.byd.extend.Apn3Network.resolve(hostname) { gen == generation.get() && !intentional }
                    }).build()
                } else http
                client.newWebSocket(Request.Builder().url(url).build(), listener).also { socket = it }
            } catch (error: Exception) {
                if (pendingOpen === latch) pendingOpen = null
                return error
            }
        }
        fun cancelOpening() {
            synchronized(lock) {
                val current = generation.compareAndSet(gen, gen + 1)
                openingSocket.cancel()
                if (current) {
                    socket = null
                    connected = false
                }
            }
        }
        val opened = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            cancelOpening()
            synchronized(lock) { if (pendingOpen === latch) pendingOpen = null }
            Thread.currentThread().interrupt()
            throw e
        }
        if (!opened) {
            cancelOpening()
            com.byd.extend.remote.CameraViewingDiagnostics.detail(
                "signaling_timeout", "vdo", "attempt=$gen budget_ms=$timeoutMs reconnect=$reconnect " +
                    "apn3=${com.byd.extend.Apn3Network.usingApn3()}"
            )
        }
        // Hand off retry ownership atomically with checking the connection result.
        return synchronized(lock) {
            if (pendingOpen === latch) pendingOpen = null
            if (!opened) java.net.SocketTimeoutException("signaling connect timeout")
            else if (gen == generation.get() && connected) null
            else error ?: java.io.IOException("connection failed")
        }
    }

    private fun handleClosed(gen: Int) {
        val wasConnected: Boolean
        val opening: Boolean
        synchronized(lock) {
            if (gen != generation.get()) return
            wasConnected = connected
            opening = pendingOpen != null
            connected = false
            socket = null
        }
        if (wasConnected) onClose?.invoke(intentional)
        // The blocking open() caller owns retries while a handshake is pending.
        if (!wasConnected || opening || intentional || !everConnected) return
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        val attempt: Int
        val delay: Long
        val gen: Int
        synchronized(lock) {
            if (intentional || connected) return
            gen = generation.get()
            if (attempts >= maxReconnectAttempts) {
                onReconnectFailed?.invoke(reconnectFailure)
                return
            }
            delay = minOf(reconnectDelayMs shl attempts, 30_000L)
            attempts++
            attempt = attempts
            reconnectTask = scheduler.schedule({
                if (intentional || gen != generation.get()) return@schedule
                // open() blocks on the handshake (up to 15 s); the scheduler is also the SDK's
                // timer thread (ICE bundles, pings, connection timeouts), so run it elsewhere.
                Thread({
                    onReconnecting?.invoke(attempt)
                    val err = open(15_000, reconnect = true, expectedGeneration = gen)
                    if (err != null) {
                        reconnectFailure = err
                        log?.invoke("reconnect attempt $attempt failed; see redacted diagnostic")
                        scheduleReconnect()
                    }
                }, "vdoninja-reconnect").apply { isDaemon = true }.start()
            }, delay, TimeUnit.MILLISECONDS)
        }
    }

    /** Sends a JSON object. Returns false when the socket is not open. */
    fun send(message: JSONObject): Boolean {
        val ws = socket ?: return false
        if (!connected) return false
        if (clientId != null && !message.has("from")) message.put("from", clientId)
        val text = message.toString()
        log?.invoke("signaling message sent (payload omitted)")
        return ws.send(text)
    }

    /** Closes the socket without reconnecting. */
    fun close() {
        intentional = true
        val wasConnected: Boolean
        val opening: CountDownLatch?
        synchronized(lock) {
            reconnectTask?.cancel(false)
            reconnectTask = null
            generation.incrementAndGet()
            wasConnected = connected
            opening = pendingOpen
            try {
                if (wasConnected && !com.byd.extend.Apn3Network.closingTransport()) socket?.close(1000, "bye")
                else socket?.cancel()
                socket = null
                connected = false
                pendingOpen = null
            } finally { opening?.countDown() }
        }
        if (wasConnected) onClose?.invoke(true)
    }

    /** Stops the timer thread. Call when the SDK is disposed. */
    fun shutdown() {
        close()
        scheduler.shutdownNow()
    }
}

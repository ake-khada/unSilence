package com.unsilence.app.data.relay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException

/** Only a fresh, selected relay with a verified alias races upgrades. Before OPEN neither
 * candidate receives application frames. The first open socket owns the whole outbound queue. */
internal class SelectedRelayDial(
    private val url: String,
    private val alias: String,
    private val sockets: WebSocket.Factory,
    private val scope: CoroutineScope,
    private val allowed: () -> Boolean,
    private val onionFailed: (definitive: Boolean) -> Unit,
    private val headStartMs: Long = 1_500L,
) : WebSocket.Factory, WebSocket {
    private val onion = Attempt(alias)
    private val public = Attempt(url)
    private var winner: Attempt? = null
    private var closed = false
    private var releasedOnion = false
    private var leftSelection = false
    private var publicReady: (() -> Unit)? = null
    private var timer: Job? = null
    private var listener: WebSocketListener? = null
    private var publicFailure: (() -> Unit)? = null
    private var pending: ArrayDeque<String>? = ArrayDeque()
    private var queuedBytes = 0L

    val endpoint: String @Synchronized get() = winner?.endpoint ?: if (onion.finished) url else alias
    val currentSocket: WebSocket? @Synchronized get() = (winner ?: if (onion.finished) public else onion).socket

    @Synchronized override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        this.listener = listener
        onion.start()
        if (!closed && winner == null && public.socket == null) timer = scope.launch {
            delay(headStartMs)
            synchronized(this@SelectedRelayDial) { if (!closed && winner == null) startPublic() }
        }
        return this
    }

    private fun startPublic() {
        if (!allowed()) { retireBeforeOpen(); return }
        if (public.socket == null && !public.finished) public.start()
    }

    private fun retireBeforeOpen() {
        val sink = listener
        cancel()
        if (sink != null) scope.launch { sink.onClosed(this@SelectedRelayDial, 1000, "Selection ended") }
    }

    /** Once the public socket wins, the live-read proof may claim the original onion attempt.
     * Its lifecycle then belongs to RelayOnionReads, including promotion and cancellation. */
    @Synchronized fun whenPublicOpens(action: () -> Unit) {
        if (closed || winner === onion || leftSelection) return
        if (winner === public) scope.launch { action() } else publicReady = action
    }

    @Synchronized fun mayStartNewProof(address: String) = address != alias || leftSelection || onion.failed

    @Synchronized fun takeOnion(): WebSocket.Factory? {
        val socket = onion.socket ?: return null
        if (closed || winner !== public || onion.finished || releasedOnion || !allowed()) return null
        releasedOnion = true
        timer?.cancel()
        return WebSocket.Factory { _, observer ->
            val notify: (() -> Unit)? = synchronized(this) {
                onion.receiver = observer
                if (onion.finished) {
                    { observer.onFailure(socket, IOException("Onion connection ended"), null) }
                } else onion.opened?.let { response -> { observer.onOpen(socket, response) } }
            }
            notify?.invoke()
            socket
        }
    }

    @Synchronized fun blocked(urls: Set<String>) {
        if (alias in urls) leaveSelection()
    }

    @Synchronized fun leaveSelection() {
        leftSelection = true
        publicReady = null
        if (winner == null && !closed) retireBeforeOpen()
        else if (winner === public && !releasedOnion) onion.discard()
    }

    private inner class Attempt(val endpoint: String) : WebSocketListener() {
        var socket: WebSocket? = null
        var opened: Response? = null
        var receiver: WebSocketListener? = null
        var finished = false
        var failed = false
        fun start() { socket = sockets.newWebSocket(Request.Builder().url(endpoint).build(), this) }
        fun discard() {
            if (finished) return
            finished = true
            socket?.cancel()
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val notify: (() -> Unit)? = synchronized(this@SelectedRelayDial) {
                socket = webSocket
                if (finished || (closed && !(this === onion && releasedOnion))) {
                    webSocket.cancel()
                    return
                }
                opened = response
                if (this === onion && releasedOnion) {
                    receiver?.let { sink -> { sink.onOpen(webSocket, response) } }
                } else {
                    if (winner != null) return
                    if (!allowed()) { retireBeforeOpen(); return }
                    bind(webSocket, response)
                }
            }
            notify?.invoke()
        }

        /** Bind and flush atomically. Deliver the listener notification after releasing the dial lock. */
        private fun bind(webSocket: WebSocket, response: Response): () -> Unit {
            winner = this
            timer?.cancel()
            if (this === onion) public.discard()
            else if (!onion.finished) timer = scope.launch {
                delay(30_000)
                synchronized(this@SelectedRelayDial) { if (!releasedOnion) onion.discard() }
            }
            val owner = requireNotNull(listener)
            receiver = owner
            listener = null
            publicFailure = null
            val frames = pending.orEmpty()
            pending = null
            queuedBytes = 0
            val ready = publicReady
            publicReady = null
            if (frames.any { !webSocket.send(it) }) {
                finished = true
                webSocket.cancel()
                return { owner.onFailure(webSocket, IOException("Unable to flush relay connection"), null) }
            }
            return {
                owner.onOpen(webSocket, response)
                if (this === public && ready != null) scope.launch { ready() }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val sink = synchronized(this@SelectedRelayDial) {
                if (finished) return
                // Only an authenticated application socket may process a challenge. A spare
                // that asks for AUTH before its proof is unusable on the anonymous path.
                if (receiver == null && this === onion && requiresOriginAuth(text)) {
                    if (allowed()) onionFailed(true)
                    discard()
                }
                receiver
            }
            sink?.onMessage(webSocket, text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            ended(webSocket, t, response, null, "")
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
            ended(webSocket, null, null, code, reason)

        private fun ended(socket: WebSocket, error: Throwable?, response: Response?, code: Int?, reason: String) {
            fun notify(sink: WebSocketListener) {
                if (code != null) sink.onClosed(socket, code, reason)
                else sink.onFailure(socket, error ?: IOException("Relay upgrade failed"), response)
            }
            val deliver = synchronized(this@SelectedRelayDial) {
                if (finished) return
                finished = true
                failed = true
                if (this === winner || (this === onion && releasedOnion)) {
                    receiver?.let { sink -> { notify(sink) } }
                } else {
                    if (closed) return
                    if (!allowed()) {
                        if (winner == null) retireBeforeOpen()
                        return
                    }
                    if (this === public) {
                        listener?.let { sink -> publicFailure = { notify(sink) } }
                    } else {
                        onionFailed(refusedOnionUpgrade(response?.code))
                        if (winner == null) startPublic()
                    }
                    if (winner != null || !public.finished || !onion.finished) return
                    val terminal = publicFailure
                    close(1000, null)
                    terminal
                }
            }
            deliver?.invoke()
        }
    }

    @Synchronized override fun send(text: String): Boolean {
        if (closed) return false
        winner?.let { return !it.finished && it.socket?.send(text) == true }
        val frames = pending ?: return false
        // Conservative UTF-8 upper bound, without allocating a second copy of note content.
        val bytes = text.length.toLong() * 3
        if (frames.size >= 256 || queuedBytes + bytes > 16L * 1024 * 1024) return false
        frames.addLast(text)
        queuedBytes += bytes
        return true
    }

    override fun request(): Request = Request.Builder().url(endpoint).build()
    @Synchronized override fun queueSize() = winner?.socket?.queueSize() ?: queuedBytes
    override fun send(bytes: ByteString) = false // Nostr relay frames are text.
    @Synchronized override fun close(code: Int, reason: String?): Boolean {
        if (closed) return false
        closed = true
        publicReady = null
        publicFailure = null
        listener = null
        winner?.receiver = null
        timer?.cancel()
        pending = null
        queuedBytes = 0
        if (!releasedOnion && winner !== onion) onion.discard()
        if (winner !== public) public.discard()
        return winner?.socket?.close(code, reason) ?: true
    }
    @Synchronized override fun cancel() {
        close(1000, null)
        winner?.socket?.cancel()
    }
}

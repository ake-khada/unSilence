package com.unsilence.app.data.network.transport

import com.unsilence.app.data.relay.MAX_RELAY_MESSAGE_CHARS
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.java_websocket.WebSocketImpl
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.enums.Opcode
import org.java_websocket.exceptions.InvalidHandshakeException
import org.java_websocket.exceptions.LimitExceededException
import org.java_websocket.framing.Framedata
import org.java_websocket.handshake.Handshakedata
import org.java_websocket.handshake.ServerHandshake
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/** Only private rooms can supply this factory. The HTTP client and its cleartext policy
 * are untouched. The request seen by RelayConnection contains no private address. */
internal class PrivateRelaySocket(
    private val request: Request,
    private val listener: WebSocketListener,
    address: PrivateRelayAddress,
    private val raw: Socket,
    private val active: () -> Boolean,
    private val finishClose: (Socket) -> Unit,
    connectBound: () -> Unit,
) : WebSocket {
    private val finished = AtomicBoolean()
    private val client = object : WebSocketClient(address.uri, RoomFrames()) {
        init {
            isDaemon = true
            setTcpNoDelay(true)
            setDnsResolver { throw UnknownHostException() }
            setSocketFactory(object : SocketFactory() {
                override fun createSocket(): Socket {
                    if (finished.get() || !active()) throw IOException()
                    connectBound()
                    if (!raw.isConnected || raw.isClosed || !active()) throw IOException()
                    return raw
                }

                override fun createSocket(h: String, p: Int): Socket = throw IOException()
                override fun createSocket(h: InetAddress, p: Int): Socket = throw IOException()
                override fun createSocket(h: String, p: Int, l: InetAddress, i: Int): Socket = throw IOException()
                override fun createSocket(h: InetAddress, p: Int, l: InetAddress, i: Int): Socket = throw IOException()
            })
        }

        override fun onOpen(handshake: ServerHandshake) {
            if (!active() || finished.get()) return finish()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(handshake.httpStatus.toInt()).message("Connected").build()
            listener.onOpen(this@PrivateRelaySocket, response)
        }

        override fun onMessage(text: String) {
            if (active() && !finished.get()) listener.onMessage(this@PrivateRelaySocket, text)
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) = finish()
        override fun onError(error: Exception) = finish()
    }

    init { client.connect() }

    // PrivateRoomSession waits for OPEN before subscribing or allowing a publication.
    override fun request() = request
    override fun queueSize() = 0L
    override fun send(bytes: ByteString) = false
    override fun send(text: String): Boolean {
        if (!active() || finished.get() || !client.isOpen) return false
        return runCatching { client.send(text) }.isSuccess
    }

    override fun close(code: Int, reason: String?): Boolean {
        if (!finished.compareAndSet(false, true)) return false
        if (client.isOpen && runCatching { client.close(code, "") }.isSuccess) {
            finishClose(raw)
        } else {
            runCatching { raw.close() }
        }
        return true
    }

    override fun cancel() {
        finished.set(true)
        runCatching { raw.close() }
    }

    private fun finish() {
        if (!finished.compareAndSet(false, true)) return
        runCatching { raw.close() }
        // Never forward the endpoint, error details or a peer's reason to app logs.
        listener.onFailure(this, IOException("Private relay disconnected"), null)
    }
}

/** 1.6.0 checks intermediate frame lengths individually. Bound cumulative
 * storage before the library appends each part, including empty fragments. */
internal class RoomFrames : Draft_6455(emptyList(), MAX_RELAY_MESSAGE_CHARS) {
    private var bytes = 0
    private var fragments = 0

    override fun copyInstance() = RoomFrames()

    override fun translateHandshake(buffer: ByteBuffer): Handshakedata {
        if (buffer.remaining() > 32 * 1024) throw InvalidHandshakeException()
        return super.translateHandshake(buffer)
    }

    override fun processFrame(socket: WebSocketImpl, frame: Framedata) {
        if (frame.opcode in DATA_OPCODES) {
            bytes += frame.payloadData.remaining()
            if (bytes > MAX_RELAY_MESSAGE_CHARS || ++fragments > 1024) {
                throw LimitExceededException(MAX_RELAY_MESSAGE_CHARS)
            }
            if (frame.isFin) {
                bytes = 0
                fragments = 0
            }
        }
        super.processFrame(socket, frame)
    }

    private companion object {
        val DATA_OPCODES = setOf(Opcode.TEXT, Opcode.BINARY, Opcode.CONTINUOUS)
    }
}

package com.victorpolitakis.pesto.backend

import com.victorpolitakis.pesto.data.DeviceTokenStore
import com.victorpolitakis.pesto.di.AppScope
import com.victorpolitakis.pesto.protocol.ClientMessage
import com.victorpolitakis.pesto.protocol.Ready
import com.victorpolitakis.pesto.protocol.ServerMessage
import com.victorpolitakis.pesto.protocol.Start
import com.victorpolitakis.pesto.protocol.decode
import com.victorpolitakis.pesto.protocol.encode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import javax.inject.Inject
import javax.inject.Singleton

/** What arrives from the backend: a message, or the end of the connection. */
sealed interface Incoming {
    data class Message(val message: ServerMessage) : Incoming

    /** The connection ended. [failure] is true when it broke (network, refused, bad token). */
    data class Closed(val failure: Boolean, val reason: String) : Incoming

    companion object {
        /** The [Closed.reason] when this phone has no token, or the backend refused it (Δ24). */
        const val UNAUTHORIZED = "unauthorized"
    }
}

/** Where the speech recognition of a dictation ran: the History shows it (PLAN_offline-mode.md §4β). */
enum class DictationMode(val stored: String) { ONLINE("online"), OFFLINE("offline") }

/** One connection = one dictation (docs/protocol.md). */
interface BackendConnection {
    val incoming: ReceiveChannel<Incoming>

    /** Soniox through the backend, unless it is the model on the phone (local/LocalConnection). */
    val mode: DictationMode get() = DictationMode.ONLINE

    /** Sends [start], then what was sent before it: start is always the first message. Once. */
    fun start(start: Start)

    /** Before [start], it waits in a queue. */
    fun sendAudio(pcm: ByteArray)

    /** Before [start], it waits in a queue. */
    fun send(message: ClientMessage)

    fun close()
}

interface BackendClient {
    /**
     * Opens the WebSocket at once, so it connects while the start message is still
     * being built (StartBuilder). Audio may be sent at once: it is queued.
     */
    fun open(): BackendConnection
}

/** The URL of the dictation. The token is not here: each phone has its own, from pairing (Δ24). */
data class BackendConfig(val url: String, val showcaseSecret: String = "") {
    val isShowcase: Boolean get() = showcaseSecret.isNotBlank()

    override fun toString() = "BackendConfig(url=$url, showcase=$isShowcase)"
}

fun interface ShowcaseEnroller {
    /** Ensures a valid showcase device token is saved (re-enrolling if needed). True if a token is now present. */
    suspend fun ensureEnrolled(): Boolean
}

@Singleton
class OkHttpBackendClient @Inject constructor(
    private val sockets: WebSocket.Factory,
    private val config: BackendConfig,
    private val tokens: DeviceTokenStore,
    @param:AppScope private val scope: CoroutineScope,
    private val enroller: ShowcaseEnroller = ShowcaseEnroller { false },
) : BackendClient {
    override fun open(): BackendConnection {
        val incoming = Channel<Incoming>(Channel.UNLIMITED)
        val token = tokens.current()
        if (token == null) {
            if (!config.isShowcase) return Refused(incoming)
            val connection = Queued(incoming, recordReplay = false)
            scope.launch {
                val enrolled = withTimeoutOrNull(ENROL_TIMEOUT_MS) { enroller.ensureEnrolled() } == true
                val freshToken = if (enrolled) tokens.current() else null
                if (freshToken != null) {
                    attach(connection, freshToken, allowRetry = false)
                } else {
                    connection.emitClosed(webSocket = null, failure = true, reason = "no_server")
                }
            }
            return connection
        }
        val connection = Queued(incoming, recordReplay = config.isShowcase)
        attach(connection, token, allowRetry = config.isShowcase)
        return connection
    }

    private fun attach(connection: Queued, token: String, allowRetry: Boolean) {
        val request = Request.Builder()
            .url(config.url)
            .header("Authorization", "Bearer $token")
            .build()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                // TODO(experimental): an llm_partial message (Haiku streaming to the panel) would be
                // dropped here as an unknown type: a new class in Protocol.kt first.
                val message = runCatching { decode(text) }.getOrNull() ?: return
                if (message === Ready) connection.onReady(webSocket)
                connection.emitMessage(webSocket, message)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                // 1008 = wrong token (docs/protocol.md)
                val refused = code == 1008
                if (refused && allowRetry && connection.beginRetry(webSocket)) {
                    retryEnrol(connection)
                    return
                }
                if (refused) forgetToken()
                connection.emitClosed(
                    webSocket = webSocket,
                    failure = refused,
                    reason = if (refused) Incoming.UNAUTHORIZED else "closed:$code",
                )
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // A wrong or revoked token is refused before the handshake, which ends as HTTP 403.
                val refused = response?.code == 403
                if (refused && allowRetry && connection.beginRetry(webSocket)) {
                    retryEnrol(connection)
                    return
                }
                if (refused) forgetToken()
                connection.emitClosed(
                    webSocket = webSocket,
                    failure = true,
                    reason = if (refused) Incoming.UNAUTHORIZED else t.javaClass.simpleName,
                )
            }
        }
        connection.attach { sockets.newWebSocket(request, listener) }
    }

    private fun retryEnrol(connection: Queued) {
        scope.launch {
            tokens.clear()
            val enrolled = withTimeoutOrNull(ENROL_TIMEOUT_MS) { enroller.ensureEnrolled() } == true
            val freshToken = if (enrolled) tokens.current() else null
            if (freshToken != null) {
                attach(connection, freshToken, allowRetry = false)
            } else {
                connection.emitClosed(webSocket = null, failure = true, reason = "no_server")
            }
        }
    }

    /** Revoked (or never valid): C3 asks for a new pairing at the next open of the app. */
    private fun forgetToken() {
        scope.launch { tokens.clear() }
    }

    /**
     * Holds audio and messages until [start] and until a socket is attached, since the backend
     * takes nothing else as the first message. In showcase mode, also keeps a bounded pre-Ready
     * replay buffer so a single transparent re-enrolment on 403/1008 can replay [start] + audio.
     */
    private class Queued(
        private val channel: Channel<Incoming>,
        private var recordReplay: Boolean,
    ) : BackendConnection {
        override val incoming: ReceiveChannel<Incoming> = channel

        private var socket: WebSocket? = null
        private var startJson: String? = null
        private val waiting = mutableListOf<Any>()
        private val replayBuffer = mutableListOf<Any>()
        private var replayAudioBytes = 0
        private var readyReceived = false
        private var retried = false
        private var clientClosed = false
        private var terminalEmitted = false

        @Synchronized
        fun attach(openSocket: () -> WebSocket) {
            if (clientClosed || terminalEmitted) return
            val ws = openSocket()
            socket = ws
            val start = startJson ?: return
            ws.send(start)
            if (replayBuffer.isNotEmpty()) {
                replayBuffer.forEach { write(ws, it) }
                replayBuffer.clear()
                replayAudioBytes = 0
            }
            waiting.forEach { writeAndRecord(ws, it) }
            waiting.clear()
        }

        @Synchronized
        fun onReady(webSocket: WebSocket) {
            if (socket !== webSocket) return
            readyReceived = true
            recordReplay = false
            replayBuffer.clear()
            replayAudioBytes = 0
        }

        @Synchronized
        fun beginRetry(webSocket: WebSocket): Boolean {
            if (socket !== webSocket || clientClosed || terminalEmitted || readyReceived || retried) return false
            retried = true
            recordReplay = false
            socket = null
            return true
        }

        @Synchronized
        fun emitMessage(webSocket: WebSocket, message: ServerMessage) {
            if (socket !== webSocket || terminalEmitted) return
            channel.trySend(Incoming.Message(message))
        }

        @Synchronized
        fun emitClosed(webSocket: WebSocket?, failure: Boolean, reason: String) {
            if (terminalEmitted) return
            if (webSocket != null && socket !== webSocket) return
            terminalEmitted = true
            socket = null
            replayBuffer.clear()
            replayAudioBytes = 0
            waiting.clear()
            channel.trySend(Incoming.Closed(failure = failure, reason = reason))
            channel.close()
        }

        @Synchronized
        override fun start(start: Start) {
            if (startJson != null || clientClosed || terminalEmitted) return
            val encoded = encode(start)
            startJson = encoded
            val ws = socket ?: return
            ws.send(encoded)
            waiting.forEach { writeAndRecord(ws, it) }
            waiting.clear()
        }

        @Synchronized
        override fun sendAudio(pcm: ByteArray) = queue(pcm.toByteString())

        @Synchronized
        override fun send(message: ClientMessage) = queue(encode(message))

        @Synchronized
        override fun close() {
            clientClosed = true
            replayBuffer.clear()
            replayAudioBytes = 0
            socket?.close(1000, null)
        }

        private fun queue(item: Any) {
            if (clientClosed || terminalEmitted) return
            val ws = socket
            if (ws != null && startJson != null) {
                writeAndRecord(ws, item)
            } else {
                waiting += item
            }
        }

        private fun writeAndRecord(ws: WebSocket, item: Any) {
            write(ws, item)
            if (recordReplay && !readyReceived) {
                when (item) {
                    is String -> replayBuffer += item
                    is ByteString -> {
                        if (replayAudioBytes + item.size <= MAX_REPLAY_AUDIO_BYTES) {
                            replayBuffer += item
                            replayAudioBytes += item.size
                        }
                    }
                }
            }
        }

        private fun write(ws: WebSocket, item: Any) {
            when (item) {
                is String -> ws.send(item)
                is ByteString -> ws.send(item)
            }
        }
    }

    /** A connection that was never opened: it only says why. */
    private class Refused(override val incoming: Channel<Incoming>) : BackendConnection {
        init {
            incoming.trySend(Incoming.Closed(failure = true, reason = Incoming.UNAUTHORIZED))
            incoming.close()
        }

        override fun start(start: Start) = Unit

        override fun sendAudio(pcm: ByteArray) = Unit

        override fun send(message: ClientMessage) = Unit

        override fun close() = Unit
    }

    private companion object {
        const val ENROL_TIMEOUT_MS = 3_000L
        const val MAX_REPLAY_AUDIO_BYTES = 64 * 1024
    }
}

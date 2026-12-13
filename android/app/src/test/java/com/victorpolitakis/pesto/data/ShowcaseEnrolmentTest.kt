package com.victorpolitakis.pesto.data

import com.victorpolitakis.pesto.FakeBackendApi
import com.victorpolitakis.pesto.FakeDeviceTokenStore
import com.victorpolitakis.pesto.FakeLog
import com.victorpolitakis.pesto.backend.AuthCheck
import com.victorpolitakis.pesto.backend.BackendConfig
import com.victorpolitakis.pesto.backend.Incoming
import com.victorpolitakis.pesto.backend.OkHttpBackendClient
import com.victorpolitakis.pesto.backend.PairResult
import com.victorpolitakis.pesto.backend.ShowcaseEnroller
import com.victorpolitakis.pesto.protocol.PairRequest
import com.victorpolitakis.pesto.protocol.Ready
import com.victorpolitakis.pesto.protocol.Start
import com.victorpolitakis.pesto.protocol.protocolJson
import com.victorpolitakis.pesto.util.WallClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ProtocolException

/**
 * The showcase build (Showcase.command): the phone enrols itself with the secret in the APK,
 * silently re-enrols a revoked token, and never blocks a dictation or the startup on the host.
 * The secret, the install id and the token never reach the log or a `toString()`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShowcaseEnrolmentTest {

    // --- PairingRepository: the enrolment ---

    private val api = FakeBackendApi()
    private val tokens = FakeDeviceTokenStore(token = null, id = INSTALL_ID)
    private val log = FakeLog()
    private var now = 1_000_000L

    private fun repository(
        secret: String = SECRET,
        api: FakeBackendApi = this.api,
        tokens: FakeDeviceTokenStore = this.tokens,
    ) = PairingRepository(
        api,
        tokens,
        { DEVICE },
        log,
        BackendConfig("ws://127.0.0.1:8000/v1/dictate", secret),
        WallClock { now },
    )

    private fun noSecretsInTheLog() {
        val logged = log.lines.joinToString("\n")
        assertFalse("the secret is in the log: $logged", SECRET in logged)
        assertFalse("the token is in the log: $logged", "showcase-token" in logged)
        assertFalse("the install id is in the log: $logged", INSTALL_ID in logged)
        assertFalse("a pairing code is in the log: $logged", "12345678" in logged)
    }

    @Test
    fun `unpaired showcase enrols with the secret, its name and its install id`() = runTest {
        val pairing = repository()

        assertTrue(pairing.isShowcase)
        assertFalse(pairing.isPaired())
        assertTrue(pairing.ensureEnrolled())

        assertEquals(listOf(Triple(SECRET, DEVICE, INSTALL_ID)), api.enrols)
        assertEquals("showcase-token", tokens.current())
        assertTrue(pairing.isPaired())
        assertTrue("the log does not say the enrolment happened: ${log.lines}", log.lines.any { "showcase enrol result=Paired" in it })
        noSecretsInTheLog()
    }

    @Test
    fun `a valid token is kept, and the host is only asked whether it is still valid`() = runTest {
        tokens.save("device-token")
        api.authCheck = AuthCheck.VALID
        val pairing = repository()

        assertTrue(pairing.ensureEnrolled())

        assertEquals(emptyList<Triple<String, String, String>>(), api.enrols)
        assertEquals(listOf("device-token"), api.authChecks)
        assertEquals("device-token", tokens.current())
        noSecretsInTheLog()
    }

    @Test
    fun `a revoked token is dropped and the phone enrols again, silently`() = runTest {
        tokens.save("revoked-token")
        api.authCheck = AuthCheck.UNAUTHORIZED
        val pairing = repository()

        assertTrue(pairing.ensureEnrolled())

        assertEquals(listOf("revoked-token"), api.authChecks)
        assertEquals(listOf(Triple(SECRET, DEVICE, INSTALL_ID)), api.enrols)
        assertEquals("showcase-token", tokens.current())
        assertTrue(pairing.isPaired())
        assertTrue(log.lines.any { "showcase enrol result=Paired" in it })
        noSecretsInTheLog()
    }

    @Test
    fun `the host down with a token keeps the token and says no`() = runTest {
        tokens.save("device-token")
        api.authCheck = AuthCheck.UNREACHABLE
        val pairing = repository()

        assertFalse(pairing.ensureEnrolled())

        assertEquals(emptyList<Triple<String, String, String>>(), api.enrols)
        assertEquals("device-token", tokens.current())
        noSecretsInTheLog()
    }

    @Test
    fun `the host down without a token leaves the phone unpaired, without crashing`() = runTest {
        api.enrolResult = PairResult.Failed("ConnectException")
        val pairing = repository()

        assertFalse(pairing.ensureEnrolled())

        assertFalse(pairing.isPaired())
        assertNull(tokens.current())
        assertTrue(log.lines.any { "showcase enrol result=Failed ConnectException" in it })
        noSecretsInTheLog()
    }

    @Test
    fun `a refused secret is not retried in a loop and says no`() = runTest {
        api.enrolResult = PairResult.WrongCode
        val pairing = repository()

        assertFalse(pairing.ensureEnrolled())

        assertEquals(1, api.enrols.size)
        assertFalse(pairing.isPaired())
        assertTrue(log.lines.any { "showcase enrol result=Rejected" in it })
        noSecretsInTheLog()
    }

    @Test
    fun `a normal build never enrols and only reports whether the phone is paired`() = runTest {
        tokens.save("device-token")
        val paired = repository(secret = "")
        assertFalse(paired.isShowcase)
        assertTrue(paired.ensureEnrolled())
        assertEquals(emptyList<Triple<String, String, String>>(), api.enrols)

        val unpairedTokens = FakeDeviceTokenStore(token = null, id = INSTALL_ID)
        val unpaired = repository(secret = "", tokens = unpairedTokens)
        assertFalse(unpaired.ensureEnrolled())
        assertFalse(unpaired.isPaired())
        assertEquals(emptyList<Triple<String, String, String>>(), api.enrols)
        assertFalse(unpaired.retryShowcaseEnrolmentIfNeeded())
        assertEquals(emptyList<Triple<String, String, String>>(), api.enrols)
    }

    @Test
    fun `the background retry debounces, then tries once after five seconds`() = runTest {
        api.enrolResult = PairResult.Failed("ConnectException")
        val pairing = repository()

        assertFalse(pairing.retryShowcaseEnrolmentIfNeeded())
        assertEquals(1, api.enrols.size)

        // The same moment, and just under five seconds later: no second call to the host.
        now += 4_999
        assertFalse(pairing.retryShowcaseEnrolmentIfNeeded())
        assertEquals(1, api.enrols.size)

        // Five seconds have passed: one attempt, and it succeeds this time.
        now += 1
        api.enrolResult = PairResult.Paired("showcase-token")
        assertTrue(pairing.retryShowcaseEnrolmentIfNeeded())
        assertEquals(2, api.enrols.size)
        assertEquals("showcase-token", tokens.current())

        // Now paired: no more attempts, whoever asks.
        now += 60_000
        assertTrue(pairing.retryShowcaseEnrolmentIfNeeded())
        assertEquals(2, api.enrols.size)
        noSecretsInTheLog()
    }

    // --- OkHttpBackendClient in showcase mode: the dictation takes the re-enrolment for free ---

    private class FakeSocket(private val request: Request) : WebSocket {
        val sent = mutableListOf<Any>()

        override fun request(): Request = request

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean = sent.add(text)

        override fun send(bytes: ByteString): Boolean = sent.add(bytes)

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakeSockets : WebSocket.Factory {
        val opened = mutableListOf<Pair<FakeSocket, WebSocketListener>>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            FakeSocket(request).also { opened += it to listener }
    }

    private val sockets = FakeSockets()

    private fun TestScope.client(enroller: ShowcaseEnroller) =
        OkHttpBackendClient(
            sockets,
            BackendConfig("ws://127.0.0.1:8000/v1/dictate", SECRET),
            tokens,
            backgroundScope,
            enroller,
        )

    /** A host that answers: the enrolment saves the fresh token, as the real one does. */
    private fun enrolling(saves: String = "fresh-token", calls: MutableList<Unit> = mutableListOf()) =
        ShowcaseEnroller {
            calls += Unit
            tokens.save(saves)
            true
        }

    private fun refused(request: Request) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden").build()

    @Test
    fun `unpaired, the client enrols first and then sends start and the queued audio`() = runTest {
        val calls = mutableListOf<Unit>()
        val connection = client(enrolling(calls = calls)).open()

        // Audio comes before the socket: it waits, and goes after start.
        connection.sendAudio(ByteArray(8))
        runCurrent()

        assertEquals(1, calls.size)
        val (socket, _) = sockets.opened.single()
        assertEquals("Bearer fresh-token", socket.request().header("Authorization"))

        connection.start(Start(profile = "mail"))
        assertEquals(2, socket.sent.size)
        assertTrue((socket.sent[0] as String).contains("\"type\":\"start\""))
        assertTrue(socket.sent[1] is ByteString)
    }

    @Test
    fun `unpaired and the host is down - it says no_server, not unauthorized`() = runTest {
        val connection = client(ShowcaseEnroller { false }).open()

        assertEquals(
            Incoming.Closed(failure = true, reason = "no_server"),
            connection.incoming.receive(),
        )
        assertTrue("nothing is opened without a token", sockets.opened.isEmpty())
    }

    @Test
    fun `a revoked token refused with 403 re-enrols once and replays start and audio`() = runTest {
        tokens.save("revoked-token")
        val calls = mutableListOf<Unit>()
        val connection = client(enrolling(saves = "new-token", calls = calls)).open()

        val (socket, listener) = sockets.opened.single()
        assertEquals("Bearer revoked-token", socket.request().header("Authorization"))
        connection.start(Start(profile = "mail"))
        connection.sendAudio(ByteArray(16))
        assertEquals(2, socket.sent.size)

        listener.onFailure(socket, ProtocolException("Expected HTTP 101"), refused(socket.request()))
        runCurrent()

        assertEquals(1, calls.size)
        assertEquals("new-token", tokens.current())
        assertEquals(2, sockets.opened.size)
        val (fresh, _) = sockets.opened[1]
        assertEquals("Bearer new-token", fresh.request().header("Authorization"))
        assertEquals(2, fresh.sent.size)
        assertTrue((fresh.sent[0] as String).contains("\"type\":\"start\""))
        assertTrue(fresh.sent[1] is ByteString)
        assertNull("a transparent retry is not an error to the dictation", connection.incoming.tryReceive().getOrNull())
    }

    @Test
    fun `a close with 1008 before ready re-enrols once and replays start and audio`() = runTest {
        tokens.save("revoked-token")
        val calls = mutableListOf<Unit>()
        val connection = client(enrolling(saves = "new-token", calls = calls)).open()

        val (socket, listener) = sockets.opened.single()
        connection.start(Start(profile = "raw"))
        connection.sendAudio(ByteArray(4))

        listener.onClosing(socket, 1008, "bad token")
        runCurrent()

        assertEquals(1, calls.size)
        assertEquals(2, sockets.opened.size)
        val (fresh, _) = sockets.opened[1]
        assertEquals("Bearer new-token", fresh.request().header("Authorization"))
        assertEquals(2, fresh.sent.size)
        assertTrue((fresh.sent[0] as String).contains("\"type\":\"start\""))
        assertTrue(fresh.sent[1] is ByteString)
    }

    @Test
    fun `a second refusal does not loop - it ends as unauthorized`() = runTest {
        tokens.save("revoked-token")
        val calls = mutableListOf<Unit>()
        val connection = client(enrolling(saves = "new-token", calls = calls)).open()

        val (socket, listener) = sockets.opened.single()
        connection.start(Start())
        listener.onFailure(socket, ProtocolException("Expected HTTP 101"), refused(socket.request()))
        runCurrent()

        val (fresh, freshListener) = sockets.opened[1]
        freshListener.onFailure(fresh, ProtocolException("Expected HTTP 101"), refused(fresh.request()))
        runCurrent()

        assertEquals("exactly one re-enrolment, ever", 1, calls.size)
        assertEquals("exactly one retry", 2, sockets.opened.size)
        assertEquals(
            Incoming.Closed(failure = true, reason = Incoming.UNAUTHORIZED),
            connection.incoming.receive(),
        )
        assertNull(tokens.current())
    }

    @Test
    fun `after ready a 1008 is a real refusal, not a retry`() = runTest {
        tokens.save("revoked-token")
        val calls = mutableListOf<Unit>()
        val connection = client(enrolling(calls = calls)).open()

        val (socket, listener) = sockets.opened.single()
        connection.start(Start())
        listener.onMessage(socket, """{"type":"ready"}""")
        listener.onClosing(socket, 1008, "bad token")
        runCurrent()

        assertEquals(emptyList<Unit>(), calls)
        assertEquals(1, sockets.opened.size)
        assertEquals(Incoming.Message(Ready), connection.incoming.receive())
        assertEquals(
            Incoming.Closed(failure = true, reason = Incoming.UNAUTHORIZED),
            connection.incoming.receive(),
        )
        assertNull(tokens.current())
    }

    // --- PairRequest: what goes on the wire, and what a log line may say ---

    @Test
    fun `a normal pair request has the code and no showcase fields`() {
        val encoded = protocolJson.encodeToString(PairRequest.serializer(), PairRequest(code = "12345678", deviceName = DEVICE))
        val json = Json.parseToJsonElement(encoded).jsonObject

        assertEquals(setOf("code", "device_name"), json.keys)
        assertEquals("12345678", json["code"].toString().trim('"'))
        assertEquals(DEVICE, json["device_name"].toString().trim('"'))
        assertFalse("enrol_secret" in encoded)
        assertFalse("install_id" in encoded)
    }

    @Test
    fun `a showcase pair request has no code, and never prints the secret`() {
        val request = PairRequest(enrolSecret = SECRET, deviceName = DEVICE, installId = INSTALL_ID)
        val encoded = protocolJson.encodeToString(PairRequest.serializer(), request)
        val json: JsonObject = Json.parseToJsonElement(encoded).jsonObject

        assertEquals(setOf("enrol_secret", "device_name", "install_id"), json.keys)
        assertFalse("\"code\"" in encoded)
        assertEquals(SECRET, json["enrol_secret"].toString().trim('"'))
        assertEquals(INSTALL_ID, json["install_id"].toString().trim('"'))

        assertFalse("the secret is in toString(): $request", SECRET in request.toString())
        assertFalse("the install id is in toString(): $request", INSTALL_ID in request.toString())
        assertEquals("PairRequest(deviceName=$DEVICE, showcase=true)", request.toString())
    }

    private companion object {
        const val SECRET = "secret-1234567890"
        const val DEVICE = "POCO"
        const val INSTALL_ID = "abcd1234"
    }
}
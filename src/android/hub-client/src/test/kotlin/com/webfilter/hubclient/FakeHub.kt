package com.webfilter.hubclient

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The hub's HTTPS API (HubServer.cs) over MockWebServer with real TLS and client certificates. Written independently of
 * the production code (its own HMAC), so a pairing that works here is a pairing between two implementations of the protocol.
 * The real C# hub is exercised by the opt-in RealHubTest.
 */
class FakeHub(
    val ca: TestPki.Authority = TestPki.authority(),
    /** The code the hub shows, normalized (12 characters). */
    val code: String = "ABCDEFGHJKMN",
    serverEku: List<String>? = listOf(TestPki.SERVER_AUTH),
) {
    private val serverKey = TestPki.keyPair()
    val serverLeaf: X509Certificate = TestPki.issue(ca, "WebFilter Hub test", serverKey.public, serverEku)
    val server = MockWebServer()

    /** device id by SHA-256 of the client certificate the hub issued. */
    private val devices = ConcurrentHashMap<String, String>()
    private val revoked = ConcurrentHashMap.newKeySet<String>()
    private var codeUsed = false

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val uploads = CopyOnWriteArrayList<UploadDto>()
    val rawUploads = CopyOnWriteArrayList<String>()
    val createdRequests = CopyOnWriteArrayList<RequestDto>()
    val unregistered = CopyOnWriteArrayList<String>()
    val pairRequests = CopyOnWriteArrayList<PairRequest>()

    @Volatile var snapshotVersion = 1
    @Volatile var settings: JsonElement = buildJsonObject { put("timeZone", "Asia/Jerusalem") }
    @Volatile var createRequestResult = CreateRequestResult("created", "hub-req-1")
    @Volatile var failAllWith: Int? = null
    @Volatile var hubProofOverride: String? = null
    @Volatile var caOverrideForResponse: X509Certificate? = null

    /** Versions to announce on /v1/changes; each connection serves one event (or a keep-alive after [streamWaitMillis]). */
    val pushes = LinkedBlockingQueue<Int>()
    @Volatile var streamWaitMillis = 1500L
    val streamConnections = java.util.concurrent.atomic.AtomicInteger()

    val host: String get() = "127.0.0.1:${server.port}"

    init {
        server.useHttps(TestPki.serverHandshake(serverLeaf, serverKey, ca.certificate, trusted = ca.certificate).sslSocketFactory(), false)
        server.requestClientAuth()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return handle(request)
            }
        }
    }

    fun start(): FakeHub {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return this
    }

    fun shutdown() = server.shutdown()

    fun revokeAll() {
        revoked.addAll(devices.keys)
    }

    val deviceCount: Int get() = devices.size

    /** Pairing codes expect the 12 characters; a hub shows them as XXXX-XXXX-XXXX. */
    fun displayCode() = "${code.substring(0, 4)}-${code.substring(4, 8)}-${code.substring(8)}"

    private fun handle(request: RecordedRequest): MockResponse {
        failAllWith?.let { return MockResponse().setResponseCode(it) }
        val path = request.path!!.substringBefore('?')
        if (path == HubPaths.PAIR && request.method == "POST") return pair(request)
        val device = authorize(request) ?: return MockResponse().setResponseCode(401)
        return when {
            path == HubPaths.SNAPSHOT && request.method == "GET" -> {
                val since = request.requestUrl?.queryParameter("since")?.toIntOrNull() ?: -1
                if (since == snapshotVersion) MockResponse().setResponseCode(204)
                else json(HubJson.encodeToString(SnapshotDto.serializer(), SnapshotDto(snapshotVersion, settings)))
            }
            path == HubPaths.UPLOAD && request.method == "POST" -> {
                val raw = request.body.readUtf8()
                rawUploads += raw
                uploads += HubJson.decodeFromString(UploadDto.serializer(), raw)
                json(HubJson.encodeToString(UploadResult.serializer(), UploadResult(snapshotVersion)))
            }
            path == HubPaths.REQUESTS && request.method == "POST" -> {
                createdRequests += HubJson.decodeFromString(CreateRequestDto.serializer(), request.body.readUtf8()).request
                json(HubJson.encodeToString(CreateRequestResult.serializer(), createRequestResult))
            }
            path == HubPaths.UNREGISTER && request.method == "POST" -> {
                val body = HubJson.decodeFromString(UnregisterRequest.serializer(), request.body.readUtf8())
                unregistered += device
                revoked += devices.entries.first { it.value == device }.key
                MockResponse().setResponseCode(if (body.reason == "uninstall") 204 else 400)
            }
            path == HubPaths.CHANGES && request.method == "GET" -> {
                streamConnections.incrementAndGet()
                val version = pushes.poll(streamWaitMillis, TimeUnit.MILLISECONDS)
                val event = if (version != null) "event: version\ndata: {\"version\":$version}\n\n" else ": keep-alive\n\n"
                MockResponse().setHeader("Content-Type", "text/event-stream").setBody(": connected\n\n$event")
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun authorize(request: RecordedRequest): String? {
        val certificate = request.handshake?.peerCertificates?.firstOrNull() as? X509Certificate ?: return null
        val key = sha256Hex(certificate.encoded)
        return if (key in revoked) null else devices[key]
    }

    private fun pair(request: RecordedRequest): MockResponse {
        val body = HubJson.decodeFromString(PairRequest.serializer(), request.body.readUtf8())
        pairRequests += body
        val decoder = Base64.getDecoder()
        val csr = decoder.decode(body.csrBase64)
        val expected = hmac(code, csr + MessageDigest.getInstance("SHA-256").digest(serverLeaf.encoded))
        if (codeUsed || !MessageDigest.isEqual(expected, decoder.decode(body.proof))) return MockResponse().setResponseCode(403)
        codeUsed = true

        val publicKey = JcaPKCS10CertificationRequest(csr).publicKey
        val issued = TestPki.issue(ca, "device:${body.deviceId}", publicKey, listOf(TestPki.CLIENT_AUTH), ipSan = null)
        devices[sha256Hex(issued.encoded)] = body.deviceId
        val caDer = (caOverrideForResponse ?: ca.certificate).encoded
        val proof = hubProofOverride ?: Base64.getEncoder().encodeToString(hmac(code, issued.encoded, caDer))
        val encoder = Base64.getEncoder()
        return json(
            HubJson.encodeToString(
                PairResponse.serializer(),
                PairResponse("test-hub", encoder.encodeToString(issued.encoded), encoder.encodeToString(caDer), proof),
            ),
        )
    }

    private fun json(text: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(text)

    private fun hmac(code: String, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        parts.forEach(mac::update)
        return mac.doFinal()
    }

    private fun sha256Hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

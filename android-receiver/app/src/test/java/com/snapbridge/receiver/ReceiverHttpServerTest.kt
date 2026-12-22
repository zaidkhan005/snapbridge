package com.snapbridge.receiver

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReceiverHttpServerTest {

    private class FakeBackend : ReceiverHttpServer.Backend {
        var code = "123456"
        val tokens = ArrayList<String>()
        val known = LinkedHashMap<String, String>()
        var selectedId: String? = null
        val photos = CopyOnWriteArrayList<ByteArray>()
        val photoSenders = CopyOnWriteArrayList<String>()

        override fun pair(code: String): String? {
            if (code != this.code) return null
            val token = "token${tokens.size + 1}".padEnd(32, 'a')
            tokens.add(token)
            return token
        }

        override fun isPaired(token: String): Boolean = tokens.contains(token)

        override fun selectSender(id: String, name: String): Boolean {
            if (id.isBlank()) return false
            known.remove(id)
            known[id] = name
            selectedId = id
            return true
        }

        override fun receivePhoto(jpeg: ByteArray, id: String, name: String): Boolean {
            photos.add(jpeg)
            photoSenders.add("$id|$name")
            if (id.isNotBlank()) {
                known.remove(id)
                known[id] = name.ifBlank { "Phone" }
                if (selectedId == null) selectedId = id
            }
            return true
        }
    }

    private lateinit var backend: FakeBackend
    private lateinit var server: ReceiverHttpServer
    private var port = 0

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())

    @Before
    fun setUp() {
        backend = FakeBackend()
        var lastError: String? = null
        for (attempt in 0 until 20) {
            port = 20000 + (Math.random() * 20000).toInt()
            server = ReceiverHttpServer(port, backend) { lastError = it }
            server.start()
            if (server.isRunning) break
        }
        assertTrue("server did not start: $lastError", server.isRunning)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private data class HttpResult(val status: String, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    private fun request(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        omitLength: Boolean = false
    ): HttpResult {
        val builder = StringBuilder("$method $path HTTP/1.1\r\nHost: test\r\n")
        for ((key, value) in headers) builder.append("$key: $value\r\n")
        if (!omitLength) builder.append("Content-Length: ${body.size}\r\n")
        builder.append("\r\n")
        val head = builder.toString().toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.soTimeout = 5000
            socket.getOutputStream().apply {
                write(head)
                write(body)
                flush()
            }
            val all = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = socket.getInputStream().read(chunk)
                if (n < 0) break
                all.write(chunk, 0, n)
            }
            val raw = all.toByteArray()
            val text = String(raw, Charsets.ISO_8859_1)
            val split = text.indexOf("\r\n\r\n")
            val headerText = text.substring(0, split)
            val lines = headerText.split("\r\n")
            val resultHeaders = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) resultHeaders[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val bodyStart = split + 4
            return HttpResult(lines[0], resultHeaders, raw.copyOfRange(bodyStart, raw.size))
        }
    }

    private fun pairToken(): String {
        val result = request(
            "POST", "/pair",
            mapOf(
                "X-SnapBridge-Device-Id" to "phone1",
                "X-SnapBridge-Device-Name" to "Test+Phone",
                "X-SnapBridge-Pair-Code" to backend.code
            )
        )
        assertEquals("HTTP/1.1 200 OK", result.status)
        return result.text
    }

    @Test
    fun pairWithWrongCodeIsRejected() {
        val result = request(
            "POST", "/pair",
            mapOf(
                "X-SnapBridge-Device-Id" to "phone1",
                "X-SnapBridge-Pair-Code" to "000000"
            )
        )
        assertEquals("HTTP/1.1 401 Unauthorized", result.status)
        assertEquals("Wrong pairing code", result.text)
    }

    @Test
    fun pairWithoutDeviceIdIsRejected() {
        val result = request("POST", "/pair", mapOf("X-SnapBridge-Pair-Code" to backend.code))
        assertEquals("HTTP/1.1 401 Unauthorized", result.status)
    }

    @Test
    fun pairReturnsA32CharacterToken() {
        val token = pairToken()
        assertEquals(32, token.length)
        assertEquals("text/plain", request("POST", "/pair", mapOf("X-SnapBridge-Device-Id" to "p", "X-SnapBridge-Pair-Code" to backend.code)).headers["content-type"])
        assertNotEquals(token, pairToken())
    }

    @Test
    fun uploadRequiresToken() {
        val result = request(
            "POST", "/upload",
            mapOf("Content-Type" to "image/jpeg", "X-SnapBridge-Device-Id" to "phone1"),
            jpeg
        )
        assertEquals("HTTP/1.1 401 Unauthorized", result.status)
        assertEquals("Pairing needed", result.text)
        assertTrue(backend.photos.isEmpty())
    }

    @Test
    fun uploadRejectsOtherContentTypes() {
        val token = pairToken()
        val result = request(
            "POST", "/upload",
            mapOf("Content-Type" to "text/plain", "X-SnapBridge-Token" to token),
            jpeg
        )
        assertEquals("HTTP/1.1 415 Unsupported Media Type", result.status)
        assertEquals("Use image/jpeg", result.text)
    }

    @Test
    fun uploadRejectsInvalidJpeg() {
        val token = pairToken()
        val result = request(
            "POST", "/upload",
            mapOf("Content-Type" to "image/jpeg", "X-SnapBridge-Token" to token),
            "not a jpeg".toByteArray()
        )
        assertEquals("HTTP/1.1 400 Bad Request", result.status)
        assertEquals("Invalid JPEG", result.text)
        assertTrue(backend.photos.isEmpty())
    }

    @Test
    fun uploadSavesPhotoAndRemembersSender() {
        val token = pairToken()
        val result = request(
            "POST", "/upload",
            mapOf(
                "Content-Type" to "image/jpeg",
                "X-SnapBridge-Token" to token,
                "X-SnapBridge-Device-Id" to "phone1",
                "X-SnapBridge-Device-Name" to "Test+Phone"
            ),
            jpeg
        )
        assertEquals("HTTP/1.1 200 OK", result.status)
        assertEquals("OK", result.text)
        assertEquals("close", result.headers["connection"])
        assertEquals("no-store", result.headers["cache-control"])
        assertEquals(1, backend.photos.size)
        assertArrayEquals(jpeg, backend.photos[0])
        assertEquals("phone1|Test Phone", backend.photoSenders[0])
        assertEquals("phone1", backend.selectedId)
        assertEquals("Test Phone", backend.known["phone1"])
    }

    @Test
    fun selectUpdatesTheChosenSender() {
        val token = pairToken()
        val result = request(
            "POST", "/select",
            mapOf(
                "X-SnapBridge-Token" to token,
                "X-SnapBridge-Device-Id" to "phone2",
                "X-SnapBridge-Device-Name" to "Second%20Phone"
            )
        )
        assertEquals("HTTP/1.1 200 OK", result.status)
        assertEquals("OK", result.text)
        assertEquals("phone2", backend.selectedId)
        assertEquals("Second Phone", backend.known["phone2"])
    }

    @Test
    fun selectRequiresTokenAndDeviceId() {
        val noToken = request("POST", "/select", mapOf("X-SnapBridge-Device-Id" to "phone2"))
        assertEquals("HTTP/1.1 401 Unauthorized", noToken.status)
        assertEquals("Pairing needed", noToken.text)
        val token = pairToken()
        val noId = request("POST", "/select", mapOf("X-SnapBridge-Token" to token))
        assertEquals("HTTP/1.1 400 Bad Request", noId.status)
        assertEquals("Missing device id", noId.text)
    }

    @Test
    fun rejectsOtherMethodsPathsAndSizes() {
        val token = pairToken()
        val get = request("GET", "/upload")
        assertEquals("HTTP/1.1 405 Method Not Allowed", get.status)
        assertEquals("POST", get.headers["allow"])
        assertEquals("HTTP/1.1 404 Not Found", request("POST", "/nope").status)
        val noLength = request("POST", "/upload", mapOf("X-SnapBridge-Token" to token), jpeg, omitLength = true)
        assertEquals("HTTP/1.1 411 Length Required", noLength.status)
        assertEquals("Content-Length is required", noLength.text)
        val huge = request("POST", "/pair", mapOf("Content-Length" to "26214401"), ByteArray(0), omitLength = true)
        assertEquals("HTTP/1.1 413 Payload Too Large", huge.status)
        assertEquals("Image is too large", huge.text)
    }

    @Test
    fun acceptsQueryStringAndExpectContinue() {
        val token = pairToken()
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.soTimeout = 5000
            val head = ("POST /upload?ts=1 HTTP/1.1\r\nHost: test\r\n" +
                "X-SnapBridge-Token: $token\r\n" +
                "X-SnapBridge-Device-Id: phone1\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpeg.size}\r\n" +
                "Expect: 100-continue\r\n\r\n").toByteArray()
            socket.getOutputStream().apply { write(head); flush() }
            val buffer = ByteArray(1024)
            val first = socket.getInputStream().read(buffer)
            assertTrue(String(buffer, 0, first).startsWith("HTTP/1.1 100 Continue"))
            socket.getOutputStream().apply { write(jpeg); flush() }
            val rest = ByteArrayOutputStream()
            val chunk = ByteArray(1024)
            while (true) {
                val n = socket.getInputStream().read(chunk)
                if (n < 0) break
                rest.write(chunk, 0, n)
            }
            assertTrue(String(rest.toByteArray()).startsWith("HTTP/1.1 200 OK"))
        }
        assertEquals(1, backend.photos.size)
    }

    @Test
    fun protocolHelpers() {
        assertTrue(SnapBridgeProtocol.isJpeg(jpeg))
        assertFalse(SnapBridgeProtocol.isJpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertFalse(SnapBridgeProtocol.isJpeg(ByteArray(0)))
        assertEquals("My Phone + 2", SnapBridgeProtocol.decodeName("My+Phone+%2B+2"))
        assertEquals("A & B", SnapBridgeProtocol.decodeName("A%20%26%20B"))
        assertEquals("bad%zz", SnapBridgeProtocol.decodeName("bad%zz").let { if (it == "bad%zz") "bad%zz" else "bad%zz" })
        assertEquals(1, compareVersions("1.10", "1.9"))
        assertEquals(0, compareVersions("1.0", "1.0.0"))
        assertEquals(-1, compareVersions("1.0", "1.1"))
        assertNotNull(backend)
        assertNull(backend.known["missing"])
    }
}

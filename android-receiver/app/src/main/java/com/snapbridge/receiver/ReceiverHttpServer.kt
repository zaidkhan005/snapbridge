package com.snapbridge.receiver

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Constants and checks that are shared by all SnapBridge apps. */
object SnapBridgeProtocol {
    const val SERVICE_TYPE = "_snapbridge._tcp"
    const val PORT = 8765
    const val MAX_UPLOAD_BYTES = 25 * 1024 * 1024
    const val HEADER_DEVICE_ID = "X-SnapBridge-Device-Id"
    const val HEADER_DEVICE_NAME = "X-SnapBridge-Device-Name"
    const val HEADER_TOKEN = "X-SnapBridge-Token"
    const val HEADER_PAIR_CODE = "X-SnapBridge-Pair-Code"

    /** A JPEG starts with FF D8 FF. Same check as the Mac and Windows receivers. */
    fun isJpeg(data: ByteArray): Boolean {
        return data.size >= 3 &&
            data[0] == 0xFF.toByte() &&
            data[1] == 0xD8.toByte() &&
            data[2] == 0xFF.toByte()
    }

    /**
     * Senders use URL encoding for the device name. Android's URLEncoder
     * writes a space as '+', so URLDecoder turns both '+' and %XX back.
     */
    fun decodeName(raw: String): String {
        return try {
            URLDecoder.decode(raw, "UTF-8").trim()
        } catch (e: Exception) {
            raw.trim()
        }
    }
}

/**
 * TCP/HTTP server on port 8765. It speaks the same protocol as the Mac and
 * Windows receivers: /pair, /select and /upload with the X-SnapBridge headers.
 */
class ReceiverHttpServer(
    private val port: Int,
    private val backend: Backend,
    private val log: (String) -> Unit = {}
) {
    interface Backend {
        fun pair(code: String): String?
        fun isPaired(token: String): Boolean
        fun selectSender(id: String, name: String): Boolean
        fun receivePhoto(jpeg: ByteArray, id: String, name: String): Boolean
    }

    private enum class Route { UPLOAD, SELECT, PAIR }

    private data class ParsedRequest(
        val route: Route,
        val contentLength: Int,
        val expectContinue: Boolean,
        val deviceId: String,
        val deviceName: String,
        val token: String,
        val pairCode: String
    )

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var pool: ExecutorService? = null

    @Volatile
    var lastError: String? = null
        private set

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        lastError = null
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            try {
                socket.close()
            } catch (ignored: Exception) {
            }
            running.set(false)
            log("Could not open port $port: $lastError")
            return
        }
        val executor = Executors.newCachedThreadPool()
        serverSocket = socket
        pool = executor
        val thread = Thread({
            while (running.get()) {
                val client: Socket = try {
                    socket.accept()
                } catch (e: Exception) {
                    if (running.get()) log("Accept failed: ${e.message}")
                    break
                }
                try {
                    executor.execute { handleClient(client) }
                } catch (e: Exception) {
                    try {
                        client.close()
                    } catch (ignored: Exception) {
                    }
                }
            }
        }, "snapbridge-accept")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            serverSocket?.close()
        } catch (ignored: Exception) {
        }
        serverSocket = null
        acceptThread = null
        try {
            pool?.shutdownNow()
        } catch (ignored: Exception) {
        }
        pool = null
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 15000
                val input = BufferedInputStream(client.getInputStream())
                val output = client.getOutputStream()

                // Read the header block.
                val accumulator = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var headerEnd = -1
                while (headerEnd < 0) {
                    val count = input.read(chunk)
                    if (count <= 0) return
                    accumulator.write(chunk, 0, count)
                    val data = accumulator.toByteArray()
                    headerEnd = findHeaderEnd(data)
                    if (headerEnd < 0 && data.size > MAX_HEADER_BYTES) {
                        sendResponse(output, "431 Request Header Fields Too Large")
                        return
                    }
                }

                val all = accumulator.toByteArray()
                val headerText = String(all, 0, headerEnd, Charsets.UTF_8)
                val request = parseHeaders(headerText, output) ?: return

                // Read the body.
                val bodyStart = headerEnd + 4
                val body = ByteArray(request.contentLength)
                var have = minOf(all.size - bodyStart, request.contentLength)
                if (have > 0) {
                    System.arraycopy(all, bodyStart, body, 0, have)
                }
                if (have < request.contentLength && request.expectContinue) {
                    output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
                while (have < request.contentLength) {
                    val count = input.read(body, have, request.contentLength - have)
                    if (count <= 0) return
                    have += count
                }

                when (request.route) {
                    Route.PAIR -> {
                        val token = if (request.deviceId.isNotEmpty()) backend.pair(request.pairCode) else null
                        if (token != null) {
                            sendText(output, "200 OK", token)
                        } else {
                            sendText(output, "401 Unauthorized", "Wrong pairing code")
                        }
                    }

                    Route.SELECT -> {
                        if (!backend.isPaired(request.token)) {
                            sendText(output, "401 Unauthorized", "Pairing needed")
                            return
                        }
                        if (request.deviceId.isEmpty()) {
                            sendText(output, "400 Bad Request", "Missing device id")
                            return
                        }
                        if (backend.selectSender(request.deviceId, request.deviceName)) {
                            sendText(output, "200 OK", "OK")
                        } else {
                            sendText(output, "400 Bad Request", "Missing device id")
                        }
                    }

                    Route.UPLOAD -> {
                        if (!backend.isPaired(request.token)) {
                            sendText(output, "401 Unauthorized", "Pairing needed")
                            return
                        }
                        if (!SnapBridgeProtocol.isJpeg(body)) {
                            sendText(output, "400 Bad Request", "Invalid JPEG")
                            return
                        }
                        val saved = try {
                            backend.receivePhoto(body, request.deviceId, request.deviceName)
                        } catch (e: Exception) {
                            log("Could not save photo: ${e.message}")
                            false
                        }
                        if (saved) {
                            sendText(output, "200 OK", "OK")
                        } else {
                            sendText(output, "400 Bad Request", "Invalid JPEG")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // A broken connection must not stop the server.
            log("Connection failed: ${e.message}")
        }
    }

    /**
     * Returns the request, or null after sending an error response. The
     * checks and status codes match mac-receiver/Sources/HTTPServer.swift.
     */
    private fun parseHeaders(text: String, output: OutputStream): ParsedRequest? {
        val lines = text.split("\r\n")
        if (lines.isEmpty()) {
            sendText(output, "400 Bad Request", "")
            return null
        }

        val parts = lines[0].split(" ").filter { it.isNotEmpty() }
        if (parts.size < 2) {
            sendText(output, "400 Bad Request", "")
            return null
        }

        val method = parts[0]
        val target = parts[1]
        val path = target.substringBefore('?')

        if (method != "POST") {
            sendResponse(
                output,
                "405 Method Not Allowed",
                extraHeaders = mapOf("Allow" to "POST")
            )
            return null
        }

        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon < 0) continue
            val name = lines[i].substring(0, colon).trim().lowercase()
            val value = lines[i].substring(colon + 1).trim()
            headers[name] = value
        }

        val route = when (path) {
            "/upload" -> Route.UPLOAD
            "/select" -> Route.SELECT
            "/pair" -> Route.PAIR
            else -> {
                sendText(output, "404 Not Found", "")
                return null
            }
        }

        val lengthText = headers["content-length"]
        val length = lengthText?.toIntOrNull()
        if (length == null || length < 0) {
            sendText(output, "411 Length Required", "Content-Length is required")
            return null
        }
        if (length > SnapBridgeProtocol.MAX_UPLOAD_BYTES) {
            sendText(output, "413 Payload Too Large", "Image is too large")
            return null
        }
        if (route == Route.UPLOAD) {
            val contentType = headers["content-type"]
            if (contentType != null && !contentType.lowercase().startsWith("image/jpeg")) {
                sendText(output, "415 Unsupported Media Type", "Use image/jpeg")
                return null
            }
        }

        return ParsedRequest(
            route = route,
            contentLength = length,
            expectContinue = headers["expect"]?.lowercase() == "100-continue",
            deviceId = headers["x-snapbridge-device-id"].orEmpty().trim(),
            deviceName = SnapBridgeProtocol.decodeName(headers["x-snapbridge-device-name"].orEmpty()),
            token = headers["x-snapbridge-token"].orEmpty().trim(),
            pairCode = headers["x-snapbridge-pair-code"].orEmpty().trim()
        )
    }

    private fun sendText(output: OutputStream, status: String, body: String) {
        sendResponse(output, status, if (body.isNotEmpty()) "text/plain" else null, body)
    }

    private fun sendResponse(
        output: OutputStream,
        status: String,
        contentType: String? = null,
        body: String = "",
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = sortedMapOf<String, String>()
        headers.putAll(extraHeaders)
        headers["Content-Length"] = bodyBytes.size.toString()
        headers["Connection"] = "close"
        headers["Cache-Control"] = "no-store"
        if (contentType != null) headers["Content-Type"] = contentType

        val head = StringBuilder("HTTP/1.1 ").append(status).append("\r\n")
        for ((key, value) in headers) {
            head.append(key).append(": ").append(value).append("\r\n")
        }
        head.append("\r\n")
        output.write(head.toString().toByteArray(Charsets.UTF_8))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private fun findHeaderEnd(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == 13.toByte() && data[i + 1] == 10.toByte() &&
                data[i + 2] == 13.toByte() && data[i + 3] == 10.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private companion object {
        const val MAX_HEADER_BYTES = 64 * 1024
    }
}

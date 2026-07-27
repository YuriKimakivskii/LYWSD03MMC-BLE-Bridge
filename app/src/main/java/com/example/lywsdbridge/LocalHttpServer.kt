package com.example.lywsdbridge

import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LocalHttpServer(
    private val port: Int = AppConfig.HTTP_PORT,
) {
    private val running = AtomicBoolean(false)
    private val requestCounter = AtomicInteger(0)
    private val lastClient = AtomicReference<String?>(null)
    private val lastRequestAt = AtomicReference<String?>(null)
    private val lastHttpError = AtomicReference<String?>(null)

    private val workerPool: ExecutorService = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "lywsd-http-worker").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, throwable ->
                recordHttpError("HTTP worker: ${throwable.message ?: throwable.javaClass.simpleName}")
            }
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread({
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(
                        InetSocketAddress(InetAddress.getByName("0.0.0.0"), port),
                        32,
                    )
                }
                serverSocket = socket
                SensorState.setStatus("HTTP API запущено; пошук датчика")

                while (running.get()) {
                    try {
                        val client = socket.accept()
                        try {
                            workerPool.execute {
                                handleClientSafely(client)
                            }
                        } catch (_: RejectedExecutionException) {
                            runCatching { client.close() }
                        }
                    } catch (error: SocketException) {
                        if (running.get()) {
                            recordHttpError("Accept: ${error.message ?: "SocketException"}")
                        }
                    } catch (error: Exception) {
                        if (running.get()) {
                            recordHttpError("Accept: ${error.message ?: error.javaClass.simpleName}")
                        }
                    }
                }
            } catch (error: Exception) {
                running.set(false)
                recordHttpError("Не вдалося запустити HTTP API: ${error.message ?: error.javaClass.simpleName}")
                SensorState.setStatus("Не вдалося запустити HTTP API", error.message)
            } finally {
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }, "lywsd-http-accept").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, throwable ->
                running.set(false)
                recordHttpError("HTTP accept thread: ${throwable.message ?: throwable.javaClass.simpleName}")
            }
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool.shutdownNow()
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun handleClientSafely(client: Socket) {
        try {
            handleClient(client)
        } catch (_: SocketTimeoutException) {
            // Клієнт відкрив сокет, але не завершив HTTP-запит. Це не є помилкою BLE-сервісу.
        } catch (_: SocketException) {
            // Клієнт міг закрити з'єднання до завершення відповіді (reset/broken pipe).
        } catch (error: Exception) {
            recordHttpError("Request: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = 5_000
        socket.tcpNoDelay = true
        socket.keepAlive = false

        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readAsciiLine(input, MAX_REQUEST_LINE_BYTES) ?: return
        if (requestLine.isBlank()) return

        val parts = requestLine.trim().split(Regex("\\s+"), limit = 3)
        val method = parts.getOrNull(0)?.uppercase(Locale.US).orEmpty()
        val rawPath = parts.getOrNull(1).orEmpty()
        val path = rawPath.substringBefore('?')

        // Зчитуємо заголовки з обмеженнями, щоб один клієнт не міг утримувати потік безкінечно.
        var totalHeaderBytes = 0
        while (true) {
            val line = readAsciiLine(input, MAX_HEADER_LINE_BYTES) ?: break
            totalHeaderBytes += line.length + 2
            if (totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                writeResponse(
                    socket = socket,
                    response = jsonResponse(
                        status = 431,
                        body = JSONObject().put("ok", false).put("error", "Request Header Fields Too Large"),
                    ),
                    includeBody = method != "HEAD",
                )
                return
            }
            if (line.isEmpty()) break
        }

        requestCounter.incrementAndGet()
        lastClient.set(socket.inetAddress?.hostAddress)
        lastRequestAt.set(Instant.now().toString())

        val response = route(method, path)
        writeResponse(
            socket = socket,
            response = response,
            includeBody = method != "HEAD",
        )
    }

    private fun route(method: String, path: String): HttpResponse {
        if (method == "OPTIONS") {
            return HttpResponse(
                status = 204,
                body = ByteArray(0),
                contentType = "application/json; charset=utf-8",
            )
        }

        if (method != "GET" && method != "HEAD") {
            return jsonResponse(
                status = 405,
                body = JSONObject().put("ok", false).put("error", "Method Not Allowed"),
            )
        }

        return when (path) {
            "/", "/api/latest", "/api/status" -> jsonResponse(
                status = 200,
                body = SensorState.snapshot().toJson(),
            )

            "/api/health" -> jsonResponse(
                status = 200,
                body = JSONObject()
                    .put("ok", true)
                    .put("service_running", SensorState.snapshot().serviceRunning)
                    .put("port", port)
                    .put("bind", "0.0.0.0")
                    .put("lan_url", NetworkUtils.latestApiUrl())
                    .put("requests", requestCounter.get())
                    .putNullable("last_client", lastClient.get())
                    .putNullable("last_request_at", lastRequestAt.get())
                    .putNullable("last_http_error", lastHttpError.get()),
            )

            else -> jsonResponse(
                status = 404,
                body = JSONObject().put("ok", false).put("error", "Not Found"),
            )
        }
    }

    private fun writeResponse(
        socket: Socket,
        response: HttpResponse,
        includeBody: Boolean,
    ) {
        val output = BufferedOutputStream(socket.getOutputStream())
        val headers = buildString {
            append("HTTP/1.1 ${response.status} ${statusText(response.status)}\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            append("Content-Length: ${response.body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)

        output.write(headers)
        if (includeBody && response.body.isNotEmpty()) {
            output.write(response.body)
        }
        output.flush()
    }

    private fun readAsciiLine(input: BufferedInputStream, maxBytes: Int): String? {
        val buffer = ByteArrayOutputStream(minOf(maxBytes, 256))
        while (buffer.size() < maxBytes) {
            val value = input.read()
            if (value == -1) {
                return if (buffer.size() == 0) null else buffer.toString(StandardCharsets.US_ASCII.name())
            }
            if (value == '\n'.code) {
                break
            }
            if (value != '\r'.code) {
                buffer.write(value)
            }
        }

        if (buffer.size() >= maxBytes) {
            throw IllegalArgumentException("HTTP line exceeds $maxBytes bytes")
        }

        return buffer.toString(StandardCharsets.US_ASCII.name())
    }

    private fun jsonResponse(status: Int, body: JSONObject): HttpResponse = HttpResponse(
        status = status,
        body = body.toString().toByteArray(StandardCharsets.UTF_8),
        contentType = "application/json; charset=utf-8",
    )

    private fun recordHttpError(message: String) {
        lastHttpError.set(message)
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        431 -> "Request Header Fields Too Large"
        else -> "Error"
    }

    private data class HttpResponse(
        val status: Int,
        val body: ByteArray,
        val contentType: String,
    )

    private companion object {
        const val MAX_REQUEST_LINE_BYTES = 4_096
        const val MAX_HEADER_LINE_BYTES = 8_192
        const val MAX_TOTAL_HEADER_BYTES = 32_768
    }
}

private fun JSONObject.putNullable(key: String, value: Any?): JSONObject {
    if (value == null) put(key, JSONObject.NULL) else put(key, value)
    return this
}

package com.example.lywsdbridge

import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalHttpServer(
    private val port: Int = AppConfig.HTTP_PORT,
) {
    private val running = AtomicBoolean(false)
    private val workerPool: ExecutorService = Executors.newCachedThreadPool()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acceptThread = Thread({
            try {
                val socket = ServerSocket(port, 16, InetAddress.getByName("0.0.0.0"))
                serverSocket = socket
                SensorState.setStatus("HTTP API запущено; пошук датчика")

                while (running.get()) {
                    try {
                        val client = socket.accept()
                        workerPool.execute { handleClient(client) }
                    } catch (error: Exception) {
                        if (running.get()) {
                            SensorState.setStatus("Помилка HTTP API", error.message)
                        }
                    }
                }
            } catch (error: Exception) {
                running.set(false)
                SensorState.setStatus("Не вдалося запустити HTTP API", error.message)
            }
        }, "lywsd-http-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        workerPool.shutdownNow()
        acceptThread?.interrupt()
        serverSocket = null
        acceptThread = null
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 3_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine().orEmpty()
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val rawPath = parts.getOrNull(1).orEmpty()
            val path = rawPath.substringBefore('?')

            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val response = when {
                method != "GET" -> HttpResponse(
                    405,
                    JSONObject().put("ok", false).put("error", "Method Not Allowed").toString(),
                )

                path == "/" || path == "/api/latest" || path == "/api/status" -> HttpResponse(
                    200,
                    SensorState.snapshot().toJson().toString(),
                )

                path == "/api/health" -> HttpResponse(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("service_running", SensorState.snapshot().serviceRunning)
                        .put("port", port)
                        .put("bind", "0.0.0.0")
                        .put("lan_url", NetworkUtils.latestApiUrl())
                        .toString(),
                )

                else -> HttpResponse(
                    404,
                    JSONObject().put("ok", false).put("error", "Not Found").toString(),
                )
            }

            writeResponse(socket, response)
        }
    }

    private fun writeResponse(socket: Socket, response: HttpResponse) {
        val bytes = response.body.toByteArray(StandardCharsets.UTF_8)
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
        writer.write("HTTP/1.1 ${response.status} ${statusText(response.status)}\r\n")
        writer.write("Content-Type: application/json; charset=utf-8\r\n")
        writer.write("Content-Length: ${bytes.size}\r\n")
        writer.write("Cache-Control: no-store\r\n")
        writer.write("Access-Control-Allow-Origin: *\r\n")
        writer.write("Connection: close\r\n")
        writer.write("\r\n")
        writer.flush()
        socket.getOutputStream().write(bytes)
        socket.getOutputStream().flush()
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        else -> "Error"
    }

    private data class HttpResponse(
        val status: Int,
        val body: String,
    )
}

package com.shofast.app.testutil

import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

data class LoopbackHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
)

data class LoopbackHttpResponse(
    val statusCode: Int,
    val reason: String = "OK",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
)

/**
 * Minimal loopback TCP HTTP/1.1 test server built purely on `java.net.ServerSocket`
 * so Android unit tests can verify real OkHttp wire headers and redirect handling
 * without extra dependencies or JDK internal `com.sun.*` modules.
 */
class LoopbackTestHttpServer(
    private val handler: (LoopbackHttpRequest) -> LoopbackHttpResponse,
) : Closeable {

    private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "shofast-loopback-test-http").apply { isDaemon = true }
    }

    @Volatile
    private var running = true

    val port: Int
        get() = serverSocket.localPort

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    init {
        executor.execute {
            while (running) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                }
                executor.execute {
                    socket.use { client ->
                        client.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        val method = parts.getOrElse(0) { "GET" }
                        val rawTarget = parts.getOrElse(1) { "/" }
                        val path = rawTarget.substringBefore('?')
                        val headers = linkedMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                headers[line.substring(0, colon).trim().lowercase()] =
                                    line.substring(colon + 1).trim()
                            }
                        }

                        val res = handler(LoopbackHttpRequest(method, path, headers))
                        val out = client.getOutputStream()
                        val headerBlock = buildString {
                            append("HTTP/1.1 ${res.statusCode} ${res.reason}\r\n")
                            append("Content-Length: ${res.body.size}\r\n")
                            append("Connection: close\r\n")
                            res.headers.forEach { (k, v) ->
                                append("$k: $v\r\n")
                            }
                            append("\r\n")
                        }
                        out.write(headerBlock.toByteArray(StandardCharsets.US_ASCII))
                        if (res.body.isNotEmpty()) {
                            out.write(res.body)
                        }
                        out.flush()
                    }
                }
            }
        }
    }

    override fun close() {
        running = false
        runCatching { serverSocket.close() }
        executor.shutdownNow()
    }
}

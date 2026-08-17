package com.eycontrol.service

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * A deliberately tiny, dependency-free HTTP/1.1 server.
 *
 * SECURITY: the ServerSocket is constructed with an explicit loopback
 * InetAddress (127.0.0.1). It is not reachable from any other device on
 * the network, from Wi-Fi, or from cellular -- only from processes running
 * on this same phone (e.g. Termux). This is intentional and must not be
 * changed to 0.0.0.0 or any real interface address.
 */
class LocalHttpServer(
    private val port: Int,
    private val handler: RequestHandler
) {
    interface RequestHandler {
        // Returns Triple(statusCode, contentType, bodyBytes)
        fun handle(method: String, path: String, query: Map<String, String>, body: String): Response
    }

    data class Response(val status: Int, val contentType: String, val bytes: ByteArray)

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        Thread {
            try {
                // Loopback-only bind -- see class doc.
                val loopback = InetAddress.getByName("127.0.0.1")
                serverSocket = ServerSocket(port, 50, loopback)
                Log.i(TAG, "Local control server listening on 127.0.0.1:$port")
                while (running) {
                    val client = try {
                        serverSocket?.accept()
                    } catch (e: Exception) {
                        null
                    } ?: continue
                    pool.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Server failed to start: ${e.message}")
            }
        }.start()
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    fun isRunning(): Boolean = running && serverSocket?.isBound == true

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 10_000
                val input = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val requestLine = input.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val fullPath = parts[1]

                var contentLength = 0
                var line: String?
                while (true) {
                    line = input.readLine()
                    if (line.isNullOrEmpty()) break
                    val lower = line.lowercase()
                    if (lower.startsWith("content-length:")) {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                }

                var body = ""
                if (contentLength > 0) {
                    val buf = CharArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n == -1) break
                        read += n
                    }
                    body = String(buf, 0, read)
                }

                val (path, query) = parsePathAndQuery(fullPath)
                val response = try {
                    handler.handle(method, path, query, body)
                } catch (e: Exception) {
                    val msg = "{\"error\":\"${(e.message ?: "internal error").replace("\"", "'")}\"}"
                    Response(500, "application/json", msg.toByteArray(Charsets.UTF_8))
                }

                writeResponse(sock.getOutputStream(), response)
            } catch (e: Exception) {
                Log.w(TAG, "Client handling error: ${e.message}")
            }
        }
    }

    private fun parsePathAndQuery(fullPath: String): Pair<String, Map<String, String>> {
        val qIndex = fullPath.indexOf('?')
        if (qIndex == -1) return fullPath to emptyMap()
        val path = fullPath.substring(0, qIndex)
        val queryString = fullPath.substring(qIndex + 1)
        val map = mutableMapOf<String, String>()
        for (pair in queryString.split("&")) {
            if (pair.isBlank()) continue
            val kv = pair.split("=", limit = 2)
            val k = java.net.URLDecoder.decode(kv[0], "UTF-8")
            val v = if (kv.size > 1) java.net.URLDecoder.decode(kv[1], "UTF-8") else ""
            map[k] = v
        }
        return path to map
    }

    private fun writeResponse(out: OutputStream, response: Response) {
        val statusText = when (response.status) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Unknown"
        }
        val header = buildString {
            append("HTTP/1.1 ${response.status} $statusText\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            append("Content-Length: ${response.bytes.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(response.bytes)
        out.flush()
    }

    companion object {
        private const val TAG = "EyLocalHttpServer"
    }
}

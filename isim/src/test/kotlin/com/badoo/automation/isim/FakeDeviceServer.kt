package com.badoo.automation.isim

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** In-process stand-in for device-server: canned responses keyed by "METHOD /path", records every request. */
class FakeDeviceServer : AutoCloseable {
    data class Request(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: String)
    data class Response(val status: Int, val body: ByteArray, val contentType: String, val headers: Map<String, String>)

    val requests = CopyOnWriteArrayList<Request>()
    private val routes = mutableMapOf<String, ArrayDeque<Response>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val url: URI get() = URI("http://127.0.0.1:${server.address.port}")

    init {
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            val headers = exchange.requestHeaders.entries.associate { (k, v) -> k.lowercase() to v.joinToString(",") }
            val path = exchange.requestURI.rawPath
            requests += Request(exchange.requestMethod, path, exchange.requestURI.rawQuery, headers, body)
            val response = next("${exchange.requestMethod} $path")
            if (response == null) {
                exchange.sendResponseHeaders(404, -1)
            } else {
                exchange.responseHeaders.add("Content-Type", response.contentType)
                response.headers.forEach { (k, v) -> exchange.responseHeaders.add(k, v) }
                exchange.sendResponseHeaders(response.status, if (response.body.isEmpty()) -1 else response.body.size.toLong())
                if (response.body.isNotEmpty()) exchange.responseBody.use { it.write(response.body) }
            }
            exchange.close()
        }
        server.start()
    }

    /** Responses queue per route; the last one repeats. */
    fun on(route: String, status: Int = 200, json: String = "{}", headers: Map<String, String> = emptyMap()) =
        on(route, Response(status, json.toByteArray(), "application/json", headers))

    fun onText(route: String, text: String) = on(route, Response(200, text.toByteArray(), "text/plain", emptyMap()))

    fun onBytes(route: String, bytes: ByteArray, contentType: String, headers: Map<String, String> = emptyMap()) =
        on(route, Response(200, bytes, contentType, headers))

    fun onError(route: String, status: Int, code: String?, message: String = "failed", details: String? = null,
                headers: Map<String, String> = emptyMap()) {
        val codeJson = code?.let { ""","code":"$it"""" } ?: ""
        val detailsJson = details?.let { ""","details":$it""" } ?: ""
        on(route, status, """{"error":{"type":"X","message":"$message","stackTrace":[]$codeJson$detailsJson}}""", headers)
    }

    fun requestsTo(route: String): List<Request> = requests.filter { "${it.method} ${it.path}" == route }

    private fun on(route: String, response: Response) {
        routes.getOrPut(route) { ArrayDeque() }.addLast(response)
    }

    @Synchronized
    private fun next(route: String): Response? {
        val queue = routes[route] ?: return null
        return if (queue.size > 1) queue.removeFirst() else queue.first()
    }

    override fun close() = server.stop(0)
}

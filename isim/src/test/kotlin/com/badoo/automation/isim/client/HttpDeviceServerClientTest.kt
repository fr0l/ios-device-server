package com.badoo.automation.isim.client

import com.badoo.automation.isim.FakeDeviceServer
import com.badoo.automation.isim.config.Config
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpDeviceServerClientTest {
    private val server = FakeDeviceServer()
    private val warnings = mutableListOf<String>()
    private val client = HttpDeviceServerClient(Config(server.url, "secret-token"), warn = { warnings += it })

    @AfterTest
    fun tearDown() = server.close()

    @Test
    fun `sends bearer token and JSON body`() {
        server.on("POST /devices", json = """{"ref":"lease-1","state":"CREATED"}""")

        val lease = client.createLease(buildJsonObject { put("model", "iPhone SE") })

        assertEquals("lease-1", lease["ref"]?.jsonPrimitive?.content)
        val request = server.requestsTo("POST /devices").single()
        assertEquals("Bearer secret-token", request.headers["authorization"])
        assertEquals("application/json", request.headers["content-type"])
        assertEquals("""{"model":"iPhone SE"}""", request.body)
    }

    @Test
    fun `omits authorization without a token`() {
        server.on("GET /pool", json = "{}")

        HttpDeviceServerClient(Config(server.url, null)).poolStatus()

        assertNull(server.requests.single().headers["authorization"])
    }

    @Test
    fun `maps the typed error code and details`() {
        server.onError("POST /devices/lease-1/ui/tap", 404, "selector_not_found", "no match",
            details = """{"candidates":["Button 'Save' id=save"]}""")

        val error = assertFailsWith<ApiException> { client.ui("lease-1", UiAction.TAP, buildJsonObject { put("label", "Sav") }) }

        assertEquals("selector_not_found", error.code)
        assertEquals("no match", error.message)
        assertEquals("[\"Button 'Save' id=save\"]", error.details?.get("candidates").toString())
    }

    @Test
    fun `404 without an error body means the server lacks the endpoint`() {
        val error = assertFailsWith<ApiException> { client.screenshot("lease-1", "jpeg", "scaled") }

        assertEquals("endpoint_unavailable", error.code)
        assertTrue(error.message.contains("/devices/lease-1/screenshot"))
    }

    @Test
    fun `falls back to status-based codes for legacy errors`() {
        server.onError("GET /devices/gone", 410, code = null)
        server.onError("GET /devices/missing", 404, code = null)
        server.onError("GET /pool", 401, code = null)

        assertEquals("lease_expired", assertFailsWith<ApiException> { client.getLease("gone") }.code)
        assertEquals("not_found", assertFailsWith<ApiException> { client.getLease("missing") }.code)
        assertEquals("unauthorized", assertFailsWith<ApiException> { client.poolStatus() }.code)
    }

    @Test
    fun `pool not ready carries retry after`() {
        server.onError("POST /devices", 503, "pool_not_ready", headers = mapOf("Retry-After" to "7"))

        val error = assertFailsWith<ApiException> { client.createLease(buildJsonObject { }) }

        assertEquals("pool_not_ready", error.code)
        assertEquals(7L, error.retryAfterSeconds)
    }

    @Test
    fun `screenshot returns bytes, type and artifact url`() {
        val png = byteArrayOf(1, 2, 3)
        server.onBytes("GET /devices/lease-1/screenshot", png, "image/jpeg", mapOf("X-Artifact-Url" to "http://h/a/1.jpg"))

        val shot = client.screenshot("lease-1", "jpeg", "scaled")

        assertContentEquals(png, shot.bytes)
        assertEquals("image/jpeg", shot.mimeType)
        assertEquals("http://h/a/1.jpg", shot.artifactUrl)
        assertEquals("format=jpeg&size=scaled", server.requests.single().query)
    }

    @Test
    fun `encodes path segments and query values`() {
        server.on("DELETE /devices/lease-1/apps/com.example.app%20x", json = """{"ok":true}""")
        server.onText("GET /devices/lease-1/app_log", "line")

        client.uninstallApp("lease-1", "com.example.app x")
        client.appLog("lease-1", mapOf("bundle_id" to "com.example.app", "since" to "10m"))

        assertEquals("bundle_id=com.example.app&since=10m", server.requestsTo("GET /devices/lease-1/app_log").single().query)
    }

    @Test
    fun `deleteLease accepts an empty body`() {
        server.on("DELETE /devices/lease-1", json = "")

        client.deleteLease("lease-1")
    }

    @Test
    fun `download sends the token only to the configured origin`() {
        server.onBytes("GET /devices/lease-1/artifacts/rec.mp4", byteArrayOf(9, 9), "video/mp4")
        val target = Files.createTempDirectory("dl").resolve("rec.mp4")

        val size = client.download("/devices/lease-1/artifacts/rec.mp4", target)

        assertEquals(2L, size)
        assertContentEquals(byteArrayOf(9, 9), target.readBytes())
        assertEquals("Bearer secret-token", server.requests.single().headers["authorization"])

        FakeDeviceServer().use { other ->
            other.onBytes("GET /file.mp4", byteArrayOf(1), "video/mp4")
            client.download(other.url.resolve("/file.mp4").toString(), target)
            assertNull(other.requests.single().headers["authorization"])
        }
    }

    @Test
    fun `warns once when the server speaks another contract version`() {
        server.on("GET /pool", json = "{}", headers = mapOf("X-Agent-Api-Version" to "2"))

        client.poolStatus()
        client.poolStatus()

        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("2"))
    }

    @Test
    fun `keeps a base path prefix`() {
        server.on("GET /hub/pool", json = """{"ready":1}""")

        val status = HttpDeviceServerClient(Config(URI("${server.url}/hub/"), null)).poolStatus()

        assertEquals(JsonPrimitive(1), status["ready"])
    }
}

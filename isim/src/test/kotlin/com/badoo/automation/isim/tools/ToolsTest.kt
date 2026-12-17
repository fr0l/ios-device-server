package com.badoo.automation.isim.tools

import com.badoo.automation.isim.FakeDeviceServer
import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.client.HttpDeviceServerClient
import com.badoo.automation.isim.config.Config
import com.badoo.automation.isim.config.LocalState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolsTest {
    private val server = FakeDeviceServer()
    private val dir = Files.createTempDirectory("isim-tools")
    private val state = LocalState(dir.resolve("state.json"), "/work")
    private val sleeps = mutableListOf<Long>()
    private var now = 0L
    private val context = ToolContext(
        { HttpDeviceServerClient(Config(server.url, "t")) }, state, dir,
        sleep = { sleeps += it; now += it }, nowMillis = { now },
    )

    @AfterTest
    fun tearDown() = server.close()

    @Test
    fun `create takes model and os from the pool and remembers the lease`() {
        server.on("GET /pool", json = POOL)
        server.on("POST /devices", json = lease("lease-1", "CREATED"))

        val result = run("simulator_create")

        assertEquals("""{"id":"lease-1","state":"created","model":"iPhone SE (3rd generation)","os":"iOS 26.5"}""", result.toString())
        assertEquals(
            """{"model":"iPhone SE (3rd generation)","os":"iOS 26.5","use_wda":true,"simulator_clone":true}""",
            server.requestsTo("POST /devices").single().body,
        )
        assertEquals("lease-1", state.lastLease())
    }

    @Test
    fun `create retries while the pool is not ready, honouring Retry-After`() {
        server.on("GET /pool", json = POOL)
        server.onError("POST /devices", 503, "pool_not_ready", headers = mapOf("Retry-After" to "3"))
        server.on("POST /devices", json = lease("lease-1", "CREATED"))

        run("simulator_create")

        assertEquals(listOf(3000L), sleeps)
        assertEquals(2, server.requestsTo("POST /devices").size)
    }

    @Test
    fun `create gives up on pool_not_ready after a minute`() {
        server.on("GET /pool", json = POOL)
        server.onError("POST /devices", 503, "pool_not_ready", headers = mapOf("Retry-After" to "10"))

        val error = assertFailsWith<ApiException> { run("simulator_create") }

        assertEquals("pool_not_ready", error.code)
        assertTrue(now <= 60_000)
    }

    @Test
    fun `create polls until the simulator is created`() {
        server.on("GET /pool", json = """{"state":"on_demand","spec":null}""")
        server.on("POST /devices", json = lease("lease-1", "CREATING"))
        server.on("GET /devices/lease-1", json = lease("lease-1", "CREATING"))
        server.on("GET /devices/lease-1", json = lease("lease-1", "CREATED"))

        val result = run("simulator_create", """{"model":"iPhone 17","os":"iOS 26.5"}""")

        assertEquals("created", (result as JsonObject).str("state"))
        assertEquals(listOf(2000L), sleeps)
    }

    @Test
    fun `create with a TeamCity build installs and launches in one call`() {
        server.on("GET /pool", json = POOL)
        server.on("POST /devices", json = lease("lease-1", "CREATED", extra = ""","app":{"bundle_id":"com.example.app"}"""))

        val result = run("simulator_create", """{"build_id":33012345,"launch":true,"env":{"API":"staging"}}""")

        val body = Json.parseToJsonElement(server.requestsTo("POST /devices").single().body).jsonObject
        assertEquals("""{"teamcity_build_id":33012345}""", body["app"].toString())
        assertEquals("""{"env":{"API":"staging"}}""", body["launch"].toString())
        assertEquals("""{"bundle_id":"com.example.app"}""", (result as JsonObject)["app"].toString())
    }

    @Test
    fun `create rejects build_id together with url`() {
        server.on("GET /pool", json = POOL)

        val error = assertFailsWith<ApiException> { run("simulator_create", """{"build_id":1,"url":"https://example.com/a.zip"}""") }

        assertEquals("invalid_argument", error.code)
    }

    @Test
    fun `install with a local archive uploads it once, then installs by sha256`() {
        val archive = dir.resolve("App.zip").also { Files.write(it, "zip-bytes".toByteArray()) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest("zip-bytes".toByteArray())
            .joinToString("") { "%02x".format(it) }
        server.onError("GET /artifacts/apps/$sha", 404, "artifact_not_found")
        server.on("GET /artifacts/apps/$sha", json = """{"sha256":"$sha","bundle_id":"com.example.app"}""")
        server.on("PUT /artifacts/apps/$sha", json = """{"sha256":"$sha","bundle_id":"com.example.app"}""")
        server.on("POST /devices/lease-1/apps/install", json = """{"sha256":"$sha","bundle_id":"com.example.app"}""")

        run("app_install", """{"id":"lease-1","app":"$archive"}""")
        val second = run("app_upload", """{"path":"$archive"}""") as JsonObject

        assertEquals("zip-bytes", server.requestsTo("PUT /artifacts/apps/$sha").single().body)
        assertEquals("""{"sha256":"$sha"}""", server.requestsTo("POST /devices/lease-1/apps/install").single().body)
        assertEquals("false", second["uploaded"].toString())
    }

    @Test
    fun `app and build_id together are rejected before any upload`() {
        val error = assertFailsWith<ApiException> { run("app_install", """{"id":"lease-1","app":"/nope.zip","build_id":1}""") }

        assertEquals("invalid_argument", error.code)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `delete treats an expired lease as success and forgets it`() {
        state.rememberLease("lease-1")
        server.onError("DELETE /devices/lease-1", 410, "lease_expired")

        val result = run("simulator_delete")

        assertEquals("""{"id":"lease-1","ok":true,"already_gone":true}""", result.toString())
        assertNull(state.lastLease())
    }

    @Test
    fun `delete treats an unknown lease as already gone`() {
        state.rememberLease("lease-1")
        server.onError("DELETE /devices/lease-1", 404, "not_found")

        val result = run("simulator_delete")

        assertEquals("""{"id":"lease-1","ok":true,"already_gone":true}""", result.toString())
        assertNull(state.lastLease())
    }

    @Test
    fun `Retry-After 0 still waits a second`() {
        server.on("GET /pool", json = POOL)
        server.onError("POST /devices", 503, "pool_not_ready", headers = mapOf("Retry-After" to "0"))
        server.on("POST /devices", json = lease("lease-1", "CREATED"))

        run("simulator_create")

        assertEquals(listOf(1000L), sleeps)
    }

    @Test
    fun `local failures keep the typed error contract`() {
        val missing = assertFailsWith<ApiException> { run("perform", """{"id":"lease-1","file":"${dir.resolve("nope.json")}"}""") }
        assertEquals("io_error", missing.code)

        val bad = dir.resolve("bad.json").also { Files.writeString(it, "{not json") }
        val invalid = assertFailsWith<ApiException> { run("perform", """{"id":"lease-1","file":"$bad"}""") }
        assertEquals("invalid_argument", invalid.code)
    }

    @Test
    fun `lease tools need an id or a remembered lease`() {
        val error = assertFailsWith<ApiException> { run("app_list") }

        assertEquals("no_simulator", error.code)
    }

    @Test
    fun `ax_tap sends the selector and reports the lease id`() {
        server.on("POST /devices/lease-9/ui/tap", json = """{"ok":true,"x":10,"y":20}""")

        val result = run("ax_tap", """{"id":"lease-9","label":"Save","scroll_search":true}""")

        assertEquals("""{"label":"Save","scroll_search":true}""", server.requests.single().body)
        assertEquals("""{"id":"lease-9","ok":true,"x":10,"y":20}""", result.toString())
    }

    @Test
    fun `ax_tap without a selector is rejected locally`() {
        val error = assertFailsWith<ApiException> { run("ax_tap", """{"id":"lease-9","index":2}""") }

        assertEquals("invalid_argument", error.code)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `ax_tree returns compact text with agent-sized defaults`() {
        server.onText("GET /devices/lease-9/ui/tree", "Button 'Save' id=save (16,600 343x50)")

        val result = ToolCatalog.byName("ax_tree")!!.run(context, Args(Json.parseToJsonElement("""{"id":"lease-9","match":"sav"}""").jsonObject))

        assertEquals(ToolResult.Text("Button 'Save' id=save (16,600 343x50)"), result)
        assertEquals("format=compact&visible_only=true&max_nodes=300&match=sav", server.requests.single().query)
    }

    @Test
    fun `screenshot returns the image and saves it when a path is given`() {
        server.onBytes("GET /devices/lease-9/screenshot", byteArrayOf(7, 7), "image/jpeg")
        val path = dir.resolve("shots/a.jpg")

        val result = ToolCatalog.byName("screenshot")!!.run(context, args("""{"id":"lease-9","path":"$path"}"""))

        assertIs<ToolResult.Image>(result)
        assertEquals("image/jpeg", result.mimeType)
        assertContentEquals(byteArrayOf(7, 7), path.readBytes())
        assertEquals(path.toString(), result.meta.str("path"))
    }

    @Test
    fun `record_stop uses the last recording and downloads the video`() {
        server.on("POST /devices/lease-9/recordings", json = """{"recording_id":"rec-1"}""")
        server.on("POST /devices/lease-9/recordings/rec-1/stop", json = """{"recording_id":"rec-1","url":"/devices/lease-9/artifacts/rec-1.mp4"}""")
        server.onBytes("GET /devices/lease-9/artifacts/rec-1.mp4", byteArrayOf(5), "video/mp4")
        val output = dir.resolve("rec.mp4")

        run("record_start", """{"id":"lease-9"}""")
        val result = run("record_stop", """{"id":"lease-9","output":"$output"}""")

        assertTrue(output.exists())
        assertEquals(output.toString(), (result as JsonObject).str("path"))
    }

    @Test
    fun `crash_logs keeps only the top frames`() {
        server.on("GET /devices/lease-9/crash_logs", json = """[{"process":"App","frames":["0 a","1 b","2 c"]}]""")

        val result = run("crash_logs", """{"id":"lease-9","max_frames":2}""")

        assertEquals("""[{"process":"App","frames":["0 a","1 b"]}]""", result.toString())
    }

    @Test
    fun `feedback is kept locally while the server lacks the endpoint`() {
        val result = run("submit_feedback", """{"what":"ax_tap timed out","kind":"broken","impact":"blocked"}""")

        assertEquals("local", (result as JsonObject).str("stored"))
        assertTrue(dir.resolve("feedback.jsonl").readText().contains("ax_tap timed out"))
    }

    @Test
    fun `tool names and CLI commands are unique`() {
        val tools = ToolCatalog.all
        assertEquals(tools.size, tools.map { it.name }.toSet().size)
        assertEquals(tools.size, tools.map { it.command }.toSet().size)
    }

    private fun run(name: String, json: String = "{}"): kotlinx.serialization.json.JsonElement {
        val result = ToolCatalog.byName(name)!!.run(context, args(json))
        return assertIs<ToolResult.Json>(result).value
    }

    private fun args(json: String) = Args(Json.parseToJsonElement(json).jsonObject)

    private companion object {
        const val POOL = """{"mode":"pool","state":"pool","spec":{"model":"iPhone SE (3rd generation)","os":"iOS 26.5","use_wda":true},"ready":2}"""

        fun lease(ref: String, state: String, extra: String = "") =
            """{"ref":"$ref","state":"$state","wda_endpoint":"http://h:1/","info":{"udid":"U","model":"iPhone SE (3rd generation)","os":"iOS 26.5","name":"n"}$extra}"""
    }
}

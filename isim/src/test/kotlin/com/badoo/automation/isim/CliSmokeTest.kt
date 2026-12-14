package com.badoo.automation.isim

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Runs `isim` (JVM, or the native binary with -PnativeSmoke) as a child process, as an agent or CI job does. */
class CliSmokeTest {
    private val server = FakeDeviceServer()
    private val home = Files.createTempDirectory("isim-smoke-home")

    @After
    fun tearDown() = server.close()

    @Test(timeout = 60_000)
    fun `create, act on the remembered lease, take a screenshot and report errors`() {
        home.resolve("config/isim").also(Files::createDirectories).resolve("config.json")
            .writeText("""{"url":"${server.url}","token":"smoke-token"}""")
        server.on("GET /pool", json = """{"mode":"pool","state":"pool","spec":{"model":"iPhone 17","os":"iOS 26.5","use_wda":true},"ready":1}""")
        server.on("POST /devices", json = """{"ref":"lease-1","state":"CREATED","info":{"udid":"U","model":"iPhone 17","os":"iOS 26.5","name":"n"}}""")
        assertEquals(0, isim("create", "--json").exitCode)

        server.on("POST /devices/lease-1/ui/tap", json = """{"ok":true,"x":10,"y":20}""")
        val tap = isim("ax", "tap", "--ax-unique-id", "save", "--json")
        assertEquals(0, tap.exitCode)
        assertEquals("""{"id":"lease-1","ok":true,"x":10,"y":20}""", tap.stdout.trim())
        assertEquals("Bearer smoke-token", server.requestsTo("POST /devices/lease-1/ui/tap").single().headers["authorization"])

        server.onBytes("GET /devices/lease-1/screenshot", byteArrayOf(1, 2, 3), "image/jpeg")
        val shot = isim("screenshot", "--json")
        assertEquals(0, shot.exitCode)
        val path = Json.parseToJsonElement(shot.stdout).jsonObject["path"]!!.jsonPrimitive.content
        assertContentEquals(byteArrayOf(1, 2, 3), Path.of(path).readBytes())

        server.onError("POST /devices/lease-1/ui/wait_for", 408, "timeout", "not found in 10 s", details = """{"waited_ms":10000}""")
        val failed = isim("ax", "wait-for", "--ax-label", "Saved", "--json")
        assertEquals(1, failed.exitCode)
        val error = Json.parseToJsonElement(failed.stdout).jsonObject["error"]!!.jsonObject
        assertEquals("timeout", error["code"]!!.jsonPrimitive.content)
        assertEquals(10000, error["details"]!!.jsonObject["waited_ms"]!!.jsonPrimitive.int)
    }

    private data class Run(val exitCode: Int, val stdout: String)

    private fun isim(vararg args: String): Run {
        val command = System.getProperty("isim.binary")?.let { listOf(it) } ?: listOfNotNull(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            System.getProperty("isim.childJvmArgs"),
            "-cp", System.getProperty("java.class.path"),
            "com.badoo.automation.isim.MainKt",
        )
        val process = ProcessBuilder(command + args).directory(home.toFile()).apply {
            environment().apply {
                clear()
                put("HOME", home.toString())
                put("XDG_STATE_HOME", home.resolve("state").toString())
                put("XDG_CONFIG_HOME", home.resolve("config").toString())
            }
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        val stdout = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "isim ${args.joinToString(" ")} did not exit" }
        return Run(process.exitValue(), stdout)
    }
}

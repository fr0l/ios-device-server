package com.badoo.automation.isim.cli

import com.badoo.automation.isim.FakeDeviceServer
import com.badoo.automation.isim.client.HttpDeviceServerClient
import com.badoo.automation.isim.config.Config
import com.badoo.automation.isim.config.LocalState
import com.badoo.automation.isim.tools.ToolCatalog
import com.badoo.automation.isim.tools.ToolContext
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliTest {
    private val server = FakeDeviceServer()
    private val dir = Files.createTempDirectory("isim-cli")
    private val state = LocalState(dir.resolve("state.json"), "/work")
    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayOutputStream()
    private val cli = Cli(
        ToolCatalog.all, "test",
        { ToolContext({ HttpDeviceServerClient(Config(server.url, "t")) }, state, dir, sleep = {}) },
        PrintStream(stdout), PrintStream(stderr), workDir = dir,
    )

    @AfterTest
    fun tearDown() = server.close()

    @Test
    fun `maps selector flags and prints one JSON value`() {
        server.on("POST /devices/lease-1/ui/tap", json = """{"ok":true,"x":1,"y":2}""")

        val code = run("ios", "ax", "tap", "--ax-unique-id", "save", "--scroll-search", "--id", "lease-1", "--json")

        assertEquals(0, code)
        assertEquals("""{"identifier":"save","scroll_search":true}""", server.requests.single().body)
        assertEquals("""{"id":"lease-1","ok":true,"x":1,"y":2}""", stdout.toString().trim())
    }

    @Test
    fun `parses positionals, points, repeatable env and negated booleans`() {
        state.rememberLease("lease-1")
        server.on("POST /devices/lease-1/ui/swipe", json = """{"ok":true}""")
        server.on("POST /devices/lease-1/apps/launch", json = """{"pid":1}""")
        server.on("POST /devices/lease-1/ui/type", json = """{"ok":true}""")

        run("swipe", "--from", "200,600", "--to", "200,200.5", "--duration=800")
        run("launch-app", "com.example.app", "--env", "A=1", "--env", "B=x=y", "--arg", "-flag")
        run("type", "hello world", "--no-require-focus")

        assertEquals("""{"from":{"x":200,"y":600},"to":{"x":200,"y":200.5},"duration_ms":800}""", server.requests[0].body)
        assertEquals("""{"bundle_id":"com.example.app","env":{"A":"1","B":"x=y"},"args":["-flag"]}""", server.requests[1].body)
        assertEquals("""{"text":"hello world","require_focus":false}""", server.requests[2].body)
    }

    @Test
    fun `global flags are read only in flag positions`() {
        server.on("POST /devices/lease-1/ui/tap", json = """{"ok":true}""")

        assertEquals(0, run("--json", "ax", "tap", "--ax-label", "--help", "--id", "lease-1"))

        assertEquals("""{"label":"--help"}""", server.requests.single().body)
        assertEquals("""{"id":"lease-1","ok":true}""", stdout.toString().trim())
    }

    @Test
    fun `negative coordinates are positionals, not flags`() {
        server.on("POST /devices/lease-1/ui/tap", json = """{"ok":true}""")

        assertEquals(0, run("tap", "-5", "10", "--id", "lease-1"))
        assertEquals("""{"x":-5,"y":10}""", server.requests.single().body)
    }

    @Test
    fun `tool errors exit 1 with a JSON error and candidates on stderr`() {
        server.onError("POST /devices/lease-1/ui/tap", 404, "selector_not_found", "no element",
            details = """{"candidates":["Button 'Save' id=save"]}""")

        val code = run("ax", "tap", "--ax-label", "Sav", "--id", "lease-1", "--json")

        assertEquals(1, code)
        assertTrue(stdout.toString().startsWith("""{"ok":false,"error":{"code":"selector_not_found""""))
        assertTrue(stderr.toString().contains("Button 'Save' id=save"))
    }

    @Test
    fun `usage errors exit 2 without calling the server`() {
        assertEquals(2, run("tap", "1"))
        assertEquals(2, run("ax", "tap", "--bogus", "x"))
        assertEquals(2, run("frobnicate"))
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun `invalid enum values are rejected`() {
        assertEquals(1, run("scroll", "sideways", "--id", "lease-1"))
        assertTrue(stderr.toString().contains("invalid_argument"))
    }

    @Test
    fun `screenshot without a path is saved in the working directory`() {
        server.onBytes("GET /devices/lease-1/screenshot", byteArrayOf(1), "image/jpeg")

        assertEquals(0, run("screenshot", "--id", "lease-1", "--json"))

        val file = dir.listDirectoryEntries("screenshot-*.jpg").single()
        assertTrue(stdout.toString().contains(file.toString()))
    }

    @Test
    fun `text results print raw lines`() {
        server.onText("GET /devices/lease-1/app_log", "line 1\nline 2")

        run("app-log", "com.example.app", "--tail", "2", "--id", "lease-1")

        assertEquals("line 1\nline 2", stdout.toString().trim())
    }

    @Test
    fun `help lists commands and tool help lists flags`() {
        assertEquals(0, run("--help"))
        assertTrue(stdout.toString().contains("ax tap"))

        stdout.reset()
        assertEquals(0, run("ax", "tap", "--help"))
        assertTrue(stdout.toString().contains("--ax-unique-id, --identifier"))
    }

    private fun run(vararg argv: String) = cli.run(argv.toList())
}

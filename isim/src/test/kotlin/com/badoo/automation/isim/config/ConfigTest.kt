package com.badoo.automation.isim.config

import com.badoo.automation.isim.client.ApiException
import java.net.URI
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConfigTest {
    private val home = Files.createTempDirectory("isim-home")

    @Test
    fun `env overrides config file`() {
        writeConfig("""{"url": "http://file.example.com:4567", "token": "file-token"}""")

        val config = Config.load(mapOf("ISIM_URL" to "http://env.example.com:4567", "ISIM_TOKEN" to "env-token"), home)

        assertEquals(URI("http://env.example.com:4567"), config.baseUrl)
        assertEquals("env-token", config.token)
    }

    @Test
    fun `reads url and token from the config file`() {
        writeConfig("""{"url": "http://file.example.com:4567", "token": "file-token"}""")

        val config = Config.load(emptyMap(), home)

        assertEquals(URI("http://file.example.com:4567"), config.baseUrl)
        assertEquals("file-token", config.token)
    }

    @Test
    fun `ISIM_CONFIG points at another file`() {
        val file = home.resolve("custom.json").apply { writeText("""{"url": "http://custom.example.com"}""") }

        val config = Config.load(mapOf("ISIM_CONFIG" to file.toString()), home)

        assertEquals(URI("http://custom.example.com"), config.baseUrl)
        assertNull(config.token)
    }

    @Test
    fun `missing url is a typed error`() {
        val error = assertFailsWith<ApiException> { Config.load(emptyMap(), home) }

        assertEquals("not_configured", error.code)
    }

    @Test
    fun `rejects a url without http scheme`() {
        val error = assertFailsWith<ApiException> { Config.load(mapOf("ISIM_URL" to "ftp://example.com"), home) }

        assertEquals("not_configured", error.code)
    }

    @Test
    fun `an overriding url to another origin does not get the file token`() {
        writeConfig("""{"url": "http://file.example.com:4567", "token": "file-token"}""")
        val warnings = mutableListOf<String>()

        val config = Config.load(emptyMap(), home, urlOverride = "https://attacker.example.net", warn = { warnings += it })

        assertEquals(URI("https://attacker.example.net"), config.baseUrl)
        assertNull(config.token)
        assertEquals(1, warnings.size)
    }

    @Test
    fun `ISIM_URL to another origin does not get the file token, but the same origin does`() {
        writeConfig("""{"url": "http://file.example.com:4567", "token": "file-token"}""")

        assertNull(Config.load(mapOf("ISIM_URL" to "http://other.example.com:4567"), home).token)
        assertEquals("file-token", Config.load(mapOf("ISIM_URL" to "http://file.example.com:4567/hub"), home).token)
    }

    @Test
    fun `env token belongs to the env url`() {
        val env = mapOf("ISIM_URL" to "http://env.example.com", "ISIM_TOKEN" to "env-token")

        assertEquals("env-token", Config.load(env, home).token)
        assertNull(Config.load(env, home, urlOverride = "http://elsewhere.example.com").token)
    }

    private fun writeConfig(json: String) {
        home.resolve(".config/isim").createDirectories().resolve("config.json").writeText(json)
    }
}

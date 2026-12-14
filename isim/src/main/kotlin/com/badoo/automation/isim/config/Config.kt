package com.badoo.automation.isim.config

import com.badoo.automation.isim.client.ApiException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** Where the device server (or hub) is and how to authenticate; never stored in the repo. */
internal data class Config(val baseUrl: URI, val token: String?) {
    override fun toString(): String = "Config(baseUrl=$baseUrl, token=${if (token == null) "none" else "***"})"

    companion object {
        /**
         * A token is bound to the URL configured next to it (env token to env URL, file token to file URL), so an
         * overriding `--url` or `ISIM_URL` pointing elsewhere never receives it.
         */
        fun load(env: Map<String, String>, home: Path, urlOverride: String? = null, warn: (String) -> Unit = {}): Config {
            val file = env["ISIM_CONFIG"]?.let(Path::of) ?: configDir(env, home).resolve("config.json")
            val fromFile = if (file.exists()) parse(file) else ConfigFile()
            val fileUrl = fromFile.url?.let(::parseUrl)
            val envUrl = env["ISIM_URL"]?.takeIf { it.isNotBlank() }?.let(::parseUrl)
            val url = urlOverride?.let(::parseUrl) ?: envUrl ?: fileUrl
                ?: throw ApiException("not_configured", "Set ISIM_URL (and ISIM_TOKEN) or write {\"url\", \"token\"} to $file")
            val envToken = env["ISIM_TOKEN"]?.takeIf { it.isNotBlank() }
            val (token, boundTo) = if (envToken != null) envToken to (envUrl ?: fileUrl) else fromFile.token to fileUrl
            if (token == null || boundTo == null || sameOrigin(url, boundTo)) return Config(url, token?.takeIf { boundTo != null })
            warn("isim: not sending the token to $url: it is configured for ${boundTo.scheme}://${boundTo.authority}")
            return Config(url, null)
        }

        fun sameOrigin(a: URI, b: URI) = a.scheme == b.scheme && a.authority == b.authority

        fun configDir(env: Map<String, String>, home: Path): Path =
            (env["XDG_CONFIG_HOME"]?.let(Path::of) ?: home.resolve(".config")).resolve("isim")

        fun stateDir(env: Map<String, String>, home: Path): Path =
            (env["XDG_STATE_HOME"]?.let(Path::of) ?: home.resolve(".local/state")).resolve("isim")

        private fun parse(file: Path): ConfigFile = try {
            json.decodeFromString(ConfigFile.serializer(), file.readText())
        } catch (e: IllegalArgumentException) {
            throw ApiException("not_configured", "Cannot read $file: ${e.message}")
        }

        private fun parseUrl(url: String): URI {
            val uri = runCatching { URI(url.trim()) }.getOrNull()
            if (uri == null || uri.scheme !in setOf("http", "https") || uri.host == null) {
                throw ApiException("not_configured", "ISIM_URL must be an http(s) URL, got '$url'")
            }
            return uri
        }

        private val json = Json { ignoreUnknownKeys = true }
    }

    @Serializable
    private data class ConfigFile(val url: String? = null, val token: String? = null)
}

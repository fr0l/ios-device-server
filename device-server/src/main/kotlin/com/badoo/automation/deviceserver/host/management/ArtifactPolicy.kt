package com.badoo.automation.deviceserver.host.management

import com.badoo.automation.deviceserver.artifacts.ArtifactsConfig
import java.net.URISyntaxException
import java.net.URL

/** The artifact URL is not allowed by the `artifacts` config, or the download broke one of its limits: HTTP 422. */
open class ArtifactRejectedException(message: String) : IllegalArgumentException(message)

class ArtifactChecksumMismatchException(message: String) : ArtifactRejectedException(message)

/** Decides which URLs app archives may be downloaded from (`artifacts` config); blocks SSRF and unknown origins. */
class ArtifactPolicy(private val config: ArtifactsConfig) {
    private val allowedHosts: List<Pair<String, Int?>>? = config.allowedHosts?.map(::parseHost)
    private val allowedPrefixes = config.allowedPathPrefixes.map { "/" + it.trim('/') + "/" }

    val maxDownloadBytes: Long get() = config.maxDownloadBytes
    val maxExtractedBytes: Long get() = config.maxExtractedBytes

    /** Applied to the requested URL and to every redirect target. */
    fun check(url: URL) {
        val scheme = url.protocol.lowercase()
        reject(scheme != "http" && scheme != "https") { "only http and https are allowed" }
        reject(url.userInfo != null) { "credentials in the URL are not allowed" }
        val host = url.host.lowercase()
        reject(host.isEmpty()) { "no host" }

        val port = if (url.port == -1) url.defaultPort else url.port
        allowedHosts?.let { hosts ->
            reject(hosts.none { (allowed, allowedPort) -> allowed == host && (allowedPort ?: url.defaultPort) == port }) {
                "host $host:$port is not in artifacts.allowed_hosts"
            }
        }

        val rawPath = url.path
        reject(ENCODED_SEPARATOR.containsMatchIn(rawPath) || '\\' in rawPath) { "encoded path separators" }
        val path = try {
            url.toURI().path
        } catch (e: URISyntaxException) {
            reject(true) { "malformed URL" }
            return
        }
        reject(path.split('/').any { it == ".." || it == "." }) { "relative path segments" }
        reject(allowedPrefixes.isNotEmpty() && allowedPrefixes.none { "$path/".startsWith(it) }) {
            "path is not under artifacts.allowed_path_prefixes"
        }
    }

    private inline fun reject(condition: Boolean, reason: () -> String) {
        if (condition) throw ArtifactRejectedException("Artifact URL rejected: ${reason()}")
    }

    private fun parseHost(entry: String): Pair<String, Int?> {
        val host = entry.substringBeforeLast(':', entry).lowercase()
        val port = entry.substringAfterLast(':', "").takeIf { it.isNotEmpty() }?.toIntOrNull()
        require(host.isNotBlank() && (port != null || !entry.contains(':'))) { "Invalid artifacts.allowed_hosts entry \"$entry\"" }
        return host to port
    }

    private companion object {
        val ENCODED_SEPARATOR = Regex("%(2f|5c)", RegexOption.IGNORE_CASE)
    }
}

package com.badoo.automation.isim.client

import com.badoo.automation.isim.config.Config
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

internal class HttpDeviceServerClient(
    private val config: Config,
    private val warn: (String) -> Unit = System.err::println,
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
) : DeviceServerClient {
    private val base = config.baseUrl.toString().trimEnd('/')
    private val versionWarned = AtomicBoolean(false)

    override fun poolStatus() = getJson("/pool").jsonObject
    override fun createLease(request: JsonObject) = postJson("/devices", request, LONG).jsonObject
    override fun listLeases() = getJson("/devices")
    override fun getLease(id: String) = getJson(lease(id)).jsonObject
    override fun leaseState(id: String) = getJson("${lease(id)}/state").jsonObject
    override fun resetLease(id: String) = postJson(lease(id), buildJsonObject { put("action", "reset") }, LONG).jsonObject
    override fun deleteLease(id: String) {
        send("DELETE", lease(id))
    }

    override fun resolveArtifacts(buildId: Long) = getJson("/artifacts/teamcity/$buildId").jsonObject
    override fun findApp(sha256: String): JsonObject? = try {
        getJson("/artifacts/apps/${segment(sha256)}").jsonObject
    } catch (e: ApiException) {
        if (e.code == "artifact_not_found") null else throw e
    }
    // The timeout runs until the response, so it must cover sending the body: allow 1 MB/s on top.
    override fun uploadApp(sha256: String, archive: Path) = parse(
        send("PUT", "/artifacts/apps/${segment(sha256)}", file = archive, timeout = LONG.plusSeconds(Files.size(archive) / MB)),
    ).jsonObject
    override fun installApp(id: String, request: JsonObject) = postJson("${lease(id)}/apps/install", request, LONG).jsonObject
    override fun listApps(id: String) = getJson("${lease(id)}/apps")
    override fun launchApp(id: String, request: JsonObject) = postJson("${lease(id)}/apps/launch", request).jsonObject
    override fun terminateApp(id: String, bundleId: String) =
        postJson("${lease(id)}/apps/terminate", buildJsonObject { put("bundle_id", bundleId) }).jsonObject
    override fun uninstallApp(id: String, bundleId: String) =
        parse(send("DELETE", "${lease(id)}/apps/${segment(bundleId)}")).jsonObject
    override fun openUrl(id: String, url: String) =
        postJson("${lease(id)}/openurl", buildJsonObject { put("url", url) }).jsonObject

    override fun uiTree(id: String, query: Map<String, String>) =
        send("GET", "${lease(id)}/ui/tree", query = query).body().decodeToString()
    override fun ui(id: String, action: UiAction, request: JsonObject) =
        postJson("${lease(id)}/ui/${action.path}", request, if (action == UiAction.PERFORM) LONG else UI).jsonObject

    override fun screenshot(id: String, format: String, size: String): Screenshot {
        val response = send("GET", "${lease(id)}/screenshot", query = mapOf("format" to format, "size" to size))
        val mimeType = response.headers().firstValue("Content-Type").orElse("image/$format").substringBefore(';')
        return Screenshot(response.body(), mimeType, response.headers().firstValue("X-Artifact-Url").orElse(null))
    }

    override fun startRecording(id: String, request: JsonObject) = postJson("${lease(id)}/recordings", request).jsonObject
    override fun stopRecording(id: String, recordingId: String) =
        postJson("${lease(id)}/recordings/${segment(recordingId)}/stop", JsonObject(emptyMap()), LONG).jsonObject

    override fun download(url: String, target: Path): Long {
        val uri = try {
            if (url.startsWith("/")) URI(base + url) else URI(url)
        } catch (e: java.net.URISyntaxException) {
            throw ApiException("bad_response", "Server returned an invalid download URL '$url'")
        }
        if (uri.scheme !in setOf("http", "https")) throw ApiException("bad_response", "Refusing to download '$url': not http(s)")
        val request = HttpRequest.newBuilder(uri).timeout(LONG).GET().apply {
            // Artifact URLs may point elsewhere (CDN, another host): the token goes only to the configured origin.
            if (sameOrigin(uri)) authorize(this)
        }.build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: java.io.IOException) {
            throw ApiException("server_unreachable", "Cannot download $uri: ${e.message ?: e.javaClass.simpleName}")
        }
        response.body().use { body ->
            if (response.statusCode() !in 200..299) throw toApiException(response.statusCode(), response.headers(), body.readAllBytes(), uri.path)
            val dir = target.toAbsolutePath().parent
            Files.createDirectories(dir)
            // A failed download must not leave a truncated file in place of the old one.
            val tmp = Files.createTempFile(dir, ".isim-download", ".part")
            try {
                val size = Files.copy(body, tmp, StandardCopyOption.REPLACE_EXISTING)
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                return size
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }

    override fun appLog(id: String, query: Map<String, String>) =
        send("GET", "${lease(id)}/app_log", query = query).body().decodeToString()
    override fun syslog(id: String, query: Map<String, String>) =
        send("GET", "${lease(id)}/syslog/tail", query = query).body().decodeToString()
    override fun crashLogs(id: String, query: Map<String, String>) = getJson("${lease(id)}/crash_logs", query)

    override fun submitFeedback(request: JsonObject) = postJson("/feedback", request).jsonObject

    override fun startTestRun(request: JsonObject) = postJson("/test_runs", request).jsonObject
    override fun testRun(runId: String) = getJson("/test_runs/${segment(runId)}").jsonObject
    override fun testRunResults(runId: String) = getJson("/test_runs/${segment(runId)}/results").jsonObject
    override fun cancelTestRun(runId: String) = parse(send("DELETE", "/test_runs/${segment(runId)}")).jsonObject

    private fun lease(id: String) = "/devices/${segment(id)}"

    private fun getJson(path: String, query: Map<String, String> = emptyMap()) = parse(send("GET", path, query = query))

    private fun postJson(path: String, body: JsonObject, timeout: Duration = DEFAULT) =
        parse(send("POST", path, body.toString(), timeout = timeout))

    private fun send(
        method: String,
        path: String,
        body: String? = null,
        query: Map<String, String> = emptyMap(),
        file: Path? = null,
        timeout: Duration = DEFAULT,
    ): HttpResponse<ByteArray> {
        val queryString = query.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        val uri = URI(base + path + if (queryString.isEmpty()) "" else "?$queryString")
        val request = HttpRequest.newBuilder(uri).timeout(timeout).apply {
            authorize(this)
            header("Accept", "application/json")
            if (file != null) {
                header("Content-Type", "application/zip")
                expectContinue(true)
                method(method, HttpRequest.BodyPublishers.ofFile(file))
            } else if (body == null) {
                method(method, HttpRequest.BodyPublishers.noBody())
            } else {
                header("Content-Type", "application/json")
                method(method, HttpRequest.BodyPublishers.ofString(body))
            }
        }.build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        } catch (e: java.net.http.HttpTimeoutException) {
            throw ApiException("timeout", "$method $path did not answer within ${timeout.seconds} s")
        } catch (e: java.io.IOException) {
            throw ApiException("server_unreachable", "Cannot reach ${config.baseUrl}: ${e.message ?: e.javaClass.simpleName}")
        }
        checkVersion(response)
        if (response.statusCode() !in 200..299) throw toApiException(response.statusCode(), response.headers(), response.body(), path)
        return response
    }

    private fun authorize(builder: HttpRequest.Builder) {
        config.token?.let { builder.header("Authorization", "Bearer $it") }
    }

    private fun checkVersion(response: HttpResponse<*>) {
        val version = response.headers().firstValue(VERSION_HEADER).orElse(null) ?: return
        if (version != CONTRACT_VERSION && versionWarned.compareAndSet(false, true)) {
            warn("isim: server speaks agent API version $version, this client expects $CONTRACT_VERSION; update isim or the server")
        }
    }

    private fun sameOrigin(uri: URI) = Config.sameOrigin(uri, config.baseUrl)

    companion object {
        const val CONTRACT_VERSION = "1"
        private const val VERSION_HEADER = "X-Agent-Api-Version"
        private val DEFAULT: Duration = Duration.ofSeconds(60)
        private val UI: Duration = Duration.ofSeconds(90)
        private val LONG: Duration = Duration.ofMinutes(20)
        private const val MB = 1024L * 1024
        private val json = Json { ignoreUnknownKeys = true }

        private fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

        private fun segment(value: String) = encode(value)

        private fun parse(response: HttpResponse<ByteArray>): JsonElement {
            val text = response.body().decodeToString()
            if (text.isBlank()) return JsonObject(emptyMap())
            return try {
                json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                throw ApiException("bad_response", "Server sent non-JSON for ${response.uri().path}: ${text.take(200)}")
            }
        }

        private fun toApiException(status: Int, headers: java.net.http.HttpHeaders, body: ByteArray, path: String): ApiException {
            val error = runCatching { json.parseToJsonElement(body.decodeToString()).jsonObject["error"]?.jsonObject }.getOrNull()
            val retryAfter = headers.firstValue("Retry-After").orElse(null)?.toLongOrNull()
            if (error == null && status == 404) {
                return ApiException("endpoint_unavailable", "The server has no $path endpoint; it may predate this isim version")
            }
            val code = error?.get("code")?.jsonPrimitive?.content ?: when (status) {
                401 -> "unauthorized"
                403 -> "forbidden"
                404 -> "not_found"
                408 -> "timeout"
                410 -> "lease_expired"
                429 -> "quota_exceeded"
                503 -> "pool_not_ready"
                in 400..499 -> "invalid_argument"
                else -> "server_error"
            }
            val message = error?.get("message")?.jsonPrimitive?.content ?: "HTTP $status from $path"
            return ApiException(code, message, error?.get("details") as? JsonObject, retryAfter)
        }
    }
}

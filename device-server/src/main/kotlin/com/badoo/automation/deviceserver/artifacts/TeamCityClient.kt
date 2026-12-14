package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.time.Duration

/** Read-only TeamCity REST client: build info, artifact list and downloads, with a bearer token sent to TeamCity only. */
class TeamCityClient(
    baseUrl: String,
    private val token: () -> String?,
    private val policy: ArtifactUrlPolicy,
    http: OkHttpClient = OkHttpClient()
) {
    data class Build(val id: Long, val buildTypeId: String, val number: String?)

    data class ArtifactFile(val path: String, val size: Long)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class BuildJson(val id: Long = 0, val buildTypeId: String = "", val number: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class FilesJson(val file: List<FileJson> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class FileJson(val fullName: String? = null, val size: Long? = null)

    private val base: HttpUrl = baseUrl.trimEnd('/').toHttpUrl()
    private val mapper = jacksonObjectMapper()

    private val client: OkHttpClient = http.newBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        .readTimeout(Duration.ofMinutes(2))
        .callTimeout(Duration.ofMinutes(30))
        // Sees every hop, redirects included: refuse foreign hosts and keep the token on TeamCity.
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            policy.check(request.url.toUri())
            val builder = request.newBuilder().removeHeader("Authorization")
            if (request.url.scheme == base.scheme && request.url.host == base.host && request.url.port == base.port) {
                token()?.let { builder.header("Authorization", "Bearer $it") }
            }
            chain.proceed(builder.build())
        }
        .build()

    val host: String get() = base.host

    fun build(buildId: Long): Build {
        val url = base.newBuilder().addPathSegments("app/rest/builds").addPathSegment("id:$buildId")
            .addQueryParameter("fields", "id,number,buildTypeId").build()
        val json: BuildJson = mapper.readValue(getText(url) ?: throw notFound("Build $buildId not found on TeamCity"))
        return Build(json.id, json.buildTypeId, json.number)
    }

    // Assumption, not checked against every TeamCity version: recursive:true lists files of all directories with fullName and size.
    fun artifacts(buildId: Long): List<ArtifactFile> {
        val url = base.newBuilder().addPathSegments("app/rest/builds").addPathSegment("id:$buildId")
            .addPathSegments("artifacts/children/")
            .addQueryParameter("locator", "recursive:true")
            .addQueryParameter("fields", "file(fullName,size)").build()
        val json: FilesJson = mapper.readValue(getText(url) ?: throw notFound("Build $buildId has no artifacts"))
        return json.file.mapNotNull { file -> file.size?.let { size -> file.fullName?.let { ArtifactFile(it, size) } } }
    }

    fun downloadUrl(buildTypeId: String, buildId: Long, path: String): HttpUrl =
        base.newBuilder().addPathSegments("repository/download").addPathSegment(buildTypeId)
            .addPathSegment("$buildId:id").addPathSegments(path).build()

    /** Parses `.../repository/download/<buildType>/<buildId>:id/<path>` on this TeamCity, or null. */
    fun parseDownloadUrl(url: HttpUrl): Triple<String, Long, String>? {
        if (url.host != base.host || url.port != base.port) return null
        val segments = url.pathSegments.drop(base.pathSegments.filter { it.isNotEmpty() }.size)
        if (segments.size < 5 || segments[0] != "repository" || segments[1] != "download") return null
        val buildId = segments[3].removeSuffix(":id").toLongOrNull()?.takeIf { segments[3].endsWith(":id") } ?: return null
        return Triple(segments[2], buildId, segments.drop(4).joinToString("/"))
    }

    /** Text of [url], or null when TeamCity answers 404. */
    fun getText(url: HttpUrl): String? = execute(url) { response -> response.body.string() }

    /** Streams [url] to [consume]; null when TeamCity answers 404. */
    fun <T> download(url: HttpUrl, consume: (InputStream, contentLength: Long) -> T): T? =
        execute(url) { response -> response.body.byteStream().use { consume(it, response.body.contentLength()) } }

    private fun <T> execute(url: HttpUrl, read: (Response) -> T): T? {
        val request = Request.Builder().url(url).header("Accept", "application/json").get().build()
        try {
            client.newCall(request).execute().use { response ->
                return when {
                    response.isSuccessful -> read(response)
                    response.code == 404 -> null
                    response.code == 401 || response.code == 403 ->
                        throw AgentException(AgentErrorCode.TeamCityUnavailable, "TeamCity refused the token (HTTP ${response.code})")
                    else -> throw AgentException(AgentErrorCode.TeamCityUnavailable, "TeamCity answered HTTP ${response.code} for ${url.encodedPath}")
                }
            }
        } catch (e: IOException) {
            // OkHttp wraps interceptor exceptions it cannot rethrow as IOException
            (e.cause as? AgentException)?.let { throw it }
            throw AgentException(AgentErrorCode.TeamCityUnavailable, "TeamCity request failed: ${e.message}", cause = e)
        }
    }

    private fun notFound(message: String) = AgentException(AgentErrorCode.ArtifactNotFound, message)
}

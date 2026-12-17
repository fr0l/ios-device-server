package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.io.InputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** Where an app comes from: a TeamCity build (optionally one artifact of it), a TeamCity artifact URL, or an upload by sha256 alone. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AppSource(
    @JsonProperty("teamcity_build_id") val teamcityBuildId: Long? = null,
    @JsonProperty("artifact_path") val artifactPath: String? = null,
    val url: String? = null,
    val sha256: String? = null
)

/** A verified app in the host cache, ready to install. */
data class InstallableApp(
    val sha256: String,
    val size: Long,
    @get:JsonProperty("cache_hit") val cacheHit: Boolean,
    @get:JsonProperty("bundle_id") val bundleId: String,
    val version: String?,
    @get:JsonProperty("build_number") val buildNumber: String?,
    val source: String,
    @get:JsonIgnore val appDir: File
)

data class ResolvedArtifact(val path: String, val kind: String, val size: Long)

data class ResolvedBuild(
    @get:JsonProperty("build_id") val buildId: Long,
    @get:JsonProperty("build_type") val buildType: String,
    val number: String?,
    val artifacts: List<ResolvedArtifact>
)

/** App artifacts from TeamCity or uploads: allowlist, resolve, download with sha256 check, host cache. */
class ArtifactService(
    private val config: TeamCityConfig?,
    private val teamCity: TeamCityClient?,
    private val cache: ArtifactCache,
    private val extract: (archive: File, into: File) -> AppMetadata,
    private val maxArtifactBytes: Long,
    val maxUploadBytes: Long = maxArtifactBytes,
    // Uploads come from any lease holder: a tighter unzip limit than TeamCity builds.
    private val extractUpload: (archive: File, into: File) -> AppMetadata = extract
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val downloads = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val uploads = Semaphore(MAX_CONCURRENT_UPLOADS)

    private class Located(val buildId: Long, val buildTypeId: String, val path: String) {
        val sourceKey get() = "teamcity:$buildId/$path"
    }

    fun resolve(buildId: Long): ResolvedBuild {
        val client = requireTeamCity()
        val build = client.build(buildId)
        val buildType = allowedBuildType(build.buildTypeId)
        val artifacts = client.artifacts(buildId).map { ResolvedArtifact(it.path, kindOf(it.path, buildType.appPattern), it.size) }
        return ResolvedBuild(build.id, build.buildTypeId, build.number, artifacts)
    }

    fun fetch(source: AppSource): InstallableApp {
        val expectedSha = source.sha256?.let(::validSha256)
        if (expectedSha != null && source.url == null && source.teamcityBuildId == null) {
            if (source.artifactPath != null) invalidArgument("artifact_path needs teamcity_build_id or url")
            return uploaded(expectedSha) ?: throw notUploaded(expectedSha)
        }
        val located = locate(source)
        cachedApp(located, expectedSha)?.let { return it.toInstallable(cacheHit = true, located.sourceKey) }
        val loaded = cache.singleFlight(located.sourceKey) { cachedApp(located, expectedSha) ?: download(located, expectedSha) }
        // Callers that waited on another caller's load check their own sha256 here.
        if (expectedSha != null && loaded.sha256 != expectedSha) throw checksumMismatch(expectedSha, loaded.sha256, located.path)
        return loaded.toInstallable(cacheHit = false, located.sourceKey)
    }

    /** The uploaded or downloaded app with this [sha256], if this host has it. */
    fun uploaded(sha256: String): InstallableApp? {
        val sha = validSha256(sha256)
        return cache.bySha256(sha)?.toInstallable(cacheHit = true, sourceKey = "sha256:$sha")
    }

    /** Stores an app archive streamed in [input] that must hash to [sha256]; a cached one is returned unread. */
    fun upload(sha256: String, input: InputStream): InstallableApp {
        val sha = validSha256(sha256)
        uploaded(sha)?.let { return it }
        if (!uploads.tryAcquire(UPLOAD_WAIT.seconds, TimeUnit.SECONDS)) {
            throw AgentException(AgentErrorCode.Busy, "Too many app uploads in progress; retry later")
        }
        // Each request reads and checks its own body; only the cache insert is shared, so one bad or slow
        // uploader cannot fail or stall another one sending the same app.
        val tmp = Files.createTempFile(cache.tmpDir.toPath(), "upload-", ".zip").toFile()
        try {
            val name = "upload $sha"
            val actual = copyHashing(input, tmp, name, maxUploadBytes)
            if (actual != sha) throw checksumMismatch(sha, actual, name)
            logger.info("Received upload (${tmp.length()} bytes, sha256 $sha)")
            val loaded = cache.singleFlight(uploadKey(sha)) { cache.bySha256(sha) ?: cache.put(uploadKey(sha), sha, tmp, extractUpload) }
            return loaded.toInstallable(cacheHit = false, sourceKey = uploadKey(sha))
        } finally {
            tmp.delete()
            uploads.release()
        }
    }

    private fun cachedApp(located: Located, expectedSha: String?): CachedApp? {
        val cached = (expectedSha?.let(cache::bySha256) ?: cache.bySource(located.sourceKey)) ?: return null
        if (expectedSha != null && cached.sha256 != expectedSha) throw checksumMismatch(expectedSha, cached.sha256, located.path)
        return cached
    }

    private fun download(located: Located, requestSha: String?): CachedApp {
        if (!downloads.tryAcquire(DOWNLOAD_WAIT.seconds, TimeUnit.SECONDS)) {
            throw AgentException(AgentErrorCode.TeamCityUnavailable, "Too many artifact downloads in progress; retry later")
        }
        try {
            return downloadPermitted(located, requestSha)
        } finally {
            downloads.release()
        }
    }

    private fun downloadPermitted(located: Located, requestSha: String?): CachedApp {
        val client = requireTeamCity()
        val expected = requestSha ?: publishedSha256(client, located)
        val tmp = Files.createTempFile(cache.tmpDir.toPath(), "download-", ".zip").toFile()
        try {
            val url = client.downloadUrl(located.buildTypeId, located.buildId, located.path)
            val actual = client.download(url) { input, length ->
                if (length > maxArtifactBytes) throw tooLarge(located.path, maxArtifactBytes)
                copyHashing(input, tmp, located.path, maxArtifactBytes)
            } ?: throw AgentException(AgentErrorCode.ArtifactNotFound, "Artifact ${located.path} of build ${located.buildId} not found")
            if (expected != null && expected != actual) throw checksumMismatch(expected, actual, located.path)
            logger.info("Downloaded ${located.sourceKey} (${tmp.length()} bytes, sha256 $actual)")
            return cache.put(located.sourceKey, actual, tmp, extract)
        } finally {
            tmp.delete()
        }
    }

    // A missing sidecar means none was published; a malformed one must not silently turn verification off.
    private fun publishedSha256(client: TeamCityClient, located: Located): String? {
        val text = client.getText(client.downloadUrl(located.buildTypeId, located.buildId, "${located.path}.sha256")) ?: return null
        return text.trim().split(Regex("\\s+")).first().lowercase().takeIf { SHA256.matches(it) }
            ?: throw AgentException(AgentErrorCode.ArtifactChecksumMismatch, "Published ${located.path}.sha256 is not a sha256")
    }

    private fun copyHashing(input: InputStream, target: File, name: String, maxBytes: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw tooLarge(name, maxBytes)
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun locate(source: AppSource): Located {
        val client = requireTeamCity()
        return when {
            source.url != null && source.teamcityBuildId == null -> {
                val url = source.url.toHttpUrlOrNull() ?: invalidArgument("url is not a valid http(s) URL")
                val (buildTypeId, buildId, path) = client.parseDownloadUrl(url)
                    ?: throw AgentException(
                        AgentErrorCode.ArtifactSourceNotAllowed,
                        "Only TeamCity artifact URLs of ${client.host} (/repository/download/<buildType>/<buildId>:id/<path>) are allowed"
                    )
                checkBuild(client, buildId, buildTypeId)
                Located(buildId, buildTypeId, safePath(path))
            }
            source.teamcityBuildId != null && source.url == null -> {
                val build = client.build(source.teamcityBuildId)
                val buildType = allowedBuildType(build.buildTypeId)
                val path = source.artifactPath?.let(::safePath) ?: pickApp(client, build, buildType.appPattern)
                Located(build.id, build.buildTypeId, path)
            }
            else -> invalidArgument("Give exactly one of teamcity_build_id and url")
        }
    }

    private fun checkBuild(client: TeamCityClient, buildId: Long, buildTypeId: String) {
        allowedBuildType(buildTypeId)
        val actual = client.build(buildId).buildTypeId
        if (actual != buildTypeId) {
            throw AgentException(AgentErrorCode.ArtifactSourceNotAllowed, "Build $buildId belongs to another build configuration")
        }
    }

    private fun pickApp(client: TeamCityClient, build: TeamCityClient.Build, pattern: String): String {
        val artifacts = client.artifacts(build.id)
        val matches = artifacts.filter { kindOf(it.path, pattern) == KIND_APP }
        return matches.singleOrNull()?.path ?: throw AgentException(
            AgentErrorCode.ArtifactNotFound,
            "Build ${build.id} has ${matches.size} artifacts matching $pattern; pass artifact_path",
            mapOf("candidates" to artifacts.map { it.path }.take(MAX_CANDIDATES))
        )
    }

    private fun allowedBuildType(buildTypeId: String): BuildTypeConfig =
        config?.buildTypes?.get(buildTypeId) ?: throw AgentException(
            AgentErrorCode.ArtifactSourceNotAllowed, "Build configuration $buildTypeId is not in the artifacts allowlist"
        )

    private fun requireTeamCity(): TeamCityClient =
        teamCity ?: throw AgentException(AgentErrorCode.TeamCityUnavailable, "TeamCity is not configured on this server")

    private fun CachedApp.toInstallable(cacheHit: Boolean, sourceKey: String) = InstallableApp(
        sha256, size, cacheHit, metadata.bundleId, metadata.version, metadata.buildNumber, sourceKey, appDir
    )

    private fun checksumMismatch(expected: String, actual: String, name: String) = AgentException(
        AgentErrorCode.ArtifactChecksumMismatch, "sha256 of $name does not match",
        mapOf("expected" to expected, "actual" to actual)
    )

    private fun tooLarge(name: String, maxBytes: Long) = AgentException(
        AgentErrorCode.ArtifactTooLarge, "$name is larger than ${maxBytes / MB} MB"
    )

    private fun notUploaded(sha256: String) = AgentException(
        AgentErrorCode.ArtifactNotFound, "App $sha256 is not on this host; upload it with PUT /artifacts/apps/$sha256"
    )

    companion object {
        const val KIND_APP = "app"
        private const val MB = 1024L * 1024
        private const val MAX_CANDIDATES = 20
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        private const val MAX_CONCURRENT_UPLOADS = 4
        private val UPLOAD_WAIT: Duration = Duration.ofMinutes(2)
        private val DOWNLOAD_WAIT: Duration = Duration.ofMinutes(10)
        private val SHA256 = Regex("[0-9a-f]{64}")

        private fun uploadKey(sha256: String) = "upload:$sha256"

        private fun validSha256(value: String): String =
            value.lowercase().takeIf(SHA256::matches) ?: invalidArgument("sha256 must be 64 hex characters")

        private fun safePath(path: String): String {
            val normalized = try {
                Path.of(path).normalize().toString()
            } catch (e: InvalidPathException) {
                invalidArgument("Invalid artifact_path: ${e.reason}")
            }
            if (path.isBlank() || normalized.startsWith("..") || normalized.startsWith("/")) invalidArgument("Invalid artifact_path: $path")
            return normalized
        }

        fun kindOf(path: String, appPattern: String): String {
            val name = path.substringAfterLast('/').lowercase()
            val matcher = FileSystems.getDefault().getPathMatcher("glob:${appPattern.lowercase()}")
            return when {
                name.endsWith(".sha256") -> "checksum"
                matcher.matches(Path.of(name)) -> KIND_APP
                name.endsWith(".xctestrun") -> "xctestrun"
                name.contains("test") && (name.endsWith(".zip") || name.endsWith(".xctestproducts")) -> "test_products"
                else -> "other"
            }
        }
    }
}

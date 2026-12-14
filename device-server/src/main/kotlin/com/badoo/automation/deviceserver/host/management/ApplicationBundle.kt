package com.badoo.automation.deviceserver.host.management

import com.badoo.automation.deviceserver.util.CustomHttpClient
import net.logstash.logback.marker.MapEntriesAppendingMarker
import okhttp3.Request
import okhttp3.Response
import org.slf4j.Logger
import java.io.File
import java.io.IOException
import java.lang.RuntimeException
import java.net.URL
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.system.measureNanoTime

class ApplicationBundle(
    val appUrl: URL,
    private val policy: ArtifactPolicy,
    private val cacheDirectory: File,
    private val expectedSha256: String? = null
) {
    val bundleZip: File by lazy {
        val file = File(appUrl.file)
        File.createTempFile("${file.nameWithoutExtension}.", ".${file.extension}", cacheDirectory)
    }
    private val unzipDirectory by lazy { File(bundleZip.parent, bundleZip.nameWithoutExtension) }
    var appDirectory: File? = null

    /** SHA-256 of the downloaded archive, lowercase hex; set by [downloadApp]. */
    var sha256: String? = null
        private set

    // Redirects are followed by hand so that every hop is checked against the policy
    private val httpClient = CustomHttpClient.client
        .newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(Duration.ofMinutes(1))
        .readTimeout(Duration.ofMinutes(4))
        .writeTimeout(Duration.ofMinutes(1))
        .callTimeout(Duration.ofMinutes(6))
        .build()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ApplicationBundle

        return appUrl == other.appUrl
    }

    override fun hashCode(): Int {
        return appUrl.hashCode()
    }

    fun downloadApp(logger: Logger, marker: MapEntriesAppendingMarker) {
        policy.check(appUrl)
        val attempts = 5
        repeat(attempts) { attempt ->
            try {
                logger.info(marker, "Download app from url started (attempt ${attempt + 1}) URL: [$appUrl]")
                performDownload(logger, marker)
                logger.info(marker, "Download app from url ended successfully (attempt ${attempt + 1}) URL: [$appUrl]")
                return
            } catch (e: IOException) {
                if (attempt == (attempts - 1)) {
                    logger.error(marker, "Failed to download app from url after $attempts attempts URL: [$appUrl]")
                    throw e
                }
                logger.info(marker, "Failed to download app from url (attempt ${attempt + 1}). Will retry.... URL: [$appUrl]")
            }
            Thread.sleep(2000) // Wait before retrying
        }
    }

    fun unpack(logger: Logger, marker: MapEntriesAppendingMarker) {
        unzipDirectory.deleteRecursively()

        val nanos = measureNanoTime {
            SafeZipExtractor.extract(bundleZip, unzipDirectory, policy.maxExtractedBytes)
        }

        logger.debug(marker, "Unzipped app successfully. Took ${TimeUnit.NANOSECONDS.toSeconds(nanos)} seconds")

        val unzipped = unzipDirectory.list()
        if (unzipped.size != 1) {
            throw RuntimeException("Unzipped archive contains too many entries")
        }

        appDirectory = File(unzipDirectory, unzipped.first())
    }

    private fun performDownload(logger: Logger, marker: MapEntriesAppendingMarker) {
        try {
            openFollowingRedirects(appUrl).use { response ->
                if (response.code != 200) {
                    val message = "Unable to download binary from $appUrl. Response code: ${response.code}. Body: ${response.peekBody(1024).string()}"
                    logger.error(marker, message)
                    throw IOException(message)
                }

                val contentLength = response.body.contentLength()
                if (contentLength > policy.maxDownloadBytes) {
                    throw ArtifactRejectedException("Artifact is $contentLength bytes, over the artifacts.max_download_bytes limit")
                }

                val digest = MessageDigest.getInstance("SHA-256")
                val downloadLength = DigestInputStream(response.body.byteStream(), digest).use { input ->
                    bundleZip.outputStream().use { output -> copyLimited(input, output) }
                }

                if (contentLength > 0 && downloadLength != contentLength) {
                    val message = "Downloaded file size ($downloadLength) different from Content-Length ($contentLength)"
                    logger.error(marker, message)
                    throw IOException(message)
                }

                val actual = digest.digest().toHexString()
                if (expectedSha256 != null && !expectedSha256.equals(actual, ignoreCase = true)) {
                    throw ArtifactChecksumMismatchException("Artifact sha256 is $actual, expected $expectedSha256")
                }
                sha256 = actual
            }
        } catch (e: Exception) {
            logger.error(marker, "Failed to download binary from $appUrl. Error: ${e.message}", e)
            Files.deleteIfExists(bundleZip.toPath())
            throw e
        }
    }

    private fun openFollowingRedirects(url: URL): Response {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val response = httpClient.newCall(Request.Builder().get().url(current).build()).execute()
            if (!response.isRedirect) return response

            val location = response.header("Location")
            val next = location?.let { response.request.url.resolve(it) }?.toUrl()
            response.close()
            if (next == null) throw IOException("Redirect from $current without a valid Location")
            policy.check(next)
            current = next
        }
        throw IOException("More than $MAX_REDIRECTS redirects from $url")
    }

    private fun copyLimited(input: java.io.InputStream, output: java.io.OutputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return copied
            copied += read
            if (copied > policy.maxDownloadBytes) {
                throw ArtifactRejectedException("Artifact is over the artifacts.max_download_bytes limit")
            }
            output.write(buffer, 0, read)
        }
    }

    private companion object {
        const val MAX_REDIRECTS = 5
    }
}

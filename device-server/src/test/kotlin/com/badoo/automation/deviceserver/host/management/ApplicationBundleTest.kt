package com.badoo.automation.deviceserver.host.management

import com.badoo.automation.deviceserver.artifacts.ArtifactsConfig
import com.badoo.automation.deviceserver.auth.TokenStore
import com.sun.net.httpserver.HttpServer
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith

class ApplicationBundleTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val logger = LoggerFactory.getLogger(javaClass)
    private val marker = MapEntriesAppendingMarker(emptyMap<String, Any>())
    private val archive = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("App.app/Info.plist"))
            zip.write("plist".toByteArray())
            zip.closeEntry()
        }
    }.toByteArray()
    private val archiveSha256 = java.security.MessageDigest.getInstance("SHA-256").digest(archive).toHexString()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/app.zip") { exchange ->
            exchange.sendResponseHeaders(200, archive.size.toLong())
            exchange.responseBody.use { it.write(archive) }
        }
        createContext("/redirect-inside") { exchange ->
            exchange.responseHeaders.add("Location", "/app.zip")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        createContext("/redirect-outside") { exchange ->
            exchange.responseHeaders.add("Location", "http://elsewhere.example.com/app.zip")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        start()
    }

    @After
    fun stop() = server.stop(0)

    private fun url(path: String) = URI("http://127.0.0.1:${server.address.port}$path").toURL()

    private fun policy(maxDownloadBytes: Long = 1_000_000) = ArtifactPolicy(
        ArtifactsConfig(allowedHosts = listOf("127.0.0.1:${server.address.port}"), maxDownloadBytes = maxDownloadBytes)
    )

    private fun bundle(path: String, policy: ArtifactPolicy = policy(), sha256: String? = null) =
        ApplicationBundle(url(path), policy, tmp.root, sha256)

    @Test
    fun downloadsVerifiesAndUnpacks() {
        val bundle = bundle("/redirect-inside", sha256 = archiveSha256.uppercase())

        bundle.downloadApp(logger, marker)
        bundle.unpack(logger, marker)

        assertEquals(archiveSha256, bundle.sha256)
        assertEquals("plist", File(bundle.appDirectory, "Info.plist").readText())
    }

    @Test
    fun rejectsRedirectToHostOutsideAllowlist() {
        val bundle = bundle("/redirect-outside")

        assertFailsWith<ArtifactRejectedException> { bundle.downloadApp(logger, marker) }
        assertFalse(bundle.bundleZip.exists())
    }

    @Test
    fun rejectsChecksumMismatch() {
        val bundle = bundle("/app.zip", sha256 = TokenStore.sha256Hex("other"))

        assertFailsWith<ArtifactChecksumMismatchException> { bundle.downloadApp(logger, marker) }
        assertFalse(bundle.bundleZip.exists())
    }

    @Test
    fun rejectsDownloadOverSizeLimit() {
        val bundle = bundle("/app.zip", policy = policy(maxDownloadBytes = 10))

        assertFailsWith<ArtifactRejectedException> { bundle.downloadApp(logger, marker) }
        assertFalse(bundle.bundleZip.exists())
    }

    @Test
    fun rejectsUrlOutsideAllowlistBeforeDownloading() {
        val bundle = ApplicationBundle(URI("http://elsewhere.example.com/app.zip").toURL(), policy(), tmp.root, null)

        assertFailsWith<ArtifactRejectedException> { bundle.downloadApp(logger, marker) }
    }
}

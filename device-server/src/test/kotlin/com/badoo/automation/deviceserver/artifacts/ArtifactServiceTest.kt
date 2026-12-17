package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.time.Clock

class ArtifactServiceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val server = MockWebServer()
    private val archiveBytes = "zip-bytes".toByteArray()
    private val archiveSha = MessageDigest.getInstance("SHA-256").digest(archiveBytes).joinToString("") { "%02x".format(it) }
    private var publishedSha: String? = null
    private var artifactList = """{"file":[{"fullName":"App-iphonesimulator.zip","size":9},{"fullName":"App-iphonesimulator.zip.sha256","size":64},{"fullName":"Tests.xctestrun","size":1}]}"""
    private var downloads = 0
    private var extractions = 0
    private lateinit var service: ArtifactService

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/app/rest/builds/id:42" -> MockResponse(body = """{"id":42,"number":"7.1","buildTypeId":"App_Sim"}""")
                "/app/rest/builds/id:43" -> MockResponse(body = """{"id":43,"number":"1","buildTypeId":"Other"}""")
                "/app/rest/builds/id:42/artifacts/children/" -> MockResponse(body = artifactList)
                "/repository/download/App_Sim/42:id/App-iphonesimulator.zip" -> {
                    downloads++
                    MockResponse.Builder().body(okio.Buffer().write(archiveBytes)).build()
                }
                "/repository/download/App_Sim/42:id/App-iphonesimulator.zip.sha256" ->
                    publishedSha?.let { MockResponse(body = "$it  App-iphonesimulator.zip\n") } ?: MockResponse(code = 404)
                else -> MockResponse(code = 404)
            }
        }
        server.start()
        service = service()
    }

    @After
    fun tearDown() = server.close()

    private fun service(maxBytes: Long = 1_000_000): ArtifactService {
        val config = TeamCityConfig(url = server.url("/").toString(), buildTypes = mapOf("App_Sim" to BuildTypeConfig()))
        val client = TeamCityClient(config.url, token = { "t" }, policy = AllowedHostsPolicy(listOf(server.hostName)))
        val cache = ArtifactCache(File(tmp.root, "cache"), Long.MAX_VALUE, Clock.systemUTC())
        return ArtifactService(config, client, cache, { _, into ->
            extractions++
            File(into, "My.app").mkdirs()
            AppMetadata("com.example.app", "7.1", "710", "My.app")
        }, maxBytes)
    }

    @Test
    fun buildIdPicksAppByPatternAndCachesIt() {
        val first = service.fetch(AppSource(teamcityBuildId = 42))
        val second = service.fetch(AppSource(teamcityBuildId = 42))

        assertFalse(first.cacheHit)
        assertTrue(second.cacheHit)
        assertEquals(archiveSha, first.sha256)
        assertEquals("com.example.app", first.bundleId)
        assertEquals("teamcity:42/App-iphonesimulator.zip", first.source)
        assertEquals(1, downloads)
        assertEquals(1, extractions)
    }

    @Test
    fun publishedChecksumIsVerified() {
        publishedSha = "b".repeat(64)

        val e = runCatching { service.fetch(AppSource(teamcityBuildId = 42)) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.ArtifactChecksumMismatch, e.errorCode)
        assertEquals(archiveSha, e.details["actual"])
        assertEquals(0, extractions)
    }

    @Test
    fun requestChecksumWinsOverPublished() {
        publishedSha = "b".repeat(64)

        val app = service.fetch(AppSource(teamcityBuildId = 42, sha256 = archiveSha.uppercase()))

        assertEquals(archiveSha, app.sha256)
    }

    @Test
    fun requestChecksumMismatchOnCachedArtifact() {
        service.fetch(AppSource(teamcityBuildId = 42))

        val e = runCatching { service.fetch(AppSource(teamcityBuildId = 42, sha256 = "c".repeat(64))) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.ArtifactChecksumMismatch, e.errorCode)
    }

    @Test
    fun buildConfigurationOutsideAllowlistIsRefused() {
        assertCode(AgentErrorCode.ArtifactSourceNotAllowed) { service.fetch(AppSource(teamcityBuildId = 43)) }
    }

    @Test
    fun ambiguousAppListsCandidates() {
        artifactList = """{"file":[{"fullName":"A-iphonesimulator.zip","size":1},{"fullName":"B-iphonesimulator.zip","size":1}]}"""

        val e = runCatching { service.fetch(AppSource(teamcityBuildId = 42)) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.ArtifactNotFound, e.errorCode)
        assertEquals(listOf("A-iphonesimulator.zip", "B-iphonesimulator.zip"), e.details["candidates"])
    }

    @Test
    fun teamCityUrlSharesTheCacheWithBuildId() {
        service.fetch(AppSource(teamcityBuildId = 42))

        val app = service.fetch(AppSource(url = server.url("/repository/download/App_Sim/42:id/App-iphonesimulator.zip").toString()))

        assertTrue(app.cacheHit)
        assertEquals(1, downloads)
    }

    @Test
    fun urlOutsideTeamCityDownloadsIsRefused() {
        assertCode(AgentErrorCode.ArtifactSourceNotAllowed) { service.fetch(AppSource(url = "https://example.com/App.zip")) }
        assertCode(AgentErrorCode.ArtifactSourceNotAllowed) { service.fetch(AppSource(url = server.url("/other/App.zip").toString())) }
    }

    @Test
    fun bothOrNoSourceIsInvalid() {
        assertCode(AgentErrorCode.InvalidArgument) { service.fetch(AppSource()) }
        assertCode(AgentErrorCode.InvalidArgument) { service.fetch(AppSource(teamcityBuildId = 42, url = "https://example.com/a.zip")) }
    }

    @Test
    fun traversalInArtifactPathIsInvalid() {
        assertCode(AgentErrorCode.InvalidArgument) { service.fetch(AppSource(teamcityBuildId = 42, artifactPath = "../../x.zip")) }
    }

    @Test
    fun oversizedArtifactIsRefused() {
        assertCode(AgentErrorCode.ArtifactTooLarge) { service(maxBytes = 3).fetch(AppSource(teamcityBuildId = 42)) }
    }

    @Test
    fun resolveClassifiesArtifacts() {
        val build = service.resolve(42)

        assertEquals("App_Sim", build.buildType)
        assertEquals(listOf("app", "checksum", "xctestrun"), build.artifacts.map { it.kind })
    }

    @Test
    fun notConfiguredTeamCityIsUnavailable() {
        val bare = ArtifactService(null, null, ArtifactCache(File(tmp.root, "c2"), Long.MAX_VALUE, Clock.systemUTC()), { _, _ -> error("no") }, 1)

        assertCode(AgentErrorCode.TeamCityUnavailable) { bare.fetch(AppSource(teamcityBuildId = 42)) }
        assertNull(null)
    }

    private fun assertCode(code: AgentErrorCode, block: () -> Unit) {
        val e = runCatching(block).exceptionOrNull()
        assertTrue("expected $code, got $e", e is AgentException && e.errorCode == code)
    }

    @Test
    fun malformedPublishedChecksumFailsClosed() {
        publishedSha = "not-a-sha"

        assertCode(AgentErrorCode.ArtifactChecksumMismatch) { service.fetch(AppSource(teamcityBuildId = 42)) }
    }

    @Test
    fun callerWaitingOnAnotherLoadChecksItsOwnSha() {
        val release = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val slow = ArtifactService(
            TeamCityConfig(url = server.url("/").toString(), buildTypes = mapOf("App_Sim" to BuildTypeConfig())),
            TeamCityClient(server.url("/").toString(), token = { "t" }, policy = AllowedHostsPolicy(listOf(server.hostName))),
            ArtifactCache(File(tmp.root, "cache3"), Long.MAX_VALUE, Clock.systemUTC()),
            { _, into -> release.await(); File(into, "My.app").mkdirs(); AppMetadata("com.example.app", null, null, "My.app") },
            1_000_000
        )
        val leader = pool.submit<InstallableApp> { slow.fetch(AppSource(teamcityBuildId = 42)) }
        Thread.sleep(300)
        val follower = pool.submit<Throwable?> { runCatching { slow.fetch(AppSource(teamcityBuildId = 42, sha256 = "d".repeat(64))) }.exceptionOrNull() }
        Thread.sleep(300)
        release.countDown()

        leader.get()
        val e = follower.get() as AgentException
        assertEquals(AgentErrorCode.ArtifactChecksumMismatch, e.errorCode)
        pool.shutdown()
    }

    @Test
    fun uploadIsCachedAndInstallableBySha256Alone() {
        val noTeamCity = ArtifactService(null, null, ArtifactCache(File(tmp.root, "up"), Long.MAX_VALUE, Clock.systemUTC()), { _, into ->
            extractions++
            File(into, "My.app").mkdirs()
            AppMetadata("com.example.app", "1", "1", "My.app")
        }, 1_000_000)

        assertNull(noTeamCity.uploaded(archiveSha))
        val uploaded = noTeamCity.upload(archiveSha, archiveBytes.inputStream())
        val again = noTeamCity.upload(archiveSha, "never read".byteInputStream())
        val installable = noTeamCity.fetch(AppSource(sha256 = archiveSha.uppercase()))

        assertFalse(uploaded.cacheHit)
        assertTrue(again.cacheHit)
        assertEquals("upload:$archiveSha", uploaded.source)
        assertEquals("com.example.app", installable.bundleId)
        assertEquals(archiveSha, noTeamCity.uploaded(archiveSha)?.sha256)
        assertEquals(1, extractions)
    }

    @Test
    fun uploadMustMatchItsSha256() {
        assertCode(AgentErrorCode.ArtifactChecksumMismatch) { service.upload("c".repeat(64), archiveBytes.inputStream()) }
        assertNull(service.uploaded("c".repeat(64)))
        assertEquals(0, extractions)
    }

    @Test
    fun uploadOverTheLimitIsRejected() {
        val small = ArtifactService(null, null, ArtifactCache(File(tmp.root, "small"), Long.MAX_VALUE, Clock.systemUTC()), { _, _ ->
            error("must not extract")
        }, 1_000_000, maxUploadBytes = 4)

        assertCode(AgentErrorCode.ArtifactTooLarge) { small.upload(archiveSha, archiveBytes.inputStream()) }
    }

    @Test
    fun installBySha256AloneNeedsAnUpload() {
        assertCode(AgentErrorCode.ArtifactNotFound) { service.fetch(AppSource(sha256 = archiveSha)) }
        assertCode(AgentErrorCode.InvalidArgument) { service.upload("not-a-sha", archiveBytes.inputStream()) }
    }

    @Test
    fun aFailedUploadDoesNotPoisonTheNextOneOrLeaveFiles() {
        assertCode(AgentErrorCode.ArtifactChecksumMismatch) { service.upload(archiveSha, "truncated".byteInputStream()) }
        val uploaded = service.upload(archiveSha, archiveBytes.inputStream())

        assertEquals(archiveSha, uploaded.sha256)
        assertEquals(0, File(tmp.root, "cache/tmp").listFiles()?.size)
    }

    @Test
    fun sha256AloneTakesNoArtifactPath() {
        service.upload(archiveSha, archiveBytes.inputStream())

        assertCode(AgentErrorCode.InvalidArgument) { service.fetch(AppSource(sha256 = archiveSha, artifactPath = "x.zip")) }
        assertEquals("sha256:$archiveSha", service.fetch(AppSource(sha256 = archiveSha)).source)
    }
}

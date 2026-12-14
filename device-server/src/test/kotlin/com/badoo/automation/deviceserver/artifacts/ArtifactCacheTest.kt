package com.badoo.automation.deviceserver.artifacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ArtifactCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    private val sha = "a".repeat(64)

    private fun cache(maxBytes: Long = Long.MAX_VALUE, minAge: Duration = Duration.ZERO) =
        ArtifactCache(File(tmp.root, "cache"), maxBytes, Clock.systemUTC(), minAge)

    private fun archive(bytes: Int = 10) = tmp.newFile().apply { writeBytes(ByteArray(bytes)) }

    private val extract = { _: File, into: File ->
        File(into, "My.app").mkdirs()
        File(into, "My.app/MyApp").writeText("bin")
        AppMetadata("com.example.app", "1.0", "1", "My.app")
    }

    @Test
    fun putIndexesBySourceAndSha() {
        val cache = cache()

        val put = cache.put("teamcity:1/a.zip", sha, archive(), extract)

        assertEquals("com.example.app", put.metadata.bundleId)
        assertTrue(File(put.appDir, "MyApp").isFile)
        assertEquals(sha, cache.bySource("teamcity:1/a.zip")?.sha256)
        assertNotNull(cache.bySha256(sha))
        assertNull(cache.bySource("teamcity:2/a.zip"))
    }

    @Test
    fun indexSurvivesRestart() {
        cache().put("teamcity:1/a.zip", sha, archive(), extract)

        assertEquals(sha, cache().bySource("teamcity:1/a.zip")?.sha256)
    }

    @Test
    fun failedExtractionLeavesNothing() {
        val cache = cache()

        runCatching { cache.put("teamcity:1/a.zip", sha, archive()) { _, _ -> error("bad") } }

        assertNull(cache.bySha256(sha))
        assertNull(cache.bySource("teamcity:1/a.zip"))
    }

    @Test
    fun evictionDropsLeastRecentlyUsedAboveCap() {
        val cache = cache(maxBytes = 30)
        val first = cache.put("teamcity:1/a.zip", "1".repeat(64), archive(20), extract)
        File(first.appDir.parentFile.parentFile.path).setLastModified(System.currentTimeMillis() - 60_000)

        cache.put("teamcity:2/a.zip", "2".repeat(64), archive(20), extract)

        assertNull(cache.bySource("teamcity:1/a.zip"))
        assertNotNull(cache.bySource("teamcity:2/a.zip"))
    }

    @Test
    fun singleFlightRunsLoadOnce() {
        val cache = cache()
        val loads = AtomicInteger()
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        val results = (1..4).map {
            pool.submit<String> {
                cache.singleFlight("k") {
                    loads.incrementAndGet()
                    release.await(5, TimeUnit.SECONDS)
                    CachedApp(sha, 1, File("x"), AppMetadata("b", null, null, "x"))
                }.sha256
            }
        }
        Thread.sleep(200)
        release.countDown()

        assertEquals(List(4) { sha }, results.map { it.get(5, TimeUnit.SECONDS) })
        assertEquals(1, loads.get())
        pool.shutdown()
    }
}

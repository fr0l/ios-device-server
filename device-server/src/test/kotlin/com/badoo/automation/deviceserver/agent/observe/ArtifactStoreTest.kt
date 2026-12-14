package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.errors.AgentException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class ArtifactStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = Instant.parse("2026-12-14T10:00:00Z")
    private val ref = "11111111-2222-3333-4444-555555555555-host.example.com"

    private fun store(at: Instant = now) = ArtifactStore(tmp.root, Duration.ofDays(3), Clock.fixed(at, ZoneOffset.UTC))

    @Test
    fun newFileLivesUnderTheRefAndIsServedBack() {
        val file = store().newFile(ref, "screenshot", "png")
        file.writeText("x")

        assertEquals(file, store().file(ref, file.name))
        assertTrue(file.name.startsWith("screenshot-") && file.name.endsWith(".png"))
        assertEquals("/devices/$ref/artifacts/${file.name}", store().urlPath(ref, file.name))
    }

    @Test(expected = FileNotFoundException::class)
    fun missingFileIsNotFound() {
        store().file(ref, "nope.png")
    }

    @Test(expected = AgentException::class)
    fun pathTraversalNameIsRejected() {
        store().file(ref, "../../etc/passwd")
    }

    @Test(expected = AgentException::class)
    fun pathTraversalRefIsRejected() {
        store().newFile("../x", "screenshot", "png")
    }

    @Test
    fun sweepDeletesOnlyFilesOlderThanTtl() {
        val old = store().newFile(ref, "video", "mp4").apply { writeText("x"); setLastModified(now.minus(Duration.ofDays(4)).toEpochMilli()) }
        val fresh = store().newFile(ref, "video", "mp4").apply { writeText("x"); setLastModified(now.toEpochMilli()) }

        store().sweep()

        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }
}

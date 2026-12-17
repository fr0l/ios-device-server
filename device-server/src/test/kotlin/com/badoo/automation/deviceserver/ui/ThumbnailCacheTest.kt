package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.command.CommandResult
import com.badoo.automation.deviceserver.command.IShellCommand
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.io.File
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class ThumbnailCacheTest {
    private class MutableClock(var now: Instant = Instant.parse("2026-12-17T09:00:00Z")) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    @get:Rule
    val tmp = TemporaryFolder()

    private val first = "00000000-0000-0000-0000-000000000001"
    private val second = "00000000-0000-0000-0000-000000000002"
    private val clock = MutableClock()
    private val commands = mutableListOf<List<String>>()
    private var failing: String? = null
    private val shell = mock<IShellCommand> {
        on { exec(any(), any(), any(), any(), anyOrNull(), any()) } doAnswer { call ->
            val command = call.getArgument<List<String>>(0)
            commands += command
            val udid = command.getOrNull(3)
            if (command[1] == "simctl" && udid == failing) {
                CommandResult("", "Invalid device", 1, pid = 1)
            } else {
                when (command[1]) {
                    "simctl" -> File(command.last()).writeBytes(png(width = 750))
                    "-s" -> File(command.last()).writeText("jpeg of ${File(command[command.size - 3]).name.take(36)}")
                }
                CommandResult("", "", 0, pid = 1)
            }
        }
    }

    // A PNG header is enough: the cache reads only the width
    private fun png(width: Int): ByteArray =
        ByteBuffer.allocate(24).put(ByteArray(16)).putInt(width).putInt(1334).array()

    private fun cache() = ThumbnailCache(shell, tmp.root, clock) { it.run() }

    @Test
    fun capturesOnlyWhileWatched() {
        val cache = cache()

        cache.tick()
        assertEquals(0, commands.size)

        cache.watch(listOf(first, second), 5)
        cache.tick()
        assertEquals(2, commands.count { it[1] == "simctl" })
        assertArrayEquals("jpeg of $first".toByteArray(), cache.thumbnail(first))

        clock.now = clock.now.plus(Duration.ofSeconds(31))
        commands.clear()
        cache.tick()
        assertEquals(0, commands.size)
    }

    @Test
    fun capturesAgainOnlyAfterInterval() {
        val cache = cache()
        cache.watch(listOf(first), 5)
        cache.tick()
        commands.clear()

        clock.now = clock.now.plus(Duration.ofSeconds(3))
        cache.tick()
        assertEquals(0, commands.size)

        clock.now = clock.now.plus(Duration.ofSeconds(2))
        cache.tick()
        assertEquals(1, commands.count { it[1] == "simctl" })
    }

    @Test
    fun failedCaptureSkipsSimulator() {
        failing = second
        val cache = cache()
        cache.watch(listOf(first, second), 5)

        cache.tick()

        assertArrayEquals("jpeg of $first".toByteArray(), cache.thumbnail(first))
        assertNull(cache.thumbnail(second))
    }

    @Test
    fun forgetsSimulatorsNoLongerListed() {
        val cache = cache()
        cache.watch(listOf(first), 5)
        cache.tick()

        cache.watch(listOf(second), 5)

        assertNull(cache.thumbnail(first))
    }

    @Test
    fun failedCaptureBacksOff() {
        failing = first
        val cache = cache()
        cache.watch(listOf(first), 5)
        cache.tick()
        commands.clear()

        clock.now = clock.now.plusSeconds(10)
        cache.watch(listOf(first), 5)
        cache.tick()
        assertEquals(0, commands.size)

        clock.now = clock.now.plusSeconds(50)
        cache.watch(listOf(first), 5)
        cache.tick()
        assertEquals(1, commands.size)
    }

    @Test
    fun thumbnailIsSixtyPercentJpegOfPngCapture() {
        val cache = cache()
        cache.watch(listOf(first), 5)
        cache.tick()

        assertEquals("--type=png", commands.single { it[1] == "simctl" }[5])
        val sips = commands.single { it[0] == "/usr/bin/sips" }
        assertEquals("450", sips[sips.indexOf("--resampleWidth") + 1])
        assertEquals("jpeg", sips[sips.indexOf("format") + 1])
    }
}

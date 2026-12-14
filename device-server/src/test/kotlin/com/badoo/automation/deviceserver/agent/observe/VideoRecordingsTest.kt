package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.command.CommandResult
import com.badoo.automation.deviceserver.command.IShellCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class VideoRecordingsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val target = LeaseTarget("ref-host", "UDID-1", URI("http://127.0.0.1:43000/"))
    private val started = mutableListOf<List<String>>()
    private val execs = mutableListOf<List<String>>()
    private val process = mock<Process> {
        on { pid() } doReturn 4242L
        on { isAlive } doReturn true
        on { waitFor(any(), any()) } doAnswer {
            File(started.last().last()).writeText("mp4")
            true
        }
    }
    private val shell = mock<IShellCommand> {
        on { startProcess(any(), any(), anyOrNull(), any()) } doAnswer {
            started += it.getArgument<List<String>>(0)
            process
        }
        on { exec(any(), any(), any(), any(), anyOrNull(), any()) } doAnswer {
            execs += it.getArgument<List<String>>(0)
            CommandResult("", "", 0, pid = 1)
        }
    }
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val recordings by lazy {
        VideoRecordings(shell, ArtifactStore(tmp.root, Duration.ofDays(3), Clock.systemUTC()), Clock.systemUTC(), scheduler) { execs += listOf("SIGINT", "$it") }
    }

    @Test
    fun startRunsSimctlRecordVideoAndStopInterruptsIt() {
        val recording = recordings.start(target, Duration.ofMinutes(1))

        assertEquals(
            listOf("/usr/bin/xcrun", "simctl", "io", "UDID-1", "recordVideo", "--codec=h264", "--force"),
            started[0].dropLast(1)
        )
        val result = recordings.stop("ref-host", recording.recordingId)

        assertEquals(listOf("SIGINT", "4242"), execs.single())
        assertEquals(recording.recordingId, result.recordingId)
        assertEquals("/devices/ref-host/artifacts/${recording.recordingId}", result.url)
        assertEquals(3L, result.size)
    }

    @Test(expected = AgentException::class)
    fun secondStartWhileRecordingIsConflict() {
        recordings.start(target, Duration.ofMinutes(1))
        recordings.start(target, Duration.ofMinutes(1))
    }

    @Test
    fun capStopsTheRecordingAndStopStillReturnsIt() {
        val recording = recordings.start(target, Duration.ofMillis(10))
        scheduler.shutdown()
        scheduler.awaitTermination(5, TimeUnit.SECONDS)

        val result = recordings.stop("ref-host", recording.recordingId)

        assertEquals(1, execs.size)
        assertTrue(result.url.endsWith(recording.recordingId))
    }

    @Test(expected = AgentException::class)
    fun stopOfUnknownRecordingIsNotFound() {
        recordings.stop("ref-host", "video-nope.mp4")
    }

    @Test(expected = AgentException::class)
    fun durationAboveCapIsRejected() {
        recordings.start(target, Duration.ofMinutes(16))
    }
}

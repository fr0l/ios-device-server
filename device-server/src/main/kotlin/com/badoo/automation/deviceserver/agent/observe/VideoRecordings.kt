package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.util.Posix
import com.fasterxml.jackson.annotation.JsonProperty
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Video through `simctl io recordVideo`: works without the driver's MJPEG stream. One recording per lease at a time. */
class VideoRecordings(
    private val shell: IShellCommand,
    private val store: ArtifactStore,
    private val clock: Clock,
    private val scheduler: ScheduledExecutorService,
    private val interrupt: (pid: Long) -> Unit = { pid -> Posix.kill(pid.toInt(), Posix.SIGINT) }
) {
    data class Started(
        @get:JsonProperty("recording_id") val recordingId: String,
        @get:JsonProperty("started_at") val startedAt: Instant
    )

    data class Stopped(
        @get:JsonProperty("recording_id") val recordingId: String,
        val url: String,
        @get:JsonProperty("duration_s") val durationSeconds: Double,
        val size: Long
    )

    private class Recording(val ref: DeviceRef, val file: File, val process: Process, val startedAt: Instant) {
        @Volatile var cap: ScheduledFuture<*>? = null
        @Volatile var result: Stopped? = null
    }

    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val recordings = ConcurrentHashMap<String, Recording>()

    @Synchronized
    fun start(target: LeaseTarget, maxDuration: Duration): Started {
        if (maxDuration <= Duration.ZERO || maxDuration > MAX_DURATION) {
            invalidArgument("max_duration_s must be between 1 and ${MAX_DURATION.seconds}")
        }
        recordings.values.firstOrNull { it.ref == target.ref && it.result == null }?.let {
            throw AgentException(AgentErrorCode.Conflict, "Recording ${it.file.name} is already running on ${target.ref}")
        }
        val file = store.newFile(target.ref, "video", "mp4")
        val process = shell.startProcess(
            listOf("/usr/bin/xcrun", "simctl", "io", target.udid, "recordVideo", "--codec=h264", "--force", file.absolutePath),
            emptyMap()
        )
        val recording = Recording(target.ref, file, process, clock.instant())
        recordings[file.name] = recording
        recording.cap = scheduler.schedule({ finish(recording) }, maxDuration.toMillis(), TimeUnit.MILLISECONDS)
        return Started(file.name, recording.startedAt)
    }

    fun stop(ref: DeviceRef, recordingId: String): Stopped {
        val recording = recordings[recordingId]?.takeIf { it.ref == ref }
            ?: throw AgentException(AgentErrorCode.NotFound, "Recording $recordingId of $ref not found")
        recording.cap?.cancel(false)
        return finish(recording).also { recordings.remove(recordingId) }
    }

    private fun finish(recording: Recording): Stopped = synchronized(recording) {
        recording.result?.let { return it }
        val pid = recording.process.pid()
        // recordVideo writes the mp4 trailer only on SIGINT; an exited one may have handed its pid on
        if (recording.process.isAlive) interrupt(pid)
        if (!recording.process.waitFor(STOP_TIMEOUT.seconds, TimeUnit.SECONDS)) {
            logger.warn("recordVideo pid $pid did not stop in ${STOP_TIMEOUT.seconds} s; killing it")
            recording.process.destroyForcibly()
        }
        val duration = Duration.between(recording.startedAt, clock.instant())
        Stopped(
            recordingId = recording.file.name,
            url = store.urlPath(recording.ref, recording.file.name),
            durationSeconds = duration.toMillis() / 1000.0,
            size = recording.file.length()
        ).also { recording.result = it }
    }

    private companion object {
        val MAX_DURATION: Duration = Duration.ofMinutes(15)
        val STOP_TIMEOUT: Duration = Duration.ofSeconds(10)
    }
}

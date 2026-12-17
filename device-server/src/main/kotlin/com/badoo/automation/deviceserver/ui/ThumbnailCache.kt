package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.simctl.SimCtlException
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * JPEG thumbnails (60% of the screen)  of booted simulators for the dashboard. Captures run only while the page is watched,
 * one loop for all viewers, at most one capture per simulator at a time.
 */
class ThumbnailCache(
    private val shell: IShellCommand,
    private val dir: File,
    private val clock: Clock = Clock.systemUTC(),
    private val captures: Executor = Executors.newFixedThreadPool(4)
) : Closeable {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val frames = ConcurrentHashMap<String, ByteArray>()
    // Earliest next capture; a failure pushes it out, as each failed simctl call logs an error
    private val nextCapture = ConcurrentHashMap<String, Instant>()
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var watchedAt: Instant? = null
    @Volatile private var udids: List<String> = emptyList()
    @Volatile private var interval: Duration = Duration.ofSeconds(DEFAULT_INTERVAL_SECONDS)

    fun start() {
        dir.mkdirs()
        scheduler.scheduleWithFixedDelay(::tickSafely, 1, 1, TimeUnit.SECONDS)
    }

    /** Called on each page poll: keeps the loop running for another [IDLE] with these simulators. */
    fun watch(udids: List<String>, intervalSeconds: Int) {
        this.udids = udids
        interval = Duration.ofSeconds(intervalSeconds.toLong().coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS))
        watchedAt = clock.instant()
        frames.keys.retainAll(udids.toSet())
        nextCapture.keys.retainAll(udids.toSet())
    }

    fun thumbnail(udid: String): ByteArray? = frames[udid]

    fun fullScreenshot(udid: String): ByteArray = capture(udid, scaled = false)

    internal fun tick() {
        val now = clock.instant()
        val watched = watchedAt ?: return
        if (Duration.between(watched, now) > IDLE) return
        udids.filter { udid -> nextCapture[udid]?.isAfter(now) != true && inFlight.add(udid) }
            .forEach { udid ->
                nextCapture[udid] = now.plus(interval)
                captures.execute {
                    try {
                        frames[udid] = capture(udid, scaled = true)
                    } catch (e: Exception) {
                        nextCapture[udid] = clock.instant().plus(FAILURE_BACKOFF)
                        // A simulator may shut down between the page poll and the capture
                        logger.debug("Thumbnail of $udid failed: ${e.message}")
                    } finally {
                        inFlight.remove(udid)
                    }
                }
            }
    }

    override fun close() {
        scheduler.shutdownNow()
        (captures as? ExecutorService)?.shutdownNow()
    }

    private fun tickSafely() {
        try {
            tick()
        } catch (e: Exception) {
            // A throwing task would silently stop the schedule
            logger.error("Thumbnail loop failed", e)
        }
    }

    private fun capture(udid: String, scaled: Boolean): ByteArray {
        require(UDID.matches(udid)) { "Not a simulator UDID: $udid" }
        dir.mkdirs() // the OS may clean the temp folder while the server runs
        if (!scaled) return withTempFile(udid, ".jpg") { jpeg ->
            run(listOf("/usr/bin/xcrun", "simctl", "io", udid, "screenshot", "--type=jpeg", jpeg.absolutePath))
            jpeg.readBytes()
        }
        // Scaling a lossless capture once keeps text sharp; a JPEG capture scaled again blurs it
        return withTempFile(udid, ".png") { png ->
            withTempFile(udid, ".jpg") { jpeg ->
                run(listOf("/usr/bin/xcrun", "simctl", "io", udid, "screenshot", "--type=png", png.absolutePath))
                val width = (pngWidth(png) * THUMBNAIL_SCALE).toInt()
                run(listOf(
                    "/usr/bin/sips", "-s", "format", "jpeg", "-s", "formatOptions", "$THUMBNAIL_JPEG_QUALITY",
                    "--resampleWidth", "$width", png.absolutePath, "--out", jpeg.absolutePath
                ))
                jpeg.readBytes()
            }
        }
    }

    private fun <T> withTempFile(udid: String, suffix: String, block: (File) -> T): T {
        val file = File.createTempFile("$udid-", suffix, dir)
        try {
            return block(file)
        } finally {
            file.delete()
        }
    }

    private fun pngWidth(png: File): Int {
        val header = png.inputStream().use { it.readNBytes(PNG_WIDTH_OFFSET + 4) }
        if (header.size < PNG_WIDTH_OFFSET + 4) throw SimCtlException("Screenshot ${png.name} is not a PNG")
        return ByteBuffer.wrap(header, PNG_WIDTH_OFFSET, 4).int
    }

    private fun run(command: List<String>) {
        val result = shell.exec(command, timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("${command.first()} failed: ${result.stdErr.trim()}")
    }

    internal companion object {
        val IDLE: Duration = Duration.ofSeconds(30)
        val FAILURE_BACKOFF: Duration = Duration.ofSeconds(60)
        const val DEFAULT_INTERVAL_SECONDS = 5L
        private const val MIN_INTERVAL_SECONDS = 2L
        private const val MAX_INTERVAL_SECONDS = 60L
        private const val THUMBNAIL_SCALE = 0.6
        private const val THUMBNAIL_JPEG_QUALITY = 80
        private const val PNG_WIDTH_OFFSET = 16 // signature (8) + IHDR length and type (8)
        private val TIMEOUT: Duration = Duration.ofSeconds(20)
        private val UDID = Regex("[0-9A-Fa-f-]{36}")
    }
}

package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class CrashReport(
    val file: String,
    val time: Instant,
    val process: String?,
    @get:JsonProperty("bundle_id") val bundleId: String?,
    val exception: String?,
    val reason: String?,
    val frames: List<String>
)

/** Crash reports of one simulator from the host's DiagnosticReports (`.ips`, legacy `.crash`), newest first. */
class CrashReports(
    private val reportsDir: File,
    private val clock: Clock
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val mapper = jacksonObjectMapper()

    fun list(target: LeaseTarget, bundleId: String?, process: String?, since: Duration, limit: Int = MAX_REPORTS): List<CrashReport> {
        val oldest = clock.instant().minus(since).toEpochMilli()
        return (reportsDir.listFiles() ?: emptyArray())
            .filter { it.isFile && (it.extension == "ips" || it.extension == "crash") && it.lastModified() >= oldest }
            .sortedByDescending { it.lastModified() }
            .asSequence()
            .mapNotNull { file ->
                val text = file.readText()
                // Simulator reports carry the simulator's data path, so the udid tells which simulator crashed
                if (!text.contains(target.udid)) null else parse(file, text)
            }
            .filter { bundleId == null || it.bundleId == bundleId }
            .filter { process == null || it.process == process }
            .take(limit)
            .toList()
    }

    private fun parse(file: File, text: String): CrashReport? = try {
        if (file.extension == "ips") parseIps(file, text) else parseCrash(file, text)
    } catch (e: Exception) {
        logger.warn("Cannot parse crash report ${file.name}: ${e.message}")
        null
    }

    private fun parseIps(file: File, text: String): CrashReport {
        val header = mapper.readTree(text.substringBefore('\n'))
        val body = mapper.readTree(text.substringAfter('\n'))
        val images = body.path("usedImages").map { it.path("name").asText("?") }
        val frames = body.path("threads").firstOrNull { it.path("triggered").asBoolean(false) }
            ?.path("frames")?.mapIndexed { i, frame -> "$i ${images.getOrElse(frame.path("imageIndex").asInt(-1)) { "?" }} ${symbol(frame)}" }
            ?: emptyList()
        val exception = body.path("exception")
        return CrashReport(
            file = file.name,
            time = Instant.ofEpochMilli(file.lastModified()),
            process = body.textOrNull("procName") ?: header.textOrNull("name"),
            bundleId = header.textOrNull("bundleID"),
            exception = exception.textOrNull("type")?.let { type -> exception.textOrNull("signal")?.let { "$type ($it)" } ?: type },
            reason = body.path("termination").textOrNull("indicator") ?: body.path("termination").textOrNull("reason"),
            frames = frames.take(MAX_FRAMES)
        )
    }

    private fun symbol(frame: JsonNode): String =
        frame.textOrNull("symbol") ?: "+${frame.path("imageOffset").asLong()}"

    private fun parseCrash(file: File, text: String): CrashReport {
        val lines = text.lines()
        fun field(name: String) = lines.firstOrNull { it.startsWith("$name:") }?.substringAfter(':')?.trim()
        val frames = lines.dropWhile { !CRASHED_THREAD.matches(it.trim()) }.drop(1)
            .takeWhile { it.isNotBlank() }
            .map { it.trim().replace(WHITESPACE, " ") }
        return CrashReport(
            file = file.name,
            time = Instant.ofEpochMilli(file.lastModified()),
            process = field("Process")?.substringBefore(" ["),
            bundleId = field("Identifier"),
            exception = field("Exception Type"),
            reason = field("Termination Reason"),
            frames = frames.take(MAX_FRAMES)
        )
    }

    private fun JsonNode.textOrNull(name: String): String? = get(name)?.takeIf { it.isTextual }?.asText()

    companion object {
        private const val MAX_REPORTS = 20
        private const val MAX_FRAMES = 30
        private val CRASHED_THREAD = Regex("Thread \\d+ Crashed:")
        private val WHITESPACE = Regex("\\s+")

        fun hostReportsDir(home: File): File = File(home, "Library/Logs/DiagnosticReports")
    }
}

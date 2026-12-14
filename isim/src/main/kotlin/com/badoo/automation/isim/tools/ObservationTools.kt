package com.badoo.automation.isim.tools

import com.badoo.automation.isim.tools.ParamType.INTEGER
import com.badoo.automation.isim.tools.ParamType.STRING
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.writeBytes

internal object ObservationTools {
    private const val DEFAULT_TAIL = 100L
    private const val DEFAULT_FRAMES = 15

    val all: List<Tool> = listOf(
        Tool(
            "screenshot", listOf("screenshot"),
            "Screenshot of the simulator (scaled JPEG by default). Use for visual checks and on failures; " +
                "use `isim ax tree` for functional checks.",
            listOf(
                Param("path", STRING, "Also save the image to this file (absolute path recommended)", positional = true),
                Param("format", STRING, "jpeg (default) or png", values = listOf("jpeg", "png")),
                Param("size", STRING, "scaled (default, points) or full (native pixels)", values = listOf("scaled", "full")),
            ),
        ) { args ->
            val id = leaseId(args)
            val shot = client.screenshot(id, args.string("format") ?: "jpeg", args.string("size") ?: "scaled")
            val path = args.string("path")?.let(Path::of)?.also { it.createParentDirectories().writeBytes(shot.bytes) }
            val meta = jsonOf(
                "id" to id, "mime_type" to shot.mimeType, "bytes" to shot.bytes.size,
                "url" to shot.artifactUrl, "path" to path?.toAbsolutePath()?.toString(),
            )
            ToolResult.Image(shot.bytes, shot.mimeType, meta)
        },

        Tool(
            "record_start", listOf("record", "start"), "Start a screen recording (H.264 mp4, capped at 15 min).",
            listOf(Param("max_duration_s", INTEGER, "Stop automatically after this many seconds (max 900)", flags = listOf("--max-duration", "--max-duration-s"))),
        ) { args ->
            val id = leaseId(args)
            val started = client.startRecording(id, jsonOf("max_duration_s" to args.long("max_duration_s")))
            started.str("recording_id")?.let { state.rememberRecording(id, it) }
            ToolResult.Json(started)
        },

        Tool(
            "record_stop", listOf("record", "stop"),
            "Stop the recording; returns its url. Pass output to download the mp4 to a local file.",
            listOf(
                Param("recording_id", STRING, "Recording id; default: the last one started on this simulator"),
                Param("output", STRING, "Download the video to this file (absolute path recommended)", flags = listOf("-o", "--output")),
            ),
        ) { args ->
            val id = leaseId(args)
            val recordingId = args.string("recording_id") ?: state.lastRecording(id)
                ?: throw Args.invalid("No recording started on $id from here; pass recording_id")
            val stopped = client.stopRecording(id, recordingId)
            val output = args.string("output")?.let(Path::of)
            if (output == null) return@Tool ToolResult.Json(stopped)
            val url = stopped.str("url") ?: throw Args.invalid("Server returned no url for recording $recordingId")
            client.download(url, output)
            ToolResult.Json(JsonObject(stopped + ("path" to JsonPrimitive(output.toAbsolutePath().toString()))))
        },

        Tool(
            "app_log", listOf("app-log"), "Recent unified-log lines of an app's process. Read it when a step fails.",
            listOf(
                Param("bundle_id", STRING, "Bundle id", required = true, positional = true),
                Param("tail", INTEGER, "Last N lines (default $DEFAULT_TAIL, max 5000)"),
                Param("since", STRING, "Window like 30s, 10m, 1h (default 10m)"),
            ),
        ) { args -> ToolResult.Text(client.appLog(leaseId(args), logQuery(args) + ("bundle_id" to args.requireString("bundle_id")))) },

        Tool(
            "syslog", listOf("syslog"), "Recent simulator-wide log lines.",
            listOf(
                Param("tail", INTEGER, "Last N lines (default $DEFAULT_TAIL)"),
                Param("since", STRING, "Window like 30s, 10m, 1h (default 10m)"),
            ),
        ) { args -> ToolResult.Text(client.syslog(leaseId(args), logQuery(args))) },

        Tool(
            "crash_logs", listOf("crashes"), "Recent crash reports (newest first): exception, reason and top frames.",
            listOf(
                Param("bundle_id", STRING, "Only this app", positional = true),
                Param("since", STRING, "Window like 30m, 2h (default 60m)"),
                Param("max_frames", INTEGER, "Frames kept per report (default $DEFAULT_FRAMES)"),
            ),
        ) { args ->
            val query = listOfNotNull(args.string("bundle_id")?.let { "bundle_id" to it }, args.string("since")?.let { "since" to it }).toMap()
            val maxFrames = args.long("max_frames")?.toInt() ?: DEFAULT_FRAMES
            val reports = client.crashLogs(leaseId(args), query) as? JsonArray ?: JsonArray(emptyList())
            ToolResult.Json(JsonArray(reports.map { (it as? JsonObject)?.trimFrames(maxFrames) ?: it }))
        },
    )

    private fun logQuery(args: Args): Map<String, String> = listOfNotNull(
        "tail" to (args.long("tail") ?: DEFAULT_TAIL).toString(),
        args.string("since")?.let { "since" to it },
    ).toMap()

    private fun JsonObject.trimFrames(max: Int): JsonObject {
        val frames = this["frames"] as? JsonArray ?: return this
        return JsonObject(this + ("frames" to JsonArray(frames.take(max))))
    }
}

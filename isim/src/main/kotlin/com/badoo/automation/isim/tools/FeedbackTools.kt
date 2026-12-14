package com.badoo.automation.isim.tools

import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.tools.ParamType.STRING
import kotlinx.serialization.json.JsonObject
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal object FeedbackTools {
    val all: List<Tool> = listOf(
        Tool(
            "submit_feedback", listOf("feedback"),
            "Report a problem with this simulator service (not with the app under test): what you tried, the error, " +
                "what was missing. Then continue the task.",
            listOf(
                Param("what", STRING, "What you tried, commands/tools and errors, what went wrong", required = true, positional = true),
                Param("task", STRING, "What the user asked for"),
                Param("kind", STRING, "missing, broken, confusing or idea", values = listOf("missing", "broken", "confusing", "idea")),
                Param("impact", STRING, "blocked, worked_around or friction", values = listOf("blocked", "worked_around", "friction")),
            ),
            leaseScoped = false,
        ) { args ->
            val feedback = jsonOf(
                "what" to args.string("what"), "task" to args.string("task"),
                "kind" to args.string("kind"), "impact" to args.string("impact"),
            )
            try {
                ToolResult.Json(client.submitFeedback(feedback))
            } catch (e: ApiException) {
                if (e.code != "endpoint_unavailable") throw e
                // Until the server accepts feedback, keep it locally so nothing an agent reported is lost.
                val file = stateDir.createDirectories().resolve("feedback.jsonl")
                val record = JsonObject(jsonOf("time" to Instant.now().toString()) + feedback)
                file.writeText("$record\n", Charsets.UTF_8, CREATE, APPEND)
                ToolResult.Json(jsonOf("ok" to true, "stored" to "local", "path" to file.toString()))
            }
        },
    )
}

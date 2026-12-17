package com.badoo.automation.isim.tools

import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.tools.ParamType.BOOLEAN
import com.badoo.automation.isim.tools.ParamType.INTEGER
import com.badoo.automation.isim.tools.ParamType.STRING
import com.badoo.automation.isim.tools.ParamType.STRING_LIST
import com.badoo.automation.isim.tools.ParamType.STRING_MAP
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal object AppTools {
    val SOURCE_PARAMS = listOf(
        Param("build_id", INTEGER, "TeamCity build id of a simulator build"),
        Param("artifact_path", STRING, "Artifact path inside the build; default: the build's simulator app archive"),
        Param("url", STRING, "TeamCity artifact URL (instead of build_id)", flags = listOf("--url", "--app-url")),
        Param("app", STRING, "Local simulator app archive (.zip); uploaded to the host once, then installed by sha256"),
        Param("sha256", STRING, "Expected sha256 of the artifact; alone: an app already uploaded to the host"),
    )

    val LAUNCH_PARAMS = listOf(
        Param("bundle_id", STRING, "Bundle id to launch; default: the installed app"),
        Param("env", STRING_MAP, "Environment for the app, {KEY: value}; CLI: --env KEY=VALUE, repeatable"),
        Param("args", STRING_LIST, "Launch arguments; CLI: --arg VALUE, repeatable", flags = listOf("--arg")),
    )

    val all: List<Tool> = listOf(
        Tool(
            "artifact_resolve", listOf("artifacts"),
            "List a TeamCity build's simulator artifacts (app archive, xctestrun, test products) to pick artifact_path.",
            listOf(Param("build_id", INTEGER, "TeamCity build id", required = true, positional = true)),
            leaseScoped = false,
        ) { args -> ToolResult.Json(client.resolveArtifacts(args.requireLong("build_id"))) },

        Tool(
            "app_upload", listOf("upload"),
            "Upload a local simulator app archive (.zip) to the host unless it already has it. " +
                "Returns sha256, bundle_id, version and uploaded (false when the host had it).",
            listOf(Param("path", STRING, "App archive (.zip)", required = true, positional = true)),
            leaseScoped = false,
        ) { args -> ToolResult.Json(upload(this, Path.of(args.requireString("path")))) },

        Tool(
            "app_install", listOf("install"),
            "Install a simulator build by TeamCity build_id, artifact url, local app archive or uploaded sha256; " +
                "the host caches it by sha256. Returns bundle_id, version, sha256, cache_hit, install_ms.",
            SOURCE_PARAMS,
        ) { args -> ToolResult.Json(client.installApp(leaseId(args), requireNotNull(source(this, args, required = true)) { "source is required" })) },

        Tool("app_list", listOf("list-apps"), "List installed user apps with pid when running.") { args ->
            ToolResult.Json(client.listApps(leaseId(args)))
        },

        Tool(
            "app_launch", listOf("launch-app"),
            "Launch an app (relaunches by default). Reports running: false with exit_reason and crash when it dies at start.",
            listOf(
                Param("bundle_id", STRING, "Bundle id", required = true, positional = true),
                Param("mode", STRING, "relaunch (default) or foreground_if_running", values = listOf("relaunch", "foreground_if_running")),
                Param("crash_watch_ms", INTEGER, "How long to watch for a crash after launch, ms (default 2000, max 10000)"),
            ) + LAUNCH_PARAMS.drop(1),
        ) { args ->
            val request = JsonObject(
                launch(args) + jsonOf("mode" to args.string("mode"), "crash_watch_ms" to args.long("crash_watch_ms")),
            )
            ToolResult.Json(client.launchApp(leaseId(args), request))
        },

        Tool(
            "app_terminate", listOf("terminate-app"), "Terminate a running app.",
            listOf(Param("bundle_id", STRING, "Bundle id", required = true, positional = true)),
        ) { args -> ToolResult.Json(client.terminateApp(leaseId(args), args.requireString("bundle_id"))) },

        Tool(
            "app_uninstall", listOf("uninstall-app"), "Uninstall an app.",
            listOf(Param("bundle_id", STRING, "Bundle id", required = true, positional = true)),
        ) { args -> ToolResult.Json(client.uninstallApp(leaseId(args), args.requireString("bundle_id"))) },

        Tool(
            "open_url", listOf("open-url"), "Open a URL or deep link on the simulator.",
            listOf(Param("url", STRING, "URL or deep link", required = true, positional = true)),
        ) { args ->
            ToolResult.Json(JsonObject(client.openUrl(leaseId(args), args.requireString("url")) + ("ok" to JsonPrimitive(true))))
        },
    )

    /** `AppSource` of the contract: one of build_id, url, app (uploaded first) or sha256 alone. */
    fun source(context: ToolContext, args: Args, required: Boolean): JsonObject? {
        val buildId = args.long("build_id")
        val url = args.string("url")
        val app = args.string("app")
        if (listOfNotNull(buildId, url, app).size > 1) throw Args.invalid("Pass one of build_id, url and app")
        if (app != null) {
            if ("artifact_path" in args) throw Args.invalid("artifact_path needs build_id or url")
            val sha256 = upload(context, Path.of(app), expectedSha256 = args.string("sha256")).str("sha256")
                ?: throw ApiException("bad_response", "Server returned no sha256 for the uploaded app")
            return jsonOf("sha256" to sha256)
        }
        if (buildId == null && url == null) {
            args.string("sha256")?.let {
                if ("artifact_path" in args) throw Args.invalid("artifact_path needs build_id or url")
                return jsonOf("sha256" to it)
            }
            if (required) throw Args.invalid("Pass build_id (TeamCity build), url, app (local archive) or sha256 (uploaded app)")
            if ("artifact_path" in args) throw Args.invalid("artifact_path needs build_id or url")
            return null
        }
        return jsonOf(
            "teamcity_build_id" to buildId, "url" to url,
            "artifact_path" to args.string("artifact_path"), "sha256" to args.string("sha256"),
        )
    }

    /** Uploads [archive] unless the host already has an app with its sha256. */
    fun upload(context: ToolContext, archive: Path, expectedSha256: String? = null): JsonObject {
        if (!Files.isRegularFile(archive)) throw Args.invalid("$archive is not a file")
        val sha256 = sha256(archive)
        if (expectedSha256 != null && !expectedSha256.equals(sha256, ignoreCase = true)) {
            throw Args.invalid("$archive does not match sha256 $expectedSha256")
        }
        val existing = context.client.findApp(sha256)
        val app = existing ?: context.client.uploadApp(sha256, archive)
        return JsonObject(app + ("uploaded" to JsonPrimitive(existing == null)))
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun launch(args: Args): JsonObject = jsonOf(
        "bundle_id" to args.string("bundle_id"), "env" to args.obj("env"), "args" to args.array("args"),
    )
}

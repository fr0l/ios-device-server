package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.JsonMapper
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.agent.apps.AppService
import com.badoo.automation.deviceserver.agent.driver.KeyRequest
import com.badoo.automation.deviceserver.agent.driver.OkResult
import com.badoo.automation.deviceserver.agent.driver.PerformRequest
import com.badoo.automation.deviceserver.agent.driver.PointerRequest
import com.badoo.automation.deviceserver.agent.driver.ScrollRequest
import com.badoo.automation.deviceserver.agent.driver.SetValueRequest
import com.badoo.automation.deviceserver.agent.driver.SwipeRequest
import com.badoo.automation.deviceserver.agent.driver.TypeRequest
import com.badoo.automation.deviceserver.agent.driver.UiTreeView
import com.badoo.automation.deviceserver.agent.driver.WaitForRequest
import com.badoo.automation.deviceserver.agent.observe.ScreenshotService
import com.badoo.automation.deviceserver.agent.observe.parseSince
import com.badoo.automation.deviceserver.artifacts.AppSource
import com.badoo.automation.deviceserver.audit.auditDetail
import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration

/** Version of the agent REST contract; bump on breaking changes. */
const val AGENT_API_VERSION = "1"

private val AgentApiVersionHeader = createRouteScopedPlugin("AgentApiVersion") {
    onCall { call -> call.response.header("X-Agent-Api-Version", AGENT_API_VERSION) }
}

@JsonIgnoreProperties(ignoreUnknown = true)
private data class RecordRequest(@JsonProperty("max_duration_s") val maxDurationS: Long = 900)

@JsonIgnoreProperties(ignoreUnknown = true)
private data class BundleRequest(@JsonProperty("bundle_id") val bundleId: String)

/** Agent API (contract v1) `/artifacts` routes; mount under `route("artifacts")` with its scope check. */
fun Route.agentArtifactRoutes(agent: AgentModule) {
    install(AgentApiVersionHeader)
    get("teamcity/{build_id}") {
        val buildId = call.parameters["build_id"]?.toLongOrNull() ?: invalidArgument("build_id must be a number")
        call.respond(io { agent.artifacts.resolve(buildId) })
    }
    post("prefetch") {
        val source = call.body<AppSource>()
        call.respond(io { agent.artifacts.fetch(source) })
    }
    route("apps/{sha256}") {
        get {
            val sha256 = call.parameters["sha256"] ?: invalidArgument("sha256 missing")
            val app = io { agent.artifacts.uploaded(sha256) }
                ?: throw AgentException(AgentErrorCode.ArtifactNotFound, "App $sha256 is not on this host")
            call.respond(app)
        }
        // Raw archive body, streamed to disk; install it afterwards with {"sha256": ...} alone.
        put {
            val sha256 = call.parameters["sha256"] ?: invalidArgument("sha256 missing")
            // Refuse before reading, so the client gets the 413 instead of a reset connection.
            if ((call.request.contentLength() ?: 0) > agent.artifacts.maxUploadBytes) {
                throw AgentException(AgentErrorCode.ArtifactTooLarge, "App archive is larger than ${agent.artifacts.maxUploadBytes / (1024 * 1024)} MB")
            }
            val body = call.receiveChannel()
            val app = io { agent.artifacts.upload(sha256, body.toInputStream()) }
            call.auditDetail("artifact_sha256", app.sha256)
            call.auditDetail("bundle_id", app.bundleId)
            call.respond(app)
        }
    }
}

/** Agent API (contract v1) routes of one lease; mount in the `devices/{ref}` route, below its ownership check. */
fun Route.agentLeaseRoutes(agent: AgentModule) {
    install(AgentApiVersionHeader)

    get("screenshot") {
        val format = when (call.query("format") ?: "png") {
            "png" -> ScreenshotService.Format.Png
            "jpeg", "jpg" -> ScreenshotService.Format.Jpeg
            else -> invalidArgument("format must be png or jpeg")
        }
        val scaled = when (call.query("size") ?: "full") {
            "full" -> false
            "scaled" -> true
            else -> invalidArgument("size must be full or scaled")
        }
        val shot = io { agent.screenshots.capture(call.target(agent), format, scaled) }
        call.response.header("X-Artifact-Url", agent.store.urlPath(call.ref, shot.file.name))
        call.response.header(HttpHeaders.ContentType, shot.format.contentType)
        call.respondFile(shot.file)
    }
    post("recordings") {
        val request = call.body<RecordRequest>()
        call.respond(io { agent.recordings.start(call.target(agent), Duration.ofSeconds(request.maxDurationS)) })
    }
    post("recordings/{id}/stop") {
        val id = call.parameters["id"] ?: invalidArgument("recording id missing")
        call.respond(io { agent.recordings.stop(call.ref, id) })
    }
    // Served without the lease: artifacts outlive it until their TTL.
    get("artifacts/{name}") {
        val file = agent.store.file(call.ref, call.parameters["name"] ?: invalidArgument("name missing"))
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${file.name}\"")
        call.respondFile(file)
    }
    get("app_log") {
        val bundleId = call.query("bundle_id") ?: invalidArgument("bundle_id is required")
        val text = io {
            val target = call.target(agent)
            agent.logs.appLog(target, agent.apps.executable(target, bundleId), call.since(DEFAULT_LOG_SINCE), call.tail())
        }
        call.respondText(text, ContentType.Text.Plain)
    }
    get("syslog/tail") {
        val text = io { agent.logs.syslog(call.target(agent), call.since(DEFAULT_LOG_SINCE), call.tail()) }
        call.respondText(text, ContentType.Text.Plain)
    }
    get("crash_logs") {
        call.respond(io { agent.crashes.list(call.target(agent), call.query("bundle_id"), null, call.since(DEFAULT_CRASH_SINCE)) })
    }

    route("apps") {
        get { call.respond(io { agent.apps.list(call.target(agent)) }) }
        post("install") {
            val body = call.body<JsonNode>()
            val source: AppSource = parse(body)
            val launch = body.get("launch")?.takeUnless { it.isNull }?.let { parse<AppService.LaunchRequest>(it) }
            call.respond(io { agent.installFlow.install(call.target(agent), source, launch) })
        }
        post("launch") {
            val request = call.body<AppService.LaunchRequest>()
            call.respond(io { agent.apps.launch(call.target(agent), request) })
        }
        post("terminate") {
            val request = call.body<BundleRequest>()
            io { agent.apps.terminate(call.target(agent), request.bundleId) }
            call.respond(OkResult())
        }
        delete("{bundle_id}") {
            val bundleId = call.parameters["bundle_id"] ?: invalidArgument("bundle_id missing")
            io { agent.apps.uninstall(call.target(agent), bundleId) }
            call.respond(OkResult())
        }
    }

    route("ui") {
        get("tree") {
            val options = UiTreeView.Options(
                visibleOnly = call.query("visible_only")?.toBooleanStrictOrNull() ?: true,
                maxDepth = call.query("max_depth")?.let { it.toIntOrNull() ?: invalidArgument("max_depth must be a number") },
                maxNodes = call.query("max_nodes")?.let { it.toIntOrNull() ?: invalidArgument("max_nodes must be a number") } ?: DEFAULT_MAX_NODES,
                match = call.query("match")
            )
            val view = io { agent.interaction.tree(call.target(agent), options) }
            when (call.query("format") ?: "compact") {
                "compact" -> call.respondText(UiTreeView.compact(view), ContentType.Text.Plain)
                "json" -> call.respond(mapOf("tree" to view.root, "truncated" to view.truncated))
                else -> invalidArgument("format must be compact or json")
            }
        }
        post("tap") { call.interact<PointerRequest>(agent, agent.interaction::tap) }
        post("long_press") { call.interact<PointerRequest>(agent, agent.interaction::longPress) }
        post("type") { call.interact<TypeRequest>(agent, agent.interaction::type) }
        post("set_value") { call.interact<SetValueRequest>(agent, agent.interaction::setValue) }
        post("press_key") { call.interact<KeyRequest>(agent, agent.interaction::pressKey) }
        post("swipe") { call.interact<SwipeRequest>(agent, agent.interaction::swipe) }
        post("scroll") { call.interact<ScrollRequest>(agent, agent.interaction::scroll) }
        post("wait_for") { call.interact<WaitForRequest>(agent, agent.interaction::waitFor) }
        post("perform") { call.interact<PerformRequest>(agent, agent.interaction::perform) }
    }
}

private const val DEFAULT_MAX_NODES = 500
private const val DEFAULT_TAIL = 100
private val DEFAULT_LOG_SINCE: Duration = Duration.ofMinutes(10)
private val DEFAULT_CRASH_SINCE: Duration = Duration.ofMinutes(60)
private val mapper = JsonMapper()

// simctl, TeamCity and the driver block; keep them off the request dispatcher.
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private val ApplicationCall.ref: String get() = parameters["ref"] ?: invalidArgument("ref missing")

private fun ApplicationCall.target(agent: AgentModule): LeaseTarget = agent.targets(ref)

private fun ApplicationCall.query(name: String): String? = request.queryParameters[name]?.takeIf { it.isNotEmpty() }

private fun ApplicationCall.since(default: Duration): Duration = parseSince(query("since"), default)

private fun ApplicationCall.tail(): Int = query("tail")?.let { it.toIntOrNull() ?: invalidArgument("tail must be a number") } ?: DEFAULT_TAIL

private suspend inline fun <reified T : Any> ApplicationCall.interact(agent: AgentModule, crossinline action: (LeaseTarget, T) -> Any) {
    val request = body<T>()
    respond(io { action(target(agent), request) })
}

private suspend inline fun <reified T> ApplicationCall.body(): T {
    val node = try {
        withContext(Dispatchers.IO) { mapper.readTree(request.receiveChannel().toInputStream()) }
    } catch (e: JsonProcessingException) {
        invalidArgument("Request body is not valid JSON")
    }
    return if (T::class == JsonNode::class) node as T else parse(node)
}

private inline fun <reified T> parse(node: JsonNode): T = try {
    mapper.fromJson(node)
} catch (e: Exception) {
    invalidArgument("Invalid request: ${e.message?.lineSequence()?.first()}")
}

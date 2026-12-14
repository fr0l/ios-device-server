package com.badoo.automation.deviceserver.agent.driver

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.time.Duration

/** [UiDriver] over the DeviceAgent HTTP API (`/1.0/tree_current`, `/1.0/gesture`, `/1.0/home`). */
class DeviceAgentDriver(endpoint: URI, http: OkHttpClient) : UiDriver {
    private val base: HttpUrl = endpoint.toString().toHttpUrl()
    private val client = http
    private val mapper = jacksonObjectMapper()

    override fun tree(): UiElement = parse(call(get("1.0/tree_current")))

    override fun tap(point: Point, duration: Duration) {
        val options = if (duration.isZero) emptyMap() else mapOf("duration" to duration.toMillis() / 1000.0)
        gesture("touch", options, mapOf("coordinate" to mapOf("x" to point.x, "y" to point.y)))
    }

    override fun drag(from: Point, to: Point, duration: Duration) = gesture(
        "drag", mapOf("duration" to duration.toMillis() / 1000.0),
        mapOf("coordinates" to listOf(listOf(from.x, from.y), listOf(to.x, to.y)))
    )

    override fun typeText(text: String) = gesture("enter_text", mapOf("string" to text), emptyMap())

    override fun clearText() = gesture("clear_text", emptyMap(), emptyMap())

    override fun pressHome() {
        call(post("1.0/home", emptyMap<String, Any>()))
    }

    // The driver's error text may echo typed text, so it goes to details (returned) and never into the logged message.
    private fun gesture(name: String, options: Map<String, Any>, specifiers: Map<String, Any>) {
        val reply = call(post("1.0/gesture", mapOf("gesture" to name, "options" to options, "specifiers" to specifiers)))
        reply.get("error")?.asText()?.let {
            throw AgentException(AgentErrorCode.DriverError, "DeviceAgent $name failed", mapOf("driver_error" to it))
        }
    }

    private fun url(path: String): HttpUrl = checkNotNull(base.resolve(path)) { "Bad driver path $path" }

    private fun get(path: String) = Request.Builder().url(url(path)).get().build()

    private fun post(path: String, body: Any) = Request.Builder().url(url(path))
        .post(mapper.writeValueAsString(body).toRequestBody(JSON)).build()

    private fun call(request: Request): JsonNode {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    throw AgentException(
                        AgentErrorCode.DriverError, "DeviceAgent answered HTTP ${response.code}", mapOf("driver_error" to body.take(MAX_ERROR))
                    )
                }
                return mapper.readTree(body)
            }
        } catch (e: IOException) {
            throw AgentException(
                AgentErrorCode.DriverUnavailable, "UI driver at ${base.port} does not answer: ${e.message}",
                mapOf("hint" to "Create the lease from an interactive pool (POST /pool {\"profile\":\"interactive\"}) or with use_wda: true"),
                e
            )
        }
    }

    private fun parse(node: JsonNode): UiElement {
        val rect = node.path("rect")
        val hit = node.get("hit_point")?.takeIf { it.isObject }
        return UiElement(
            type = node.path("type").asText("Other"),
            label = node.text("label") ?: node.text("title"),
            identifier = node.text("id"),
            value = node.text("value"),
            placeholder = node.text("placeholder"),
            frame = Frame(rect.path("x").asDouble(), rect.path("y").asDouble(), rect.path("width").asDouble(), rect.path("height").asDouble()),
            enabled = node.path("enabled").asBoolean(true),
            selected = node.path("selected").asBoolean(false),
            focused = node.path("has_keyboard_focus").asBoolean(false),
            visible = node.path("hitable").asBoolean(true),
            hitPoint = hit?.let { Point(it.path("x").asDouble(-1.0), it.path("y").asDouble(-1.0)) },
            children = node.path("children").map(::parse)
        )
    }

    private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_ERROR = 300
    }
}

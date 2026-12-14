package com.badoo.automation.deviceserver.agent.driver

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode

/** Tap or long press: a selector, or `x`/`y` in points. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PointerRequest(
    val identifier: String? = null,
    val label: String? = null,
    val type: String? = null,
    val index: Int = 0,
    @JsonProperty("visible_only") val visibleOnly: Boolean = true,
    val x: Double? = null,
    val y: Double? = null,
    @JsonProperty("duration_ms") val durationMs: Long? = null,
    @JsonProperty("scroll_search") val scrollSearch: Boolean = false,
    @JsonProperty("timeout_s") val timeoutS: Double = 0.0
) {
    val selector get() = Selector(identifier, label, type, index, visibleOnly)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class TypeRequest(val text: String, @JsonProperty("require_focus") val requireFocus: Boolean = true)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SetValueRequest(
    val identifier: String? = null,
    val label: String? = null,
    val type: String? = null,
    val index: Int = 0,
    val focused: Boolean = false,
    val value: String
) {
    val selector get() = Selector(identifier, label, type, index)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class KeyRequest(val key: String)

@JsonIgnoreProperties(ignoreUnknown = true)
data class SwipeRequest(val from: Point, val to: Point, @JsonProperty("duration_ms") val durationMs: Long = 300)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ScrollRequest(val direction: String, val amount: Double = 0.5, val from: Point? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WaitForRequest(
    val identifier: String? = null,
    val label: String? = null,
    val type: String? = null,
    val index: Int = 0,
    @JsonProperty("visible_only") val visibleOnly: Boolean = true,
    val gone: Boolean = false,
    @JsonProperty("timeout_s") val timeoutS: Double = 10.0
) {
    val selector get() = Selector(identifier, label, type, index, visibleOnly)
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SleepRequest(val ms: Long)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PerformRequest(val actions: List<JsonNode>, @JsonProperty("stop_on_error") val stopOnError: Boolean = true)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class PointerResult(val ok: Boolean, val x: Double, val y: Double, val element: String? = null)

data class TextResult(val ok: Boolean, @get:JsonProperty("text_length") val textLength: Int)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class WaitResult(val ok: Boolean, @get:JsonProperty("waited_ms") val waitedMs: Long, val element: String? = null)

data class OkResult(val ok: Boolean = true)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class StepError(val code: String, val message: String?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class StepResult(val step: Int, val action: String, val ok: Boolean, val ms: Long, val result: Any? = null, val error: StepError? = null)

data class PerformResult(val ok: Boolean, val steps: List<StepResult>)

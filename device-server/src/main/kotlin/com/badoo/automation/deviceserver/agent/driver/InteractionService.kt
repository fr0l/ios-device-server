package com.badoo.automation.deviceserver.agent.driver

import com.badoo.automation.deviceserver.JsonMapper
import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.fasterxml.jackson.databind.JsonNode
import java.time.Duration

/** Interaction calls of the agent API on top of a [UiDriver]: selectors, waits, scroll search and batched perform. */
class InteractionService(
    private val driverFor: (LeaseTarget) -> UiDriver,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleep: (millis: Long) -> Unit = Thread::sleep
) {
    private val mapper = JsonMapper()

    fun tree(target: LeaseTarget, options: UiTreeView.Options): UiTreeView.View {
        if (options.maxNodes !in 1..MAX_NODES) invalidArgument("max_nodes must be between 1 and $MAX_NODES")
        return UiTreeView.view(driverFor(target).tree(), options)
    }

    fun tap(target: LeaseTarget, request: PointerRequest): PointerResult = pointer(target, request, Duration.ZERO)

    fun longPress(target: LeaseTarget, request: PointerRequest): PointerResult {
        val duration = Duration.ofMillis(request.durationMs ?: DEFAULT_LONG_PRESS_MS)
        if (duration > MAX_LONG_PRESS || duration.isNegative) invalidArgument("duration_ms must be between 0 and ${MAX_LONG_PRESS.toMillis()}")
        return pointer(target, request, duration)
    }

    fun type(target: LeaseTarget, request: TypeRequest): TextResult {
        val driver = driverFor(target)
        if (request.requireFocus && driver.tree().flatten().none { it.focused }) {
            invalidArgument("No element has keyboard focus; tap a text field first or pass require_focus: false")
        }
        driver.typeText(request.text)
        return TextResult(ok = true, textLength = request.text.length)
    }

    fun setValue(target: LeaseTarget, request: SetValueRequest): TextResult {
        val driver = driverFor(target)
        val root = driver.tree()
        val element = if (request.focused) {
            root.flatten().firstOrNull { it.focused } ?: invalidArgument("No element has keyboard focus")
        } else {
            request.selector.requireValid().let { selector -> selector.find(root) ?: throw notFound(selector, root) }
        }
        if (!element.focused) driver.tap(element.tapPoint)
        driver.clearText()
        driver.typeText(request.value)
        return TextResult(ok = true, textLength = request.value.length)
    }

    fun pressKey(target: LeaseTarget, request: KeyRequest): OkResult {
        val driver = driverFor(target)
        when (val key = request.key.lowercase()) {
            "home" -> driver.pressHome()
            else -> driver.typeText(KEYS[key] ?: throw AgentException(
                AgentErrorCode.UnsupportedKey, "Key '${request.key}' is not supported", mapOf("supported" to SUPPORTED_KEYS)
            ))
        }
        return OkResult()
    }

    fun swipe(target: LeaseTarget, request: SwipeRequest): OkResult {
        if (request.durationMs !in 1..MAX_SWIPE_MS) invalidArgument("duration_ms must be between 1 and $MAX_SWIPE_MS")
        driverFor(target).drag(request.from, request.to, Duration.ofMillis(request.durationMs))
        return OkResult()
    }

    fun scroll(target: LeaseTarget, request: ScrollRequest): OkResult {
        scroll(driverFor(target), request)
        return OkResult()
    }

    fun waitFor(target: LeaseTarget, request: WaitForRequest): WaitResult {
        if (request.timeoutS !in 0.0..MAX_WAIT_S) invalidArgument("timeout_s must be between 0 and $MAX_WAIT_S")
        val selector = request.selector.requireValid()
        val driver = driverFor(target)
        val started = nanoTime()
        val deadline = started + Duration.ofMillis((request.timeoutS * 1000).toLong()).toNanos()
        while (true) {
            val found = selector.find(driver.tree())
            val waited = Duration.ofNanos(nanoTime() - started).toMillis()
            if (request.gone && found == null) return WaitResult(true, waited)
            if (!request.gone && found != null) return WaitResult(true, waited, found.compactLine())
            if (nanoTime() >= deadline) {
                throw AgentException(
                    AgentErrorCode.Timeout,
                    "$selector ${if (request.gone) "still present" else "not found"} after ${request.timeoutS} s",
                    mapOf("waited_ms" to waited)
                )
            }
            sleep(POLL_MS)
        }
    }

    fun perform(target: LeaseTarget, request: PerformRequest): PerformResult {
        if (request.actions.size !in 1..MAX_ACTIONS) invalidArgument("actions must hold 1 to $MAX_ACTIONS items")
        val steps = mutableListOf<StepResult>()
        val deadline = nanoTime() + MAX_PERFORM.toNanos()
        for ((step, action) in request.actions.withIndex()) {
            val name = action.path("action").asText("")
            if (nanoTime() >= deadline) {
                steps += StepResult(step, name, ok = false, ms = 0, error = StepError(AgentErrorCode.Timeout.code, "perform exceeded ${MAX_PERFORM.seconds} s"))
                break
            }
            val started = nanoTime()
            val outcome = runCatching { runAction(target, name, action) }
            val ms = Duration.ofNanos(nanoTime() - started).toMillis()
            val error = outcome.exceptionOrNull()
            steps += if (error == null) {
                StepResult(step, name, ok = true, ms = ms, result = outcome.getOrNull())
            } else {
                StepResult(step, name, ok = false, ms = ms, error = StepError((error as? AgentException)?.errorCode?.code ?: "internal", error.message))
            }
            if (error != null && request.stopOnError) break
        }
        return PerformResult(ok = steps.size == request.actions.size && steps.all { it.ok }, steps = steps)
    }

    private fun runAction(target: LeaseTarget, name: String, action: JsonNode): Any = when (name) {
        "tap" -> tap(target, parse(action))
        "long_press" -> longPress(target, parse(action))
        "type" -> type(target, parse(action))
        "set_value" -> setValue(target, parse(action))
        "press_key" -> pressKey(target, parse(action))
        "swipe" -> swipe(target, parse(action))
        "scroll" -> scroll(target, parse(action))
        "wait_for" -> waitFor(target, parse(action))
        "sleep" -> parse<SleepRequest>(action).ms.also {
            if (it !in 0..MAX_SLEEP_MS) invalidArgument("sleep ms must be between 0 and $MAX_SLEEP_MS")
            sleep(it)
        }.let { OkResult() }
        else -> invalidArgument("Unknown action '$name'")
    }

    private inline fun <reified T> parse(node: JsonNode): T = try {
        mapper.fromJson(node)
    } catch (e: Exception) {
        invalidArgument("Invalid ${node.path("action").asText()} action: ${e.message?.lineSequence()?.first()}")
    }

    private fun pointer(target: LeaseTarget, request: PointerRequest, duration: Duration): PointerResult {
        val driver = driverFor(target)
        if (request.x != null && request.y != null) {
            driver.tap(Point(request.x, request.y), duration)
            return PointerResult(true, request.x, request.y)
        }
        if (request.x != null || request.y != null) invalidArgument("Give both x and y")
        val selector = request.selector.requireValid()
        if (request.timeoutS > 0) waitFor(target, WaitForRequest(selector.identifier, selector.label, selector.type, selector.index, selector.visibleOnly, timeoutS = request.timeoutS))
        val element = locate(driver, selector, request.scrollSearch)
        val point = element.tapPoint
        driver.tap(point, duration)
        return PointerResult(true, point.x, point.y, element.compactLine())
    }

    private fun locate(driver: UiDriver, selector: Selector, scrollSearch: Boolean): UiElement {
        var root = driver.tree()
        selector.find(root)?.let { return it }
        if (scrollSearch) {
            val deadline = nanoTime() + SCROLL_SEARCH.toNanos()
            while (nanoTime() < deadline) {
                scroll(driver, ScrollRequest("down"), root)
                val next = driver.tree()
                selector.find(next)?.let { return it }
                if (next == root) break // the list did not move: its end is reached
                root = next
            }
        }
        throw notFound(selector, root)
    }

    private fun scroll(driver: UiDriver, request: ScrollRequest, knownRoot: UiElement? = null) {
        if (request.amount <= 0.0 || request.amount > 1.0) invalidArgument("amount must be in (0, 1]")
        val screen = (knownRoot ?: driver.tree()).frame
        if (screen.width < 2 || screen.height < 2) {
            throw AgentException(AgentErrorCode.DriverError, "No foreground app to scroll (screen frame ${screen.width}x${screen.height})")
        }
        val from = request.from ?: screen.center
        val dy = screen.height * request.amount
        val dx = screen.width * request.amount
        // direction names where the hidden content is; the finger moves the other way
        val to = when (request.direction.lowercase()) {
            "down" -> Point(from.x, from.y - dy)
            "up" -> Point(from.x, from.y + dy)
            "right" -> Point(from.x - dx, from.y)
            "left" -> Point(from.x + dx, from.y)
            else -> invalidArgument("direction must be up, down, left or right")
        }
        driver.drag(from, Point(to.x.coerceIn(1.0, screen.width - 1), to.y.coerceIn(1.0, screen.height - 1)), SCROLL_DURATION)
    }

    private fun notFound(selector: Selector, root: UiElement) = AgentException(
        AgentErrorCode.SelectorNotFound, "No element matches $selector", mapOf("candidates" to selector.candidates(root))
    )

    private companion object {
        const val MAX_NODES = 5000
        const val MAX_ACTIONS = 50
        const val MAX_SLEEP_MS = 10_000L
        const val MAX_SWIPE_MS = 10_000L
        const val MAX_WAIT_S = 60.0
        const val POLL_MS = 250L
        const val DEFAULT_LONG_PRESS_MS = 1000L
        val MAX_LONG_PRESS: Duration = Duration.ofSeconds(10)
        val SCROLL_SEARCH: Duration = Duration.ofSeconds(10)
        val MAX_PERFORM: Duration = Duration.ofSeconds(120)
        val SCROLL_DURATION: Duration = Duration.ofMillis(300)
        // XCUIKeyboardKey values that typeText turns into key presses
        val KEYS = mapOf(
            "return" to "\n", "enter" to "\n", "backspace" to "\b", "delete" to "\b",
            "tab" to "\t", "escape" to "\u001b", "space" to " "
        )
        val SUPPORTED_KEYS = KEYS.keys.sorted() + "home"
    }
}

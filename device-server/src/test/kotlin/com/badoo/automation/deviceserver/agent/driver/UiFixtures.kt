package com.badoo.automation.deviceserver.agent.driver

internal fun el(
    type: String, label: String? = null, id: String? = null, y: Double = 0.0, visible: Boolean = true,
    focused: Boolean = false, children: List<UiElement> = emptyList()
) = UiElement(
    type = type, label = label, identifier = id, frame = Frame(0.0, y, 100.0, 20.0), visible = visible,
    focused = focused, children = children
)

internal fun screen(vararg children: UiElement) =
    UiElement(type = "Application", label = "MyApp", frame = Frame(0.0, 0.0, 400.0, 800.0), children = children.toList())

/** Scripted driver: [trees] are returned in turn (the last one repeats); actions are recorded. */
internal class FakeDriver(vararg trees: UiElement) : UiDriver {
    private val queue = ArrayDeque(trees.toList())
    val actions = mutableListOf<String>()

    override fun tree(): UiElement = if (queue.size > 1) queue.removeFirst() else queue.first()
    override fun tap(point: Point, duration: java.time.Duration) { actions += "tap ${point.x},${point.y} ${duration.toMillis()}" }
    override fun drag(from: Point, to: Point, duration: java.time.Duration) { actions += "drag ${from.x},${from.y}->${to.x},${to.y}" }
    override fun typeText(text: String) { actions += "type ${text.length}" }
    override fun clearText() { actions += "clear" }
    override fun pressHome() { actions += "home" }
}

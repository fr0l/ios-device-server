package com.badoo.automation.deviceserver.agent.driver

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude

data class Point(val x: Double, val y: Double)

data class Frame(val x: Double, val y: Double, val width: Double, val height: Double) {
    @get:JsonIgnore val center: Point get() = Point(x + width / 2, y + height / 2)
}

/** One accessibility element of the foreground app, in points. */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
data class UiElement(
    val type: String,
    val label: String? = null,
    val identifier: String? = null,
    val value: String? = null,
    val placeholder: String? = null,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val frame: Frame,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val enabled: Boolean = true,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val selected: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val focused: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val visible: Boolean = true,
    @get:JsonIgnore val hitPoint: Point? = null,
    val children: List<UiElement> = emptyList()
) {
    /** Where a tap lands: the driver's hit point when it has one, else the frame centre. */
    @get:JsonIgnore val tapPoint: Point get() = hitPoint?.takeIf { it.x >= 0 && it.y >= 0 } ?: frame.center

    /** This element and all descendants, parents first. */
    fun flatten(): Sequence<UiElement> = sequence {
        yield(this@UiElement)
        children.forEach { yieldAll(it.flatten()) }
    }

    /** One line: `Button 'Log in' id=login value='x' (16,600 343x50) [disabled] [selected] [focused]`. */
    fun compactLine(): String = buildString {
        append(type)
        label?.takeIf { it.isNotEmpty() }?.let { append(" '").append(it.oneLine()).append('\'') }
        identifier?.takeIf { it.isNotEmpty() }?.let { append(" id=").append(it) }
        value?.takeIf { it.isNotEmpty() }?.let { append(" value='").append(it.oneLine()).append('\'') }
        placeholder?.takeIf { it.isNotEmpty() && value.isNullOrEmpty() }?.let { append(" placeholder='").append(it.oneLine()).append('\'') }
        append(" (").append(frame.x.fmt()).append(',').append(frame.y.fmt()).append(' ')
            .append(frame.width.fmt()).append('x').append(frame.height.fmt()).append(')')
        if (!enabled) append(" [disabled]")
        if (selected) append(" [selected]")
        if (focused) append(" [focused]")
    }

    private fun String.oneLine() = replace('\n', ' ').take(MAX_TEXT)

    private fun Double.fmt(): String = if (this % 1.0 == 0.0) toLong().toString() else "%.1f".format(this)

    private companion object {
        const val MAX_TEXT = 120
    }
}

package com.badoo.automation.deviceserver.agent.driver

import com.badoo.automation.deviceserver.errors.invalidArgument

/** Element selector: identifier (exact), label (exact, then case-insensitive contains), type; [index] among matches. */
data class Selector(
    val identifier: String? = null,
    val label: String? = null,
    val type: String? = null,
    val index: Int = 0,
    val visibleOnly: Boolean = true
) {
    val isEmpty: Boolean get() = identifier == null && label == null && type == null

    fun requireValid(): Selector {
        if (isEmpty) invalidArgument("Give identifier, label or type")
        if (index < 0) invalidArgument("index must not be negative")
        return this
    }

    fun find(root: UiElement): UiElement? {
        val pool = root.flatten().filter { !visibleOnly || it.visible }.filter(::matchesIdAndType).toList()
        val exact = pool.filter { label == null || it.label == label }
        val matches = exact.ifEmpty { if (label == null) exact else pool.filter { it.label?.contains(label, ignoreCase = true) == true } }
        return matches.getOrNull(index)
    }

    /** Labelled or identified elements to show when nothing matched. */
    fun candidates(root: UiElement): List<String> = root.flatten()
        .filter { (!visibleOnly || it.visible) && (!it.label.isNullOrEmpty() || !it.identifier.isNullOrEmpty()) }
        .map { it.compactLine() }
        .take(MAX_CANDIDATES)
        .toList()

    override fun toString(): String = listOfNotNull(
        identifier?.let { "identifier=$it" }, label?.let { "label='$it'" }, type?.let { "type=$it" }, "index=$index".takeIf { index > 0 }
    ).joinToString(" ")

    private fun matchesIdAndType(e: UiElement) =
        (identifier == null || e.identifier == identifier) && (type == null || e.type.equals(type, ignoreCase = true))

    private companion object {
        const val MAX_CANDIDATES = 10
    }
}

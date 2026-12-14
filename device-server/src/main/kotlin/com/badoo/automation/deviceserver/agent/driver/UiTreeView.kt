package com.badoo.automation.deviceserver.agent.driver

/** Agent-sized views of a tree: filters, node cap and the one-line-per-element compact text. */
object UiTreeView {
    data class Options(val visibleOnly: Boolean = true, val maxDepth: Int? = null, val maxNodes: Int = 500, val match: String? = null)

    class View(val root: UiElement?, val truncated: Int)

    fun view(root: UiElement, options: Options): View {
        val filtered = filter(root, options, depth = 0) ?: return View(null, 0)
        var budget = options.maxNodes
        val total = filtered.flatten().count()
        val limited = limit(filtered) { budget-- > 0 }
        return View(limited, (total - options.maxNodes).coerceAtLeast(0))
    }

    /** Elements without label, identifier or value that only group others are skipped; their children move up. */
    fun compact(view: View): String = buildString {
        view.root?.let { appendCompact(it, 0) }
        if (view.truncated > 0) append("… truncated ${view.truncated} elements\n")
    }.trimEnd()

    private fun StringBuilder.appendCompact(element: UiElement, depth: Int) {
        val shown = !isBareGroup(element)
        if (shown) append("  ".repeat(depth)).append(element.compactLine()).append('\n')
        element.children.forEach { appendCompact(it, if (shown) depth + 1 else depth) }
    }

    private fun isBareGroup(e: UiElement) =
        e.type == "Other" && e.label.isNullOrEmpty() && e.identifier.isNullOrEmpty() && e.value.isNullOrEmpty()

    // Returns null when neither the element nor any descendant survives; an invisible parent keeps visible children.
    private fun filter(element: UiElement, options: Options, depth: Int): UiElement? {
        val children = if (options.maxDepth != null && depth >= options.maxDepth) emptyList()
        else element.children.mapNotNull { filter(it, options, depth + 1) }
        val keepSelf = (!options.visibleOnly || element.visible || depth == 0) && matches(element, options.match)
        return if (keepSelf || children.isNotEmpty()) element.copy(children = children) else null
    }

    private fun matches(element: UiElement, match: String?): Boolean =
        match.isNullOrEmpty() ||
            element.identifier?.contains(match, ignoreCase = true) == true ||
            element.label?.contains(match, ignoreCase = true) == true

    private fun limit(element: UiElement, take: () -> Boolean): UiElement? {
        if (!take()) return null
        val children = mutableListOf<UiElement>()
        for (child in element.children) {
            children += limit(child, take) ?: break
        }
        return element.copy(children = children)
    }
}

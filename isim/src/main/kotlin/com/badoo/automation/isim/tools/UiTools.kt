package com.badoo.automation.isim.tools

import com.badoo.automation.isim.client.UiAction
import com.badoo.automation.isim.tools.ParamType.BOOLEAN
import com.badoo.automation.isim.tools.ParamType.INTEGER
import com.badoo.automation.isim.tools.ParamType.NUMBER
import com.badoo.automation.isim.tools.ParamType.OBJECT_LIST
import com.badoo.automation.isim.tools.ParamType.POINT
import com.badoo.automation.isim.tools.ParamType.STRING
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.readText

internal object UiTools {
    private const val DEFAULT_MAX_NODES = 300L

    private val SELECTOR_PARAMS = listOf(
        Param("identifier", STRING, "Accessibility identifier, exact (preferred)", flags = listOf("--ax-unique-id", "--identifier")),
        Param("label", STRING, "Accessibility label: exact, then case-insensitive contains", flags = listOf("--ax-label", "--label")),
        Param("type", STRING, "Element type, e.g. Button, TextField, Cell"),
        Param("index", INTEGER, "0-based index among matches (default 0)"),
    )

    val all: List<Tool> = listOf(
        Tool(
            "ax_tree", listOf("ax", "tree"),
            "Read the foreground app's accessibility tree. Compact: one line per element " +
                "\"Type 'label' id=identifier value='' (x,y wxh) [flags]\". Read it before acting and after every action.",
            listOf(
                Param("format", STRING, "compact (default) or json", values = listOf("compact", "json")),
                Param("match", STRING, "Keep elements whose id or label contains this text, plus their ancestors"),
                Param("visible_only", BOOLEAN, "Only visible elements (default true)"),
                Param("max_nodes", INTEGER, "Truncate after this many elements (default $DEFAULT_MAX_NODES)"),
                Param("max_depth", INTEGER, "Cut deeper levels"),
            ),
        ) { args ->
            val format = args.string("format") ?: "compact"
            val query = listOfNotNull(
                "format" to format,
                "visible_only" to (args.boolean("visible_only") ?: true).toString(),
                "max_nodes" to (args.long("max_nodes") ?: DEFAULT_MAX_NODES).toString(),
                args.long("max_depth")?.let { "max_depth" to it.toString() },
                args.string("match")?.let { "match" to it },
            ).toMap()
            val tree = client.uiTree(leaseId(args), query)
            if (format == "json") ToolResult.Json(Json.parseToJsonElement(tree)) else ToolResult.Text(tree)
        },

        Tool(
            "ax_tap", listOf("ax", "tap"),
            "Tap an element by identifier (preferred), then label, then type+index; scrolls it into view. " +
                "scroll_search pages down to find lazily created rows (~10 s). On selector_not_found read details.candidates.",
            SELECTOR_PARAMS + listOf(
                Param("scroll_search", BOOLEAN, "Scroll to find rows not yet in the tree"),
                Param("timeout_s", NUMBER, "Wait up to this long for the element to appear"),
            ),
        ) { args -> ui(args, UiAction.TAP, selector(args, required = true) + pick(args, "scroll_search", "timeout_s")) },

        Tool(
            "ax_set_value", listOf("ax", "set-value"),
            "Set a field's value verbatim, without key events (may not update SwiftUI state; prefer `isim type`).",
            listOf(
                Param("value", STRING, "Value", required = true, positional = true),
                Param("focused", BOOLEAN, "Target the focused element instead of a selector"),
            ) + SELECTOR_PARAMS,
        ) { args ->
            val target = if (args.boolean("focused") == true) jsonOf("focused" to true) else selector(args, required = true)
            ui(args, UiAction.SET_VALUE, target + pick(args, "value"))
        },

        Tool(
            "ax_wait_for", listOf("ax", "wait-for"),
            "Wait until an element appears (or is gone with gone=true). Use instead of sleeping after taps that navigate or load.",
            SELECTOR_PARAMS + listOf(
                Param("gone", BOOLEAN, "Wait until nothing matches"),
                Param("timeout_s", NUMBER, "Timeout in seconds (default 10, max 60)", flags = listOf("--timeout", "--timeout-s")),
            ),
        ) { args -> ui(args, UiAction.WAIT_FOR, selector(args, required = true) + pick(args, "gone", "timeout_s")) },

        Tool(
            "tap", listOf("tap"), "Tap at coordinates in points (from the tree's frames). Last resort after ax_tap.",
            listOf(
                Param("x", NUMBER, "X in points", required = true, positional = true),
                Param("y", NUMBER, "Y in points", required = true, positional = true),
            ),
        ) { args -> ui(args, UiAction.TAP, pick(args, "x", "y")) },

        Tool(
            "long_press", listOf("long-press"), "Long-press at coordinates in points.",
            listOf(
                Param("x", NUMBER, "X in points", required = true, positional = true),
                Param("y", NUMBER, "Y in points", required = true, positional = true),
                Param("duration_ms", INTEGER, "Press duration (default 1000)", flags = listOf("--duration", "--duration-ms")),
            ),
        ) { args -> ui(args, UiAction.LONG_PRESS, pick(args, "x", "y", "duration_ms")) },

        Tool(
            "type_text", listOf("type"),
            "Type text with real key events into the focused field (tap the field first). Result has text_length only.",
            listOf(
                Param("text", STRING, "Text to type", required = true, positional = true),
                Param("require_focus", BOOLEAN, "Fail when no field has focus (default true)"),
            ),
        ) { args -> ui(args, UiAction.TYPE, pick(args, "text", "require_focus")) },

        Tool(
            "press_key", listOf("press-key"), "Press a key: return, backspace, delete, tab, escape, space, home.",
            listOf(Param("key", STRING, "Key name", required = true, positional = true)),
        ) { args -> ui(args, UiAction.PRESS_KEY, pick(args, "key")) },

        Tool(
            "swipe", listOf("swipe"), "Drag from one point to another (points).",
            listOf(
                Param("from", POINT, "Start {x, y}; CLI: x,y", required = true),
                Param("to", POINT, "End {x, y}; CLI: x,y", required = true),
                Param("duration_ms", INTEGER, "Drag duration (default 300)", flags = listOf("--duration", "--duration-ms")),
            ),
        ) { args -> ui(args, UiAction.SWIPE, pick(args, "from", "to", "duration_ms")) },

        Tool(
            "scroll", listOf("scroll"), "Scroll content: direction is where new content comes from (down = see content below).",
            listOf(
                Param("direction", STRING, "up, down, left or right", required = true, positional = true,
                    values = listOf("up", "down", "left", "right")),
                Param("amount", NUMBER, "Fraction of the screen (default 0.5)"),
                Param("from", POINT, "Start point {x, y} (default: screen centre); CLI: x,y", flags = listOf("--from", "--coordinate")),
            ),
        ) { args -> ui(args, UiAction.SCROLL, pick(args, "direction", "amount", "from")) },

        Tool(
            "perform", listOf("perform"),
            "Run up to 50 actions server-side in order with exact timing; stops at the first error by default. Action: " +
                "{\"action\": tap|long_press|type|set_value|press_key|swipe|scroll|wait_for|sleep, ...same fields as the tool}; " +
                "sleep takes {ms}.",
            listOf(
                Param("actions", OBJECT_LIST, "Actions; CLI: --action JSON, repeatable", flags = listOf("--action")),
                Param("stop_on_error", BOOLEAN, "Stop at the first failing step (default true)"),
                Param("file", STRING, "JSON file with an array of actions"),
            ),
        ) { args ->
            val actions = args.array("actions") ?: args.string("file")?.let { Json.parseToJsonElement(Path.of(it).readText()) as? JsonArray }
                ?: throw Args.invalid("Pass actions (or --file with a JSON array)")
            ui(args, UiAction.PERFORM, jsonOf("actions" to actions) + pick(args, "stop_on_error"))
        },
    )

    private fun ToolContext.ui(args: Args, action: UiAction, request: Map<String, kotlinx.serialization.json.JsonElement>) =
        ToolResult.Json(client.ui(leaseId(args), action, JsonObject(request)))

    private fun selector(args: Args, required: Boolean): JsonObject {
        val selector = pick(args, "identifier", "label", "type", "index")
        if (required && selector.keys.none { it != "index" }) throw Args.invalid("Pass identifier, label or type")
        return selector
    }

    private fun pick(args: Args, vararg names: String): JsonObject =
        JsonObject(names.mapNotNull { name -> args.element(name)?.let { name to it } }.toMap())
}

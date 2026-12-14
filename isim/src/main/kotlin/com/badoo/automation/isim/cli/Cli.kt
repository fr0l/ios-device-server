package com.badoo.automation.isim.cli

import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.tools.Args
import com.badoo.automation.isim.tools.Param
import com.badoo.automation.isim.tools.ParamType
import com.badoo.automation.isim.tools.Tool
import com.badoo.automation.isim.tools.ToolContext
import com.badoo.automation.isim.tools.ToolResult
import com.badoo.automation.isim.tools.jsonOf
import com.badoo.automation.isim.tools.str
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.writeBytes

/** `isim <command> [args]`: the CLI transport of the tool contract. */
internal class Cli(
    private val tools: List<Tool>,
    private val version: String,
    private val contextFactory: (urlOverride: String?) -> ToolContext,
    private val out: PrintStream,
    private val err: PrintStream,
    private val workDir: Path = Path.of(""),
) {
    fun run(argv: List<String>): Int {
        val global = try {
            GlobalOptions.parse(argv)
        } catch (e: UsageException) {
            return usageError(e.message)
        }
        if (global.version) {
            out.println("isim $version")
            return OK
        }
        val tokens = global.rest.dropWhile { it == "ios" }
        if (tokens.isEmpty()) {
            printHelp()
            return if (global.help) OK else USAGE
        }
        val tool = tools.filter { tokens.take(it.command.size) == it.command }.maxByOrNull { it.command.size }
            ?: return usageError("unknown command '${tokens.first()}'; run 'isim --help'")
        val parsed = try {
            ArgParser(tool).parse(tokens.drop(tool.command.size), global)
        } catch (e: UsageException) {
            return usageError("${e.message}; run 'isim ${tool.command.joinToString(" ")} --help'")
        }
        if (parsed.global.help) {
            printToolHelp(tool)
            return OK
        }
        return try {
            render(tool.run(contextFactory(parsed.global.url), parsed.args), parsed.global.json)
            OK
        } catch (e: ApiException) {
            reportError(e, parsed.global.json)
            FAILED
        } catch (e: RuntimeException) {
            // Bugs still answer with the stable error shape, so scripts parsing --json never see a bare stack trace.
            reportError(ApiException("internal_error", "${e.javaClass.simpleName}: ${e.message}"), parsed.global.json)
            FAILED
        }
    }

    private fun render(result: ToolResult, json: Boolean) = when (result) {
        is ToolResult.Json -> out.println(format(result.value, json))
        is ToolResult.Text -> out.println(if (json) jsonOf("ok" to true, "text" to result.text).toString() else result.text)
        is ToolResult.Image -> {
            val meta = if (result.meta.str("path") != null) result.meta else {
                val file = workDir.resolve("screenshot-${System.currentTimeMillis()}.${if (result.mimeType == "image/png") "png" else "jpg"}")
                file.writeBytes(result.bytes)
                JsonObject(result.meta + ("path" to JsonPrimitive(file.toAbsolutePath().toString())))
            }
            out.println(format(meta, json))
        }
    }

    private fun reportError(e: ApiException, json: Boolean) {
        val error = jsonOf("code" to e.code, "message" to e.message, "details" to e.details, "retry_after_s" to e.retryAfterSeconds)
        if (json) out.println(jsonOf("ok" to false, "error" to error))
        err.println("isim: ${e.code}: ${e.message}")
        (e.details?.get("candidates") as? JsonArray)?.let { candidates ->
            err.println("candidates:")
            candidates.forEach { err.println("  ${(it as? JsonPrimitive)?.content ?: it}") }
        }
    }

    private fun usageError(message: String?): Int {
        err.println("isim: $message")
        return USAGE
    }

    private fun format(value: JsonElement, compact: Boolean) = if (compact) value.toString() else pretty.encodeToString(JsonElement.serializer(), value)

    private fun printHelp() {
        out.println("isim $version — iOS simulators for agents. Usage: isim <command> [args] [--id ID] [--json]")
        out.println("Config: ISIM_URL, ISIM_TOKEN (or ~/.config/isim/config.json).\n")
        val width = tools.maxOf { it.command.joinToString(" ").length }
        tools.forEach { out.println("  ${it.command.joinToString(" ").padEnd(width)}  ${it.description.substringBefore(". ")}") }
    }

    private fun printToolHelp(tool: Tool) {
        val positional = tool.params.filter { it.positional }.joinToString(" ") { if (it.required) "<${it.name}>" else "[${it.name}]" }
        out.println("isim ${tool.command.joinToString(" ")} $positional")
        out.println(tool.description)
        tool.params.filter { !it.positional }.forEach { param ->
            val values = param.values?.let { " [${it.joinToString("|")}]" } ?: ""
            out.println("  ${param.flags.joinToString(", ")}${if (param.required) " (required)" else ""}$values  ${param.description}")
        }
    }

    private class UsageException(message: String) : RuntimeException(message)

    /** Options valid anywhere a flag may stand; never taken from a value position of a tool flag. */
    private data class GlobalOptions(
        val json: Boolean = false,
        val help: Boolean = false,
        val version: Boolean = false,
        val url: String? = null,
        val rest: List<String> = emptyList(),
    ) {
        /** Applies [token] (with [next] as its possible value) and returns how many tokens it used, 0 if not global. */
        fun accept(token: String, next: String?, update: (GlobalOptions) -> Unit): Int = when {
            token == "--json" -> 1.also { update(copy(json = true)) }
            token == "-h" || token == "--help" -> 1.also { update(copy(help = true)) }
            token == "--url" -> 2.also { update(copy(url = next ?: throw UsageException("--url needs a value"))) }
            token.startsWith("--url=") -> 1.also { update(copy(url = token.removePrefix("--url="))) }
            else -> 0
        }

        companion object {
            /** Global options before the command, e.g. `isim --json ax tree`. */
            fun parse(argv: List<String>): GlobalOptions {
                var options = GlobalOptions()
                var i = 0
                while (i < argv.size) {
                    if (argv[i] == "--version") {
                        options = options.copy(version = true)
                        i++
                        continue
                    }
                    val used = options.accept(argv[i], argv.getOrNull(i + 1)) { options = it }
                    if (used == 0) break
                    i += used
                }
                return options.copy(rest = argv.drop(i))
            }
        }
    }

    private class Parsed(val args: Args, val global: GlobalOptions)

    private class ArgParser(private val tool: Tool) {
        private val byFlag: Map<String, Param> = tool.params.flatMap { p -> p.flags.map { it to p } }.toMap()
        private val negated: Map<String, Param> =
            tool.params.filter { it.type == ParamType.BOOLEAN }.associateBy { "--no-" + it.flags.first().removePrefix("--") }

        fun parse(tokens: List<String>, before: GlobalOptions): Parsed {
            var global = before
            val values = linkedMapOf<String, JsonElement>()
            val positionals = tool.params.filter { it.positional }.iterator()
            var i = 0
            while (i < tokens.size) {
                val used = global.accept(tokens[i], tokens.getOrNull(i + 1)) { global = it }
                if (used > 0) {
                    i += used
                    continue
                }
                val token = tokens[i++]
                val (flag, inline) = token.split("=", limit = 2).let { it[0] to it.getOrNull(1) }
                val param = byFlag[flag]
                when {
                    negated[token] != null -> values[negated.getValue(token).name] = JsonPrimitive(false)
                    param?.type == ParamType.BOOLEAN ->
                        values[param.name] = JsonPrimitive(inline?.toBooleanStrictOrNull() ?: inline?.let { throw UsageException("$flag takes true or false") } ?: true)
                    param != null -> {
                        val raw = inline ?: tokens.getOrNull(i++) ?: throw UsageException("$flag needs a value")
                        add(values, param, raw)
                    }
                    token.startsWith("--") -> throw UsageException("unknown option $flag")
                    positionals.hasNext() -> add(values, positionals.next(), token)
                    else -> throw UsageException("unexpected argument '$token'")
                }
            }
            if (!global.help) {
                tool.params.firstOrNull { it.required && it.name !in values }?.let { missing ->
                    throw UsageException("missing ${if (missing.positional) "<${missing.name}>" else missing.flags.first()}")
                }
            }
            return Parsed(Args(JsonObject(values)), global)
        }

        private fun add(values: MutableMap<String, JsonElement>, param: Param, raw: String) {
            values[param.name] = when (param.type) {
                ParamType.STRING -> JsonPrimitive(raw)
                ParamType.INTEGER -> JsonPrimitive(raw.toLongOrNull() ?: throw UsageException("${param.name} must be an integer"))
                ParamType.NUMBER -> number(param, raw)
                ParamType.BOOLEAN -> JsonPrimitive(raw.toBooleanStrictOrNull() ?: throw UsageException("${param.name} takes true or false"))
                ParamType.POINT -> {
                    val parts = raw.split(",")
                    if (parts.size != 2) throw UsageException("${param.name} must be x,y")
                    JsonObject(mapOf("x" to number(param, parts[0].trim()), "y" to number(param, parts[1].trim())))
                }
                ParamType.STRING_LIST -> JsonArray((values[param.name] as? JsonArray).orEmpty() + JsonPrimitive(raw))
                ParamType.STRING_MAP -> {
                    val (key, value) = raw.split("=", limit = 2).takeIf { it.size == 2 } ?: throw UsageException("${param.name} must be KEY=VALUE")
                    JsonObject((values[param.name] as? JsonObject).orEmpty() + (key to JsonPrimitive(value)))
                }
                ParamType.OBJECT_LIST -> {
                    val element = try {
                        Json.parseToJsonElement(raw)
                    } catch (e: SerializationException) {
                        throw UsageException("${param.name} must be a JSON object: ${e.message}")
                    }
                    if (element !is JsonObject) throw UsageException("${param.name} must be a JSON object")
                    JsonArray((values[param.name] as? JsonArray).orEmpty() + element)
                }
            }
        }

        private fun number(param: Param, raw: String): JsonPrimitive =
            raw.toLongOrNull()?.let(::JsonPrimitive) ?: raw.toDoubleOrNull()?.let(::JsonPrimitive)
                ?: throw UsageException("${param.name} must be a number")
    }

    companion object {
        const val OK = 0
        const val FAILED = 1
        const val USAGE = 2
        private val pretty = Json { prettyPrint = true }
    }
}

package com.badoo.automation.isim.tools

import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.client.DeviceServerClient
import com.badoo.automation.isim.config.LocalState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path

internal enum class ParamType { STRING, INTEGER, NUMBER, BOOLEAN, POINT, STRING_MAP, STRING_LIST, OBJECT_LIST }

/** One tool input; the CLI flags are generated from it. */
internal data class Param(
    val name: String,
    val type: ParamType,
    val description: String,
    val required: Boolean = false,
    val positional: Boolean = false,
    val flags: List<String> = listOf("--" + name.replace('_', '-')),
    val values: List<String>? = null,
)

internal sealed interface ToolResult {
    data class Json(val value: JsonElement) : ToolResult
    data class Text(val text: String) : ToolResult
    class Image(val bytes: ByteArray, val mimeType: String, val meta: JsonObject) : ToolResult
}

/** A tool of the versioned contract: stable [name], [command] for the CLI. */
internal class Tool(
    val name: String,
    val command: List<String>,
    val description: String,
    params: List<Param> = emptyList(),
    val leaseScoped: Boolean = true,
    private val action: ToolContext.(Args) -> ToolResult,
) {
    val params: List<Param> = if (leaseScoped) params + ID_PARAM else params

    fun run(context: ToolContext, args: Args): ToolResult {
        params.filter { it.required }.forEach { args.require(it.name) }
        params.filter { it.name in args }.forEach { param ->
            val allowed = param.values ?: return@forEach
            val value = args.string(param.name)
            if (value !in allowed) throw Args.invalid("'${param.name}' must be one of ${allowed.joinToString()}, got '$value'")
        }
        val result = withTypedErrors { context.action(args) }
        if (!leaseScoped || result !is ToolResult.Json || result.value !is JsonObject || "id" in result.value) return result
        return ToolResult.Json(JsonObject(mapOf("id" to JsonPrimitive(context.leaseId(args))) + result.value))
    }

    private companion object {
        /** Keeps the stable `code` contract for local failures: files, paths, JSON the agent passed. */
        inline fun <T> withTypedErrors(block: () -> T): T = try {
            block()
        } catch (e: ApiException) {
            throw e
        } catch (e: java.io.IOException) {
            throw ApiException("io_error", e.message ?: e.javaClass.simpleName)
        } catch (e: java.io.UncheckedIOException) {
            throw ApiException("io_error", e.message ?: e.javaClass.simpleName)
        } catch (e: IllegalArgumentException) {
            // Also kotlinx SerializationException and InvalidPathException.
            throw ApiException("invalid_argument", e.message ?: e.javaClass.simpleName)
        }

        val ID_PARAM = Param(
            "id", ParamType.STRING,
            "Simulator id from `isim create`. Optional: defaults to the last simulator created from this workspace.",
        )
    }
}

internal class ToolContext(
    clientProvider: () -> DeviceServerClient,
    val state: LocalState,
    val stateDir: Path,
    val sleep: (Long) -> Unit = Thread::sleep,
    val nowMillis: () -> Long = System::currentTimeMillis,
) {
    val client: DeviceServerClient by lazy(clientProvider)

    fun leaseId(args: Args): String = args.string("id") ?: state.lastLease()
        ?: throw ApiException("no_simulator", "No simulator id given and none created from this workspace; run `isim create` first or pass --id")
}

/** Validated access to tool arguments; type errors become `invalid_argument`. */
internal class Args(private val values: JsonObject) {
    operator fun contains(name: String) = values[name].let { it != null && it !is JsonNull }

    fun require(name: String) {
        if (name !in this) throw invalid("'$name' is required")
    }

    fun requireString(name: String): String = string(name) ?: throw invalid("'$name' is required")

    fun requireLong(name: String): Long = long(name) ?: throw invalid("'$name' is required")

    fun string(name: String): String? = primitive(name)?.let { if (it.isString) it.content else it.toString() }

    fun long(name: String): Long? = primitive(name)?.let { it.longOrNull ?: it.content.toLongOrNull() ?: throw invalid("'$name' must be an integer") }

    fun double(name: String): Double? =
        primitive(name)?.let { it.doubleOrNull ?: throw invalid("'$name' must be a number") }

    fun boolean(name: String): Boolean? = primitive(name)?.let {
        it.booleanOrNull ?: it.content.toBooleanStrictOrNull() ?: throw invalid("'$name' must be true or false")
    }

    fun element(name: String): JsonElement? = values[name]?.takeUnless { it is JsonNull }

    fun obj(name: String): JsonObject? = element(name)?.let { it as? JsonObject ?: throw invalid("'$name' must be an object") }

    fun array(name: String): JsonArray? = element(name)?.let { it as? JsonArray ?: throw invalid("'$name' must be an array") }

    private fun primitive(name: String): JsonPrimitive? =
        element(name)?.let { it as? JsonPrimitive ?: throw invalid("'$name' must be a single value") }

    companion object {
        fun invalid(message: String) = ApiException("invalid_argument", message)
    }
}

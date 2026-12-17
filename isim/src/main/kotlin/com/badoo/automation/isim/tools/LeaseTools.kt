package com.badoo.automation.isim.tools

import com.badoo.automation.isim.client.ApiException
import com.badoo.automation.isim.tools.ParamType.BOOLEAN
import com.badoo.automation.isim.tools.ParamType.STRING
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal object LeaseTools {
    private const val POOL_WAIT_MS = 60_000L
    private const val BOOT_WAIT_MS = 10 * 60_000L
    private const val POLL_MS = 2_000L

    val all: List<Tool> = listOf(
        Tool(
            "pool_status", listOf("pool"),
            "Host pool status: model, os, profile, ready/warming/leased counts, degraded. ready > 0 means `isim create` is instant.",
            leaseScoped = false,
        ) { ToolResult.Json(client.poolStatus()) },

        Tool(
            "simulator_create", listOf("create"),
            "Lease a fresh iOS simulator from the pool (sub-second when ready > 0). Optionally install a TeamCity build " +
                "(build_id), artifact url or local archive (app) and launch it in the same call. Returns the simulator id. " +
                "Always run `isim delete` when done.",
            listOf(
                Param("model", STRING, "Device model; defaults to the pool's model"),
                Param("os", STRING, "iOS version, e.g. 'iOS 26.5'; defaults to the pool's"),
            ) + AppTools.SOURCE_PARAMS + AppTools.LAUNCH_PARAMS + Param("launch", BOOLEAN, "Launch the installed app"),
            leaseScoped = false,
        ) { args -> ToolResult.Json(create(args)) },

        Tool(
            "simulator_list", listOf("list"), "List your simulator leases.",
            leaseScoped = false,
        ) { ToolResult.Json(JsonArray((client.listLeases() as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map(::compact))) },

        Tool(
            "simulator_get", listOf("get"), "Get one simulator: state, model, os and driver_ready (UI tools need it).",
        ) { args ->
            val id = leaseId(args)
            val lease = compact(client.getLease(id))
            val driverReady = runCatching { client.leaseState(id) }.getOrNull()
                ?.let { (it["wda_ready"] ?: it["wda_status"]) as? JsonPrimitive }?.booleanOrNull
            ToolResult.Json(if (driverReady == null) lease else JsonObject(lease + ("driver_ready" to JsonPrimitive(driverReady))))
        },

        Tool(
            "simulator_reset", listOf("reset"),
            "Replace the simulator with a fresh clone under the same id (apps and data are gone; reinstall the app).",
        ) { args ->
            val id = leaseId(args)
            client.resetLease(id)
            ToolResult.Json(waitUntilCreated(id))
        },

        Tool(
            "simulator_delete", listOf("delete"),
            "Release the simulator. Idempotent: an expired or already released simulator counts as success.",
        ) { args ->
            val id = leaseId(args)
            val alreadyGone = try {
                client.deleteLease(id)
                false
            } catch (e: ApiException) {
                // 410 within a day of the release, 404 after that: both mean the lease is gone.
                if (e.code != "lease_expired" && e.code != "not_found") throw e
                true
            }
            state.forgetLease(id)
            ToolResult.Json(jsonOf("id" to id, "ok" to true, "already_gone" to alreadyGone.takeIf { it }))
        },
    )

    private fun ToolContext.create(args: Args): JsonObject {
        val spec = client.poolStatus().child("spec")
        val model = args.string("model") ?: spec?.str("model")
        val os = args.string("os") ?: spec?.str("os")
        if (model == null || os == null) throw Args.invalid("The host pool is off; pass model and os")
        // A pool serves only its own spec; outside a pool ask for the UI driver so interaction tools work.
        val useWda = spec?.takeIf { it.str("model") == model }?.str("use_wda")?.toBooleanStrictOrNull() ?: true
        val request = jsonOf(
            "model" to model, "os" to os, "use_wda" to useWda, "simulator_clone" to true,
            "app" to AppTools.source(this, args, required = false),
            "launch" to AppTools.launch(args).takeIf { args.boolean("launch") == true || it.isNotEmpty() },
        )
        val created = createRetryingPool(request)
        val id = created.str("ref") ?: throw ApiException("bad_response", "Server returned no ref for the new simulator")
        state.rememberLease(id)
        val ready = if (created.isReady()) compact(created) else waitUntilCreated(id)
        return JsonObject(ready + listOfNotNull(created["app"]?.let { "app" to it }, created["launch"]?.let { "launch" to it }))
    }

    private fun ToolContext.createRetryingPool(request: JsonObject): JsonObject {
        val deadline = nowMillis() + POOL_WAIT_MS
        while (true) {
            try {
                return client.createLease(request)
            } catch (e: ApiException) {
                val waitMs = (e.retryAfterSeconds ?: 5).coerceAtLeast(1) * 1000
                if (e.code != "pool_not_ready" || nowMillis() + waitMs > deadline) throw e
                sleep(waitMs)
            }
        }
    }

    private fun ToolContext.waitUntilCreated(id: String): JsonObject {
        val deadline = nowMillis() + BOOT_WAIT_MS
        while (true) {
            val lease = client.getLease(id)
            val state = lease.str("state")?.lowercase()
            if (state == "failed") {
                val reason = lease.child("last_error")?.str("message") ?: "no reason given"
                throw ApiException("create_failed", "Simulator $id failed to boot: $reason")
            }
            if (lease.isReady()) return compact(lease)
            if (nowMillis() + POLL_MS > deadline) throw ApiException("timeout", "Simulator $id is still $state after ${BOOT_WAIT_MS / 60_000} min")
            sleep(POLL_MS)
        }
    }

    private fun JsonObject.isReady() = str("state").equals("created", ignoreCase = true)

    /** Agent-sized lease: drops ports, endpoints and stack traces. */
    private fun compact(dto: JsonObject): JsonObject {
        val info = dto.child("info")
        return jsonOf(
            "id" to dto.str("ref"),
            "state" to dto.str("state")?.lowercase(),
            "model" to info?.str("model"),
            "os" to info?.str("os"),
            "expires_at" to dto.str("expires_at"),
            "last_error" to dto.child("last_error")?.str("message"),
        )
    }
}

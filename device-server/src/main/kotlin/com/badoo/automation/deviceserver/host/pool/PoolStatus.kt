package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DeviceRef
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant

enum class PoolState {
    @JsonProperty("on_demand") OnDemand,
    @JsonProperty("enable_pending") EnablePending,
    @JsonProperty("pool") Pool,
    @JsonProperty("draining") Draining
}

internal val PoolState.jsonName: String
    get() = when (this) {
        PoolState.OnDemand -> "on_demand"
        PoolState.EnablePending -> "enable_pending"
        PoolState.Pool -> "pool"
        PoolState.Draining -> "draining"
    }

data class PoolStatusDto(
    /** `"pool"` for [PoolState.Pool] and [PoolState.Draining], else `"on_demand"`. */
    val mode: String,
    val state: PoolState,
    val spec: PoolSpec?,
    val limit: Int,
    val ready: Int,
    val warming: Int,
    val leased: Int,
    val failures: Int,
    val degraded: Boolean,
    @JsonProperty("last_error") val lastError: String?
)

/** A pool clone as the dashboard shows it: state `ready`, `warming` or `leased`. */
data class PoolCloneView(val udid: String, val state: String, val ref: DeviceRef?, val leasedSince: Instant?)

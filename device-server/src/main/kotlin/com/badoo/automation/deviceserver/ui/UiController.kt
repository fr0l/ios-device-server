package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.host.pool.PoolCloneView
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant

data class UiSimulatorDto(
    val udid: String,
    val name: String,
    val os: String,
    /** `pool` or `unmanaged`. */
    val kind: String,
    /** `ready`, `warming`, `leased` or `unmanaged`. */
    val status: String,
    val ref: String?,
    // ISO string: the server's mapper writes Instant as a number, which the page's Date.parse cannot read
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    @JsonProperty("leased_since") val leasedSince: Instant?,
    /** False for a clone still booting: it has no screen yet. */
    val booted: Boolean,
    @JsonProperty("memory_gb") val memoryGb: Double?
)

data class UiSimulatorsDto(val simulators: List<UiSimulatorDto>)

/** Joins booted simulators with the pool's view of them and their memory, for the dashboard. */
class UiController(
    private val booted: () -> List<BootedSimulator>,
    private val poolClones: () -> List<PoolCloneView>,
    private val memoryByUdid: () -> Map<String, Double>
) {
    fun simulators(): UiSimulatorsDto {
        val clones = poolClones().associateBy { it.udid }
        val memory = memoryByUdid()
        val bootedByUdid = booted().associateBy { it.udid }
        // A warming clone may not be booted yet, so it is listed from the pool alone
        val udids = (bootedByUdid.keys + clones.keys)
        val rows = udids.map { udid ->
            val sim = bootedByUdid[udid]
            val clone = clones[udid]
            UiSimulatorDto(
                udid = udid,
                name = sim?.name ?: "",
                os = sim?.os ?: "",
                kind = if (clone != null) "pool" else "unmanaged",
                status = clone?.state ?: "unmanaged",
                ref = clone?.ref,
                leasedSince = clone?.leasedSince,
                booted = sim != null,
                memoryGb = memory[udid]
            )
        }
        return UiSimulatorsDto(rows.sortedWith(compareBy({ it.kind != "pool" }, { it.name }, { it.udid })))
    }
}

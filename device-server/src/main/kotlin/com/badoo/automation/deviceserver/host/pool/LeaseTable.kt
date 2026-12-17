package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class LeaseTable(
    private val clock: Clock = Clock.systemUTC(),
    private val tombstoneTtl: Duration = Duration.ofHours(24)
) {
    private class Tombstone(val message: String, val recordedAt: Instant)

    private val leases = ConcurrentHashMap<DeviceRef, SimulatorLease>()
    private val tombstones = ConcurrentHashMap<DeviceRef, Tombstone>()

    val size: Int get() = leases.size

    fun add(lease: SimulatorLease) {
        leases[lease.ref] = lease
    }

    fun get(ref: DeviceRef): SimulatorLease {
        leases[ref]?.let { return it }
        tombstones[ref]?.let { throw LeaseExpiredException(it.message) }
        throw DeviceNotFoundException("Device $ref not found")
    }

    fun remove(ref: DeviceRef): SimulatorLease? = leases.remove(ref)

    /** [timeout] overrides the lease's own one when it is cut short, e.g. while the pool waits to be enabled. */
    fun expire(ref: DeviceRef, timeout: Duration? = null): SimulatorLease? {
        val lease = leases[ref] ?: return null
        return terminate(
            lease,
            "Lease $ref expired after ${(timeout ?: lease.timeout).toMinutes()} min at " +
                "${timeout?.let(lease.createdAt::plus) ?: lease.expiresAt}; " +
                "its simulator was deleted. Create a new device."
        )
    }

    /** Ends a lease before its timeout; the client then gets the same "gone" answer as for an expired one. */
    fun end(ref: DeviceRef, reason: String): SimulatorLease? {
        val lease = leases[ref] ?: return null
        return terminate(lease, "Lease $ref ended: $reason; its simulator was deleted. Create a new device.")
    }

    private fun terminate(lease: SimulatorLease, message: String): SimulatorLease? {
        val now = clock.instant()
        tombstones.values.removeIf { Duration.between(it.recordedAt, now) > tombstoneTtl }
        // tombstone first, so a concurrent get never sees the ref as unknown
        tombstones[lease.ref] = Tombstone(message, now)
        return if (leases.remove(lease.ref, lease)) lease else null
    }

    fun expired(now: Instant): List<SimulatorLease> = leases.values.filter { it.isExpired(now) }

    fun all(): List<SimulatorLease> = leases.values.toList()
}

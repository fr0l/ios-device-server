package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.LogMarkers.Companion.UDID
import com.badoo.automation.deviceserver.data.DeviceState
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Raises and disposes pool clones; both calls return without waiting for boot or delete. [spawn] may release the
 * caller's lock while simctl clones, so the pool keeps no state across that call except its in-flight count.
 */
interface CloneLifecycle {
    fun spawn(spec: PoolSpec): SpawnedSimulator
    fun dispose(clone: SpawnedSimulator, reason: String)
}

data class PoolStatusCounts(
    val ready: Int,
    val warming: Int,
    val failures: Int,
    val degraded: Boolean,
    val lastError: String?
)

enum class PoolCloneState { Ready, Warming }

data class PoolClone(val udid: String, val state: PoolCloneState)

/** Keeps ready and warming clones of one spec up to the limit; not thread-safe, the caller holds the node lock. */
class SimulatorPool(
    private val spec: PoolSpec,
    private val limit: Int,
    private val lifecycle: CloneLifecycle,
    private val clock: Clock,
    private val maxSpawnsPerRefill: Int = Int.MAX_VALUE,
    private val isHostOverloaded: () -> Boolean = ::loadAverageAboveCpuCount
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)

    private val ready = ArrayDeque<SpawnedSimulator>()
    private val warming = mutableListOf<SpawnedSimulator>()
    // Clones being raised by simctl right now; they hold capacity like warming ones.
    private var spawning = 0
    private var draining = false
    private var consecutiveFailures = 0
    private var lastError: String? = null
    private var nextSpawnAllowedAt: Instant = Instant.MIN

    var fatalError: String? = null
        private set

    fun refill(leased: Int) {
        if (draining || fatalError != null || clock.instant() < nextSpawnAllowedAt) return

        repeat(maxSpawnsPerRefill) {
            // Re-checked per spawn: the lock may have been released during the previous one.
            if (draining || fatalError != null || ready.size + warming.size + spawning + leased >= limit) return
            spawning++
            try {
                val clone = try {
                    lifecycle.spawn(spec)
                } finally {
                    spawning--
                }
                // Drained while simctl cloned: nobody would ever hand this clone out.
                if (draining) lifecycle.dispose(clone, "pool drained") else warming.add(clone)
            } catch (e: BaseSimulatorMissingException) {
                logger.error("Pool for ${spec.model} / ${spec.os} cannot raise clones: ${e.message}", e)
                fatalError = e.message
                return
            } catch (e: Exception) {
                logger.warn("Pool failed to spawn a ${spec.model} / ${spec.os} clone", e)
                recordFailure(e.message)
                return
            }
        }
    }

    fun tick(leased: Int) {
        val iterator = warming.iterator()
        while (iterator.hasNext()) {
            val clone = iterator.next()
            when (clone.simulator.deviceState) {
                DeviceState.NONE, DeviceState.CREATING -> Unit
                DeviceState.CREATED -> {
                    iterator.remove()
                    if (draining) {
                        lifecycle.dispose(clone, "pool drained")
                    } else {
                        ready.addLast(clone)
                        consecutiveFailures = 0
                    }
                }
                else -> {
                    iterator.remove()
                    if (draining) {
                        lifecycle.dispose(clone, "pool drained")
                    } else {
                        onBootFailed(clone)
                    }
                }
            }
        }
        refill(leased)
    }

    fun take(): SpawnedSimulator? {
        while (ready.isNotEmpty()) {
            val clone = ready.removeFirst()
            if (isHealthy(clone)) return clone
            lifecycle.dispose(clone, "unhealthy at handout")
        }
        return null
    }

    fun drain() {
        draining = true
        while (ready.isNotEmpty()) {
            lifecycle.dispose(ready.removeFirst(), "pool drained")
        }
    }

    /** Disposes the ready or warming clone [udid]; the next refill raises a replacement. */
    fun remove(udid: String): Boolean {
        val clone = ready.firstOrNull { it.simulator.udid == udid } ?: warming.firstOrNull { it.simulator.udid == udid }
            ?: return false
        ready.remove(clone)
        warming.remove(clone)
        lifecycle.dispose(clone, "recycled")
        return true
    }

    fun clones(): List<PoolClone> =
        ready.map { PoolClone(it.simulator.udid, PoolCloneState.Ready) } +
            warming.map { PoolClone(it.simulator.udid, PoolCloneState.Warming) }

    fun status(leased: Int): PoolStatusCounts = PoolStatusCounts(
        ready = ready.size,
        warming = warming.size + spawning,
        failures = consecutiveFailures,
        // Nothing to hand out and nothing on the way: a failure alone, while other clones boot, is not degraded.
        degraded = ready.isEmpty() && warming.isEmpty() && spawning == 0 && (consecutiveFailures > 0 || fatalError != null),
        lastError = fatalError ?: lastError
    )

    private fun onBootFailed(clone: SpawnedSimulator) {
        val simulator = clone.simulator
        val error = simulator.lastException
        logger.warn(
            MapEntriesAppendingMarker(mapOf(UDID to simulator.udid)),
            "Pool clone ${simulator.udid} failed to boot (state ${simulator.deviceState})",
            error
        )
        lifecycle.dispose(clone, "failed to boot")
        recordFailure(error?.message)
    }

    private fun recordFailure(message: String?) {
        consecutiveFailures++
        lastError = message
        val pause = if (isHostOverloaded()) overloadedRetryPause else retryPause
        nextSpawnAllowedAt = clock.instant().plus(pause)
    }

    private fun isHealthy(clone: SpawnedSimulator): Boolean = try {
        clone.simulator.status().ready
    } catch (e: Exception) {
        logger.warn("Pool clone ${clone.simulator.udid} status check failed", e)
        false
    }

    private companion object {
        val retryPause: Duration = Duration.ofSeconds(2)
        val overloadedRetryPause: Duration = Duration.ofSeconds(5)
    }
}

private fun loadAverageAboveCpuCount(): Boolean {
    val os = ManagementFactory.getOperatingSystemMXBean()
    val load = os.systemLoadAverage
    return load >= 0 && load > os.availableProcessors
}

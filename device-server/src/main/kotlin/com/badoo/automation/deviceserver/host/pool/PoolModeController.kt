package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * Pool mode of one simulators node: state machine, the hot pool and its self-disable on fatal errors.
 * Not thread-safe, the caller holds the node lock; `leased` is always the node's current lease count.
 */
class PoolModeController(
    private val limit: Int,
    private val defaultLeaseTimeout: Duration,
    private val lifecycle: CloneLifecycle,
    private val clock: Clock,
    // Read after a spawn, which may release the node lock, so the count passed in can be stale by then.
    private val currentLeases: () -> Int,
    // Clones still shutting down that the new pool must count, so a restart does not double the simulators
    private val pendingDisposals: () -> Int = { 0 }
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val stateMachine = PoolModeStateMachine()
    private var pool: SimulatorPool? = null
    // Drained pools whose warming clones are deleted once they finish booting.
    private val retiredPools = mutableListOf<SimulatorPool>()
    private var lastFatalError: String? = null

    val state: PoolState get() = stateMachine.state

    val spec: PoolSpec? get() = stateMachine.spec

    /** Timeout for leases created now; in [PoolState.EnablePending] it also cuts older on-demand leases short. */
    val leaseTimeout: Duration
        get() = stateMachine.spec?.leaseTimeoutMinutes?.let(Duration::ofMinutes) ?: defaultLeaseTimeout

    /** Capabilities every pool clone is raised with. */
    val cloneCaps: DesiredCapabilities get() = requireNotNull(stateMachine.spec).toDesiredCapabilities()

    /** Throws [PoolStateConflictException] unless the pool can be enabled now. */
    fun checkCanEnable() = stateMachine.checkCanEnable()

    fun enable(spec: PoolSpec, leased: Int) {
        stateMachine.enable(spec, leased)
        lastFatalError = null
        applyState()
        refill(leased)
    }

    fun disable(leased: Int) {
        stateMachine.disable(leased)
        pool?.drain()
        applyState()
    }

    /** Replaces every clone: the old pool retires (its warming clones go once booted), a new one refills. */
    fun recycle(spec: PoolSpec, leased: Int) {
        checkPool()
        check(leased == 0) { "End all leases before recycling the pool" }
        disable(leased)
        enable(spec, leased)
    }

    /** Disposes one ready or warming clone and refills; false when the pool has no clone [udid]. */
    fun recycleClone(udid: String, leased: Int): Boolean {
        checkPool()
        if (pool?.remove(udid) != true) return false
        refill(leased)
        return true
    }

    fun clones(): List<PoolClone> = pool?.clones().orEmpty()

    /** Clones of drained pools still booting; they are deleted once booted. */
    val hasRetiredClones: Boolean get() = retiredPools.isNotEmpty()

    private fun checkPool() {
        if (state != PoolState.Pool) throw PoolStateConflictException("Pool is ${state.jsonName}; restart works only in pool state")
    }

    /** A ready clone for a create in pool mode; throws when this create cannot be served now. */
    fun take(caps: DesiredCapabilities): SpawnedSimulator {
        val spec = stateMachine.spec
        if (state != PoolState.Pool || spec == null) {
            throw PoolNotReadyException("Pool is ${state.jsonName}; retry later")
        }
        if (!spec.matches(caps)) {
            throw PoolSpecMismatchException(spec.mismatchMessage(caps))
        }
        return pool?.take() ?: throw PoolNotReadyException("No ready simulator in the pool yet; retry later")
    }

    /** A ready clone to reset a lease onto, or null when the caller must clone one itself. */
    fun takeForReset(): SpawnedSimulator? = if (state == PoolState.Pool) pool?.take() else null

    fun refill(leased: Int) {
        if (state != PoolState.Pool) return
        pool?.refill(occupied(leased))
        disableOnFatalError()
    }

    /** Applies the transition only; the caller refills off the request thread. */
    fun onLeasesChanged(leased: Int) {
        stateMachine.onLeasesChanged(leased)
        applyState()
    }

    fun tick(leased: Int) {
        // Also catches a release that read the on-demand state just before a concurrent enable.
        onLeasesChanged(leased)
        retiredPools.removeAll { retired ->
            retired.tick(0)
            retired.status(0).warming == 0
        }
        pool?.tick(occupied(leased))
        disableOnFatalError()
    }

    fun status(leased: Int): PoolStatusDto {
        val counts = pool?.status(leased)
        return PoolStatusDto(
            mode = if (state == PoolState.Pool || state == PoolState.Draining) "pool" else "on_demand",
            state = state,
            spec = stateMachine.spec,
            limit = limit,
            ready = counts?.ready ?: 0,
            // Retired clones still boot and hold capacity, so they show here until disposed.
            warming = (counts?.warming ?: 0) + retiredWarming(),
            leased = leased,
            failures = counts?.failures ?: 0,
            degraded = counts?.degraded ?: false,
            lastError = lastFatalError ?: counts?.lastError
        )
    }

    private fun applyState() {
        when (state) {
            PoolState.Pool -> if (pool == null) {
                pool = SimulatorPool(requireNotNull(stateMachine.spec), limit, lifecycle, clock, maxSpawnsPerRefill = 1)
            }
            PoolState.OnDemand -> pool?.let { drained ->
                if (drained.status(0).warming > 0) retiredPools += drained
                pool = null
            }
            PoolState.EnablePending, PoolState.Draining -> Unit
        }
    }

    private fun disableOnFatalError() {
        val error = pool?.fatalError ?: return
        if (state != PoolState.Pool) return
        logger.error("Pool disables itself: $error")
        lastFatalError = error
        disable(currentLeases())
    }

    // Retired warming clones are still alive, so they hold slots of the new pool too.
    private fun occupied(leased: Int): Int = leased + retiredWarming() + pendingDisposals()

    private fun retiredWarming(): Int = retiredPools.sumOf { it.status(0).warming }
}

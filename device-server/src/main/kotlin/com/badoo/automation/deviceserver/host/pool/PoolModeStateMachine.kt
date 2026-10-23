package com.badoo.automation.deviceserver.host.pool

/** Pool mode transitions only; not thread-safe, the caller holds the node lock. */
class PoolModeStateMachine {
    var state: PoolState = PoolState.OnDemand
        private set

    var spec: PoolSpec? = null
        private set

    fun enable(spec: PoolSpec, activeLeases: Int) {
        if (state != PoolState.OnDemand) {
            val current = this.spec
            throw PoolStateConflictException(
                "Pool is already enabled (${current?.model} / ${current?.os}, state ${state.jsonName}). " +
                    "Disable it first."
            )
        }
        this.spec = spec
        state = if (activeLeases == 0) PoolState.Pool else PoolState.EnablePending
    }

    fun disable(activeLeases: Int) {
        when (state) {
            PoolState.EnablePending -> reset()
            PoolState.Pool -> if (activeLeases == 0) reset() else state = PoolState.Draining
            PoolState.OnDemand, PoolState.Draining ->
                throw PoolStateConflictException("Pool is not enabled (state ${state.jsonName}).")
        }
    }

    fun onLeasesChanged(activeLeases: Int) {
        if (activeLeases != 0) return
        when (state) {
            PoolState.EnablePending -> state = PoolState.Pool
            PoolState.Draining -> reset()
            PoolState.OnDemand, PoolState.Pool -> Unit
        }
    }

    fun acceptsCreate(): Boolean = state == PoolState.OnDemand || state == PoolState.Pool

    private fun reset() {
        state = PoolState.OnDemand
        spec = null
    }

    private val PoolState.jsonName: String
        get() = when (this) {
            PoolState.OnDemand -> "on_demand"
            PoolState.EnablePending -> "enable_pending"
            PoolState.Pool -> "pool"
            PoolState.Draining -> "draining"
        }
}

package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DeviceAllocatedPorts
import com.badoo.automation.deviceserver.data.DeviceState
import com.badoo.automation.deviceserver.data.SimulatorStatusDTO
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class SimulatorPoolTest {
    private class MutableClock(var now: Instant = Instant.parse("2026-10-23T09:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
        fun advance(millis: Long) {
            now = now.plusMillis(millis)
        }
    }

    private class FakeClone(index: Int) {
        var state = DeviceState.CREATING
        var healthy = true
        var error: Exception? = null
        val simulator: ISimulator = mock {
            on { udid } doAnswer { "CLONE-$index" }
            on { deviceState } doAnswer { state }
            on { lastException } doAnswer { error }
            on { status() } doAnswer { SimulatorStatusDTO(healthy, false, state.value, null) }
        }
        val spawned = SpawnedSimulator(simulator, DeviceAllocatedPorts(43000 + index, 44000 + index, 45000 + index))
    }

    private class FakeLifecycle : CloneLifecycle {
        val spawned = mutableListOf<FakeClone>()
        val disposed = mutableListOf<Pair<SpawnedSimulator, String>>()
        var failWith: Exception? = null
        // Runs inside spawn, as another thread would while the node lock is released for simctl clone.
        var duringSpawn: (() -> Unit)? = null

        override fun spawn(spec: PoolSpec): SpawnedSimulator {
            duringSpawn?.let { duringSpawn = null; it() }
            failWith?.let { throw it }
            return FakeClone(spawned.size).also { spawned.add(it) }.spawned
        }

        override fun dispose(clone: SpawnedSimulator, reason: String) {
            disposed.add(clone to reason)
        }

        fun disposedClones(): List<SpawnedSimulator> = disposed.map { it.first }
    }

    private val spec = PoolSpec("iPhone 11", "iOS 26.5")
    private val clock = MutableClock()
    private val lifecycle = FakeLifecycle()

    private fun pool(limit: Int = 10, overloaded: Boolean = false, maxSpawnsPerRefill: Int = Int.MAX_VALUE) =
        SimulatorPool(spec, limit, lifecycle, clock, maxSpawnsPerRefill) { overloaded }

    @Test
    fun refillSpawnsUpToLimitMinusLeased() {
        val pool = pool()

        pool.refill(leased = 3)
        pool.refill(leased = 3)

        assertEquals(7, lifecycle.spawned.size)
        assertEquals(7, pool.status(leased = 3).warming)
    }

    @Test
    fun refillSpawnsAtMostMaxSpawnsPerRefill() {
        val pool = pool(limit = 3, maxSpawnsPerRefill = 1)

        pool.refill(leased = 0)
        assertEquals(1, lifecycle.spawned.size)

        repeat(5) { pool.refill(leased = 0) }
        assertEquals(3, lifecycle.spawned.size)
    }

    @Test
    fun refillNeverSpawnsWhenLeasedExceedsLimit() {
        val pool = pool(limit = 2)

        pool.refill(leased = 3)

        assertEquals(0, lifecycle.spawned.size)
    }

    @Test
    fun cloneIsTakeableAsSoonAsItIsReady() {
        val pool = pool()
        pool.refill(leased = 0)
        lifecycle.spawned[4].state = DeviceState.CREATED

        pool.tick(leased = 0)

        assertSame(lifecycle.spawned[4].spawned, pool.take())
        val status = pool.status(leased = 1)
        assertEquals(0, status.ready)
        assertEquals(9, status.warming)
        assertNull(pool.take())
    }

    @Test
    fun takeSkipsUnhealthyClone() {
        val pool = pool(limit = 2)
        pool.refill(leased = 0)
        lifecycle.spawned.forEach { it.state = DeviceState.CREATED }
        pool.tick(leased = 0)
        lifecycle.spawned[0].healthy = false

        assertSame(lifecycle.spawned[1].spawned, pool.take())
        assertEquals(listOf(lifecycle.spawned[0].spawned to "unhealthy at handout"), lifecycle.disposed)
    }

    @Test
    fun takeTreatsThrowingStatusAsUnhealthy() {
        val pool = pool(limit = 1)
        pool.refill(leased = 0)
        val clone = lifecycle.spawned[0]
        clone.state = DeviceState.CREATED
        pool.tick(leased = 0)
        whenever(clone.simulator.status()).thenThrow(IllegalStateException("gone"))

        assertNull(pool.take())
        assertEquals(listOf(clone.spawned), lifecycle.disposedClones())
    }

    @Test
    fun failedBootIsRetriedAfterTwoSeconds() {
        val pool = pool(limit = 1)
        pool.refill(leased = 0)
        val failed = lifecycle.spawned[0]
        failed.state = DeviceState.FAILED
        failed.error = RuntimeException("WDA did not start")

        pool.tick(leased = 0)
        assertEquals(listOf(failed.spawned), lifecycle.disposedClones())
        assertEquals(1, lifecycle.spawned.size)

        clock.advance(1_900)
        pool.tick(leased = 0)
        assertEquals(1, lifecycle.spawned.size)

        clock.advance(100)
        pool.tick(leased = 0)
        assertEquals(2, lifecycle.spawned.size)
        assertEquals("WDA did not start", pool.status(leased = 0).lastError)
    }

    @Test
    fun failedBootWaitsFiveSecondsWhenHostOverloaded() {
        val pool = pool(limit = 1, overloaded = true)
        pool.refill(leased = 0)
        lifecycle.spawned[0].state = DeviceState.FAILED

        pool.tick(leased = 0)
        clock.advance(4_900)
        pool.tick(leased = 0)
        assertEquals(1, lifecycle.spawned.size)

        clock.advance(100)
        pool.tick(leased = 0)
        assertEquals(2, lifecycle.spawned.size)
    }

    @Test
    fun spawnExceptionIsTransientFailure() {
        val pool = pool(limit = 3)
        lifecycle.failWith = RuntimeException("simctl clone failed")

        pool.refill(leased = 0)
        lifecycle.failWith = null
        pool.refill(leased = 0)

        assertEquals(0, lifecycle.spawned.size)
        val status = pool.status(leased = 0)
        assertEquals(1, status.failures)
        assertEquals("simctl clone failed", status.lastError)
        assertNull(pool.fatalError)

        clock.advance(2_000)
        pool.refill(leased = 0)
        assertEquals(3, lifecycle.spawned.size)
    }

    @Test
    fun keepsRetryingTransientFailuresAndReportsDegraded() {
        val pool = pool(limit = 1)
        pool.refill(leased = 0)

        repeat(20) { attempt ->
            val current = lifecycle.spawned.last()
            current.state = DeviceState.FAILED
            pool.tick(leased = 0)
            val status = pool.status(leased = 0)
            assertEquals(attempt + 1, status.failures)
            assertTrue(status.degraded)
            clock.advance(2_000)
            pool.tick(leased = 0)
        }
        assertEquals(21, lifecycle.spawned.size)

        lifecycle.spawned.last().state = DeviceState.CREATED
        pool.tick(leased = 0)

        val status = pool.status(leased = 0)
        assertEquals(1, status.ready)
        assertEquals(0, status.failures)
        assertFalse(status.degraded)
    }

    @Test
    fun oneFailureWhileOtherClonesBootIsNotDegraded() {
        val pool = pool(limit = 3)
        pool.refill(leased = 0)
        lifecycle.spawned.first().state = DeviceState.FAILED

        pool.tick(leased = 0)

        val status = pool.status(leased = 0)
        assertEquals(1, status.failures)
        assertEquals(2, status.warming)
        assertFalse(status.degraded)
    }

    @Test
    fun cloneSpawnedWhileDrainingIsDisposed() {
        val pool = pool(limit = 1)
        lifecycle.duringSpawn = { pool.drain() }

        pool.refill(leased = 0)

        assertEquals(listOf(lifecycle.spawned.single().spawned), lifecycle.disposedClones())
        assertEquals(0, pool.status(leased = 0).warming)
    }

    @Test
    fun cloneInFlightHoldsCapacityAndShowsAsWarming() {
        val pool = pool(limit = 2, maxSpawnsPerRefill = 1)
        var warmingDuringSpawn = -1
        lifecycle.duringSpawn = {
            warmingDuringSpawn = pool.status(leased = 1).warming
            pool.refill(leased = 1) // a concurrent refill sees the slot taken
        }

        pool.refill(leased = 1)

        assertEquals(1, warmingDuringSpawn)
        assertEquals(1, lifecycle.spawned.size)
        assertEquals(1, pool.status(leased = 1).warming)
    }

    @Test
    fun missingBaseSimulatorIsFatal() {
        val pool = pool(limit = 2)
        val message = "Base simulator not found for device type: iPhone 11 and runtime: iOS 26.5"
        lifecycle.failWith = BaseSimulatorMissingException(message)

        pool.refill(leased = 0)
        assertEquals(message, pool.fatalError)

        lifecycle.failWith = null
        clock.advance(60_000)
        pool.refill(leased = 0)
        pool.tick(leased = 0)

        assertEquals(0, lifecycle.spawned.size)
        assertEquals(message, pool.status(leased = 0).lastError)
    }

    @Test
    fun drainDisposesReadyAndLaterWarming() {
        val pool = pool(limit = 3)
        pool.refill(leased = 0)
        val (ready, warming, failing) = lifecycle.spawned.toList()
        ready.state = DeviceState.CREATED
        pool.tick(leased = 0)

        pool.drain()
        assertEquals(listOf(ready.spawned), lifecycle.disposedClones())

        pool.tick(leased = 0)
        assertEquals(1, lifecycle.disposed.size)

        warming.state = DeviceState.CREATED
        failing.state = DeviceState.FAILED
        pool.tick(leased = 0)

        assertNull(pool.take())
        assertEquals(listOf(ready.spawned, warming.spawned, failing.spawned), lifecycle.disposedClones())
        assertEquals(3, lifecycle.spawned.size)
        val status = pool.status(leased = 0)
        assertEquals(0, status.warming)
        assertEquals(0, status.failures)
    }

    @Test
    fun removeDisposesReadyClone() {
        val pool = pool(limit = 2)
        pool.refill(leased = 0)
        lifecycle.spawned[0].state = DeviceState.CREATED
        pool.tick(leased = 0)

        assertTrue(pool.remove("CLONE-0"))

        assertEquals(listOf(lifecycle.spawned[0].spawned to "recycled"), lifecycle.disposed)
        assertEquals(0, pool.status(leased = 0).ready)
    }

    @Test
    fun removeDisposesWarmingClone() {
        val pool = pool(limit = 1)
        pool.refill(leased = 0)

        assertTrue(pool.remove("CLONE-0"))

        assertEquals(0, pool.status(leased = 0).warming)
        assertEquals(1, lifecycle.disposed.size)
    }

    @Test
    fun removeUnknownUdidIsFalse() {
        val pool = pool(limit = 1)
        pool.refill(leased = 0)

        assertFalse(pool.remove("OTHER"))

        assertTrue(lifecycle.disposed.isEmpty())
    }

    @Test
    fun clonesListsReadyAndWarming() {
        val pool = pool(limit = 2)
        pool.refill(leased = 0)
        lifecycle.spawned[1].state = DeviceState.CREATED
        pool.tick(leased = 0)

        assertEquals(
            setOf(PoolClone("CLONE-0", PoolCloneState.Warming), PoolClone("CLONE-1", PoolCloneState.Ready)),
            pool.clones().toSet()
        )
    }
}

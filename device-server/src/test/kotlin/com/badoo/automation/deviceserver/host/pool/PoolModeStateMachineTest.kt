package com.badoo.automation.deviceserver.host.pool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

class PoolModeStateMachineTest {
    private val spec = PoolSpec(model = "iPhone 11", os = "iOS 26.5")
    private val machine = PoolModeStateMachine()

    @Test
    fun startsOnDemand() {
        assertEquals(PoolState.OnDemand, machine.state)
        assertNull(machine.spec)
        assertTrue(machine.acceptsCreate())
    }

    @Test
    fun enableWithoutLeasesGoesToPool() {
        machine.enable(spec, activeLeases = 0)

        assertEquals(PoolState.Pool, machine.state)
        assertEquals(spec, machine.spec)
        assertTrue(machine.acceptsCreate())
    }

    @Test
    fun enableWithLeasesGoesToEnablePending() {
        machine.enable(spec, activeLeases = 2)

        assertEquals(PoolState.EnablePending, machine.state)
        assertEquals(spec, machine.spec)
    }

    @Test
    fun enablePendingBecomesPoolWhenLeasesReachZero() {
        machine.enable(spec, activeLeases = 2)

        machine.onLeasesChanged(1)
        assertEquals(PoolState.EnablePending, machine.state)

        machine.onLeasesChanged(0)
        assertEquals(PoolState.Pool, machine.state)
        assertEquals(spec, machine.spec)
    }

    @Test
    fun disableInEnablePendingGoesToOnDemandRegardlessOfLeases() {
        machine.enable(spec, activeLeases = 2)

        machine.disable(activeLeases = 2)

        assertEquals(PoolState.OnDemand, machine.state)
        assertNull(machine.spec)
    }

    @Test
    fun disablePoolWithoutLeasesGoesToOnDemand() {
        machine.enable(spec, activeLeases = 0)

        machine.disable(activeLeases = 0)

        assertEquals(PoolState.OnDemand, machine.state)
        assertNull(machine.spec)
    }

    @Test
    fun disablePoolWithLeasesGoesToDraining() {
        machine.enable(spec, activeLeases = 0)

        machine.disable(activeLeases = 3)

        assertEquals(PoolState.Draining, machine.state)
        assertEquals(spec, machine.spec)
    }

    @Test
    fun drainingBecomesOnDemandWhenLeasesReachZero() {
        machine.enable(spec, activeLeases = 0)
        machine.disable(activeLeases = 1)

        machine.onLeasesChanged(0)

        assertEquals(PoolState.OnDemand, machine.state)
        assertNull(machine.spec)
    }

    @Test
    fun leasesChangedIsNoOpInOnDemandAndPool() {
        machine.onLeasesChanged(0)
        assertEquals(PoolState.OnDemand, machine.state)

        machine.enable(spec, activeLeases = 0)
        machine.onLeasesChanged(0)
        machine.onLeasesChanged(5)
        assertEquals(PoolState.Pool, machine.state)
    }

    @Test
    fun enableTwiceConflicts() {
        machine.enable(spec, activeLeases = 0)

        val error = assertFailsWith<PoolStateConflictException> {
            machine.enable(spec, activeLeases = 0)
        }

        assertEquals(
            "Pool is already enabled (iPhone 11 / iOS 26.5, state pool). Disable it first.",
            error.message
        )
    }

    @Test
    fun enableDuringDrainingConflicts() {
        machine.enable(spec, activeLeases = 0)
        machine.disable(activeLeases = 1)

        val error = assertFailsWith<PoolStateConflictException> {
            machine.enable(PoolSpec("iPhone 15", "iOS 18.0"), activeLeases = 1)
        }

        assertEquals(
            "Pool is already enabled (iPhone 11 / iOS 26.5, state draining). Disable it first.",
            error.message
        )
    }

    @Test
    fun enableDuringEnablePendingConflicts() {
        machine.enable(spec, activeLeases = 1)

        val error = assertFailsWith<PoolStateConflictException> {
            machine.enable(spec, activeLeases = 1)
        }

        assertEquals(
            "Pool is already enabled (iPhone 11 / iOS 26.5, state enable_pending). Disable it first.",
            error.message
        )
    }

    @Test
    fun disableInOnDemandConflicts() {
        val error = assertFailsWith<PoolStateConflictException> { machine.disable(activeLeases = 0) }

        assertEquals("Pool is not enabled (state on_demand).", error.message)
    }

    @Test
    fun disableInDrainingConflicts() {
        machine.enable(spec, activeLeases = 0)
        machine.disable(activeLeases = 1)

        val error = assertFailsWith<PoolStateConflictException> { machine.disable(activeLeases = 1) }

        assertEquals("Pool is not enabled (state draining).", error.message)
    }

    @Test
    fun createRejectedWhilePendingAndDraining() {
        machine.enable(spec, activeLeases = 1)
        assertFalse(machine.acceptsCreate())

        machine.disable(activeLeases = 1)
        machine.enable(spec, activeLeases = 0)
        machine.disable(activeLeases = 1)
        assertEquals(PoolState.Draining, machine.state)
        assertFalse(machine.acceptsCreate())
    }
}

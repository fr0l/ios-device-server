package com.badoo.automation.deviceserver.ios

import com.badoo.automation.deviceserver.auth.QuotaExceededException
import com.badoo.automation.deviceserver.deviceDTOStub
import com.badoo.automation.deviceserver.host.IDeviceNode
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.mockThis
import org.mockito.kotlin.whenever
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import kotlin.test.assertFailsWith

class ActiveDevicesTest {

    @Test
    fun releaseOfExpiredLeaseUnregistersAndRethrows() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()
        whenever(node.deleteReleaseDeviceForTests("ref1", "test")).thenThrow(LeaseExpiredException("gone"))
        activeDevices.registerDevice("ref1", node, null)

        assertFailsWith<LeaseExpiredException> { activeDevices.releaseDevice("ref1", "test") }
        assertTrue(activeDevices.deviceRefs().isEmpty())
    }

    @Test
    fun failedReleaseKeepsEntryForRetry() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()
        whenever(node.deleteReleaseDeviceForTests("ref1", "test")).thenThrow(RuntimeException("slot busy"))
        activeDevices.registerDevice("ref1", node, null)

        assertFailsWith<RuntimeException> { activeDevices.releaseDevice("ref1", "test") }
        assertEquals(setOf("ref1"), activeDevices.deviceRefs())
    }

    @Ignore
    @Test
    fun deviceListShouldIgnoreDisconnectedDevices() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()

        whenever(node.getDeviceDTO("ref1")).thenReturn(deviceDTOStub("ref1"))
        whenever(node.getDeviceDTO("ref2")).thenThrow(DeviceNotFoundException(""))
        whenever(node.getDeviceDTO("ref3")).thenReturn(deviceDTOStub("ref3"))

        activeDevices.registerDevice("ref1", node, null)
        activeDevices.registerDevice("ref2", node, null)
        activeDevices.registerDevice("ref3", node, null)

        val list = activeDevices.deviceList()

        assertEquals(listOf("ref1", "ref3"), list.map { it.ref }.sorted())
        assertEquals(2, activeDevices.deviceRefs().size)
    }

    @Test
    fun ownerOfRegisteredLease() {
        val activeDevices = ActiveDevices()
        activeDevices.registerDevice("ref1", mockThis<IDeviceNode>(), "alice")

        assertEquals("alice", activeDevices.ownerOf("ref1"))
        assertEquals(null, activeDevices.ownerOf("unknown"))
    }

    @Test
    fun deviceListFiltersByOwner() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()
        whenever(node.getDeviceDTO("ref1")).thenReturn(deviceDTOStub("ref1"))
        whenever(node.getDeviceDTO("ref2")).thenReturn(deviceDTOStub("ref2"))
        activeDevices.registerDevice("ref1", node, "alice")
        activeDevices.registerDevice("ref2", node, "bob")

        assertEquals(listOf("ref1"), activeDevices.deviceList("alice").map { it.ref })
        assertEquals(listOf("ref1", "ref2"), activeDevices.deviceList(null).map { it.ref }.sorted())
    }

    @Test
    fun quotaCountsOnlyLiveLeasesOfThePrincipal() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()
        whenever(node.getDeviceDTO("live")).thenReturn(deviceDTOStub("live"))
        whenever(node.getDeviceDTO("expired")).thenThrow(LeaseExpiredException("gone"))
        whenever(node.getDeviceDTO("other")).thenReturn(deviceDTOStub("other"))
        activeDevices.registerDevice("live", node, "alice")
        activeDevices.registerDevice("expired", node, "alice")
        activeDevices.registerDevice("other", node, "bob")

        assertEquals("created", activeDevices.withinLeaseQuota("alice", 2) { "created" })
        val error = assertFailsWith<QuotaExceededException> { activeDevices.withinLeaseQuota("alice", 1) { "created" } }
        assertTrue(error.message!!.contains("1"))
        assertEquals("created", activeDevices.withinLeaseQuota("alice", null) { "created" })
    }

    @Test
    fun quotaHoldsUnderConcurrentCreates() {
        val activeDevices = ActiveDevices()
        val node = mockThis<IDeviceNode>()
        whenever(node.getDeviceDTO(org.mockito.kotlin.any())).thenAnswer { deviceDTOStub(it.getArgument(0)) }
        val counter = java.util.concurrent.atomic.AtomicInteger()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(8)

        val results = (1..16).map {
            executor.submit<Boolean> {
                try {
                    activeDevices.withinLeaseQuota("alice", 3) {
                        val ref = "ref${counter.incrementAndGet()}"
                        Thread.sleep(5)
                        activeDevices.registerDevice(ref, node, "alice")
                    }
                    true
                } catch (e: QuotaExceededException) {
                    false
                }
            }
        }.map { it.get() }
        executor.shutdown()

        assertEquals(3, results.count { it })
        assertEquals(3, activeDevices.deviceRefs().size)
    }
}

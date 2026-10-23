package com.badoo.automation.deviceserver.ios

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
}

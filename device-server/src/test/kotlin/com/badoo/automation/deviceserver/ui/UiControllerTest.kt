package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.host.pool.PoolCloneView
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class UiControllerTest {
    @Test
    fun marksPoolClonesAndUnmanaged() {
        val since = Instant.parse("2026-12-17T09:00:00Z")
        val controller = UiController(
            booted = {
                listOf(
                    BootedSimulator("A", "iPhone 11 clone 1", "iOS 26.5"),
                    BootedSimulator("B", "iPhone 11 clone 2", "iOS 26.5"),
                    BootedSimulator("C", "iPhone 11", "iOS 26.5")
                )
            },
            poolClones = {
                listOf(
                    PoolCloneView("A", "ready", null, null),
                    PoolCloneView("B", "leased", "ref-1", since),
                    PoolCloneView("D", "warming", null, null)
                )
            },
            memoryByUdid = { mapOf("A" to 1.4, "C" to 2.0) }
        )

        val rows = controller.simulators().simulators.associateBy { it.udid }

        assertEquals(listOf("pool", "pool", "pool", "unmanaged"), controller.simulators().simulators.map { it.kind })
        assertEquals("ready", rows.getValue("A").status)
        assertEquals(1.4, rows.getValue("A").memoryGb)
        assertEquals("leased", rows.getValue("B").status)
        assertEquals("ref-1", rows.getValue("B").ref)
        assertEquals(since, rows.getValue("B").leasedSince)
        assertEquals("unmanaged", rows.getValue("C").status)
        assertEquals("warming", rows.getValue("D").status)
    }
}

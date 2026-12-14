package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PoolSpecTest {
    private val spec = PoolSpec(model = "iPhone 11", os = "iOS 26.5")

    private fun caps(
        model: String? = "iPhone 11",
        os: String? = "iOS 26.5",
        clone: Boolean = true,
        deviceType: DeviceType? = null
    ) = DesiredCapabilities(null, model, os, isSimulatorClone = clone, deviceType = deviceType)

    @Test
    fun matchesSameModelAndOs() = assertTrue(spec.matches(caps()))

    @Test
    fun matchesOsWithoutPrefix() = assertTrue(spec.matches(caps(os = "26.5")))

    @Test
    fun rejectsOtherModel() = assertFalse(spec.matches(caps(model = "iPhone 15")))

    @Test
    fun rejectsOtherOs() = assertFalse(spec.matches(caps(os = "iOS 18.0")))

    @Test
    fun rejectsMissingModelOrOs() {
        assertFalse(spec.matches(caps(model = null)))
        assertFalse(spec.matches(caps(os = null)))
    }

    @Test
    fun rejectsUdidPinnedRequest() =
        assertFalse(spec.matches(DesiredCapabilities("A1B2C3D4-0000-0000-0000-000000000000", "iPhone 11", "iOS 26.5")))

    @Test
    fun rejectsBaseSimulatorRequest() = assertFalse(spec.matches(caps(clone = false)))

    @Test
    fun rejectsDeviceType() = assertFalse(spec.matches(caps(deviceType = DeviceType.Device)))

    @Test
    fun rejectsOtherUseWda() {
        assertFalse(spec.matches(caps().copy(useWda = true)))
        assertTrue(spec.copy(useWda = true).matches(caps().copy(useWda = true)))
    }

    @Test
    fun mismatchMessageNamesWda() {
        assertEquals(
            "Pool serves only iPhone 11 / iOS 26.5 clones without WDA; requested one with WDA. " +
                "Disable the pool to get other devices.",
            spec.mismatchMessage(caps().copy(useWda = true))
        )
    }

    @Test
    fun mismatchMessageNamesBoth() {
        assertEquals(
            "Pool serves only iPhone 11 / iOS 26.5; requested iPhone 15 / iOS 26.5. " +
                "Disable the pool to get other devices.",
            spec.mismatchMessage(caps(model = "iPhone 15"))
        )
    }

    @Test
    fun matchesBlankUdidAsAbsent() =
        assertTrue(spec.matches(DesiredCapabilities("", "iPhone 11", "iOS 26.5", deviceType = DeviceType.Simulator)))

    @Test
    fun mismatchMessageNamesBaseSimulatorRequest() {
        assertEquals(
            "Pool serves only cloned simulators of iPhone 11 / iOS 26.5; requested a base simulator. " +
                "Disable the pool to get other devices.",
            spec.mismatchMessage(caps(clone = false))
        )
    }

    @Test
    fun mismatchMessageNamesUdidRequest() {
        val udid = "A1B2C3D4-0000-0000-0000-000000000000"
        assertEquals(
            "Pool serves only cloned simulators of iPhone 11 / iOS 26.5; requested udid $udid. " +
                "Disable the pool to get other devices.",
            spec.mismatchMessage(DesiredCapabilities(udid, "iPhone 11", "iOS 26.5"))
        )
    }

    @Test
    fun mismatchMessageNamesDeviceRequest() {
        assertEquals(
            "Pool serves only cloned simulators of iPhone 11 / iOS 26.5; requested a real device. " +
                "Disable the pool to get other devices.",
            spec.mismatchMessage(caps(os = "26.5", deviceType = DeviceType.Device))
        )
    }

    @Test
    fun convertsToCloneSimulatorCapabilities() {
        val wdaSpec = spec.copy(useWda = true)

        assertEquals(
            DesiredCapabilities(null, "iPhone 11", "iOS 26.5", true, true, DeviceType.Simulator),
            wdaSpec.toDesiredCapabilities()
        )
    }

    @Test
    fun interactiveProfileStartsTheDriver() =
        assertTrue(PoolSpec("m", "iOS 26.5", profile = PoolProfile.Interactive).withProfileApplied().useWda)

    @Test
    fun missingProfileFollowsUseWda() {
        org.junit.Assert.assertEquals(PoolProfile.Interactive, PoolSpec("m", "iOS 26.5", useWda = true).withProfileApplied().profile)
        org.junit.Assert.assertEquals(PoolProfile.Tests, PoolSpec("m", "iOS 26.5").withProfileApplied().profile)
    }

    @Test(expected = PoolSpecMismatchException::class)
    fun testsProfileWithDriverIsRejected() {
        PoolSpec("m", "iOS 26.5", useWda = true, profile = PoolProfile.Tests).withProfileApplied()
    }
}

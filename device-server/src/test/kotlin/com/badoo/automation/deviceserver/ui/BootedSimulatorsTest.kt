package com.badoo.automation.deviceserver.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock

class BootedSimulatorsTest {
    @Test
    fun parsesBootedDevicesWithOs() {
        val json = """
            {"devices": {
              "com.apple.CoreSimulator.SimRuntime.iOS-26-5": [
                {"udid": "00000000-0000-0000-0000-000000000001", "name": "iPhone 11 clone 1", "state": "Booted"},
                {"udid": "00000000-0000-0000-0000-000000000009", "name": "iPhone 11", "state": "Shutdown"}
              ],
              "com.apple.CoreSimulator.SimRuntime.iOS-18-0": [
                {"udid": "00000000-0000-0000-0000-000000000002", "name": "iPhone 15", "state": "Booted"}
              ]
            }}
        """.trimIndent()

        val booted = BootedSimulators(mock()).parse(json)

        assertEquals(
            listOf(
                BootedSimulator("00000000-0000-0000-0000-000000000001", "iPhone 11 clone 1", "iOS 26.5"),
                BootedSimulator("00000000-0000-0000-0000-000000000002", "iPhone 15", "iOS 18.0")
            ),
            booted
        )
    }
}

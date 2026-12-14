package com.badoo.automation.deviceserver

import com.badoo.automation.deviceserver.ios.device.ConfiguredDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.time.Duration

class DeviceServerConfigTest {

    @Test
    fun shouldDeserializeSimulatorsOnly() {
        val json = """
            {
                "timeouts": { "device": 600 },
                "simulators": { "limit": 10, "concurrent_boots": 2 }
            }
        """.trimIndent()

        val config = JsonMapper().fromJson<DeviceServerConfig>(json)

        assertEquals(600, config.timeouts["device"]?.toInt())
        assertNotNull(config.simulators)
        assertEquals(10, config.simulators!!.simulatorLimit)
        assertEquals(2, config.simulators.concurrentBoots)
        assertNull(config.devices)
        assertNull(config.publicHostName)
    }

    @Test
    fun shouldDeserializeDevicesOnly() {
        val json = """
            {
                "timeouts": {},
                "devices": {
                    "whitelist_apps": ["com.example.app"],
                    "uninstall_apps": true,
                    "configured": [{ "udid": "abc123" }]
                }
            }
        """.trimIndent()

        val config = JsonMapper().fromJson<DeviceServerConfig>(json)

        assertNull(config.simulators)
        assertNotNull(config.devices)
        assertEquals(setOf("com.example.app"), config.devices!!.whitelistApps)
        assertEquals(true, config.devices.uninstallApps)
        assertEquals(setOf(ConfiguredDevice("abc123")), config.devices.configuredDevices)
    }

    @Test
    fun shouldDeserializeSimulatorsAndDevices() {
        val json = """
            {
                "timeouts": { "device": 300 },
                "public_host": "myhost.local",
                "simulators": { "limit": 5 },
                "devices": { "configured": [] }
            }
        """.trimIndent()

        val config = JsonMapper().fromJson<DeviceServerConfig>(json)

        assertEquals("myhost.local", config.publicHostName)
        assertNotNull(config.simulators)
        assertNotNull(config.devices)
        assertEquals(5, config.simulators!!.simulatorLimit)
    }

    @Test
    fun shouldDeserializeDefaults() {
        val config = JsonMapper().fromJson<DeviceServerConfig>("{}")

        assertEquals(emptyMap<String, String>(), config.timeouts)
        assertNull(config.publicHostName)
        assertNull(config.simulators)
        assertNull(config.devices)
    }

    @Test
    fun publicHostIsLoopbackUnlessConfigured() {
        assertEquals("127.0.0.1", JsonMapper().fromJson<DeviceServerConfig>("{}").publicHost())
        assertEquals("192.168.65.5", JsonMapper().fromJson<DeviceServerConfig>("""{"public_host": "192.168.65.5"}""").publicHost())
    }

    @Test
    fun simulatorsConfigShouldHaveDefaults() {
        val config = JsonMapper().fromJson<SimulatorsConfig>("{}")

        assertEquals(5, config.simulatorLimit)
        assertEquals(1, config.concurrentBoots)
        assertEquals(emptyList<String>(), config.disabledSimulatorServices)
        assertEquals(false, config.shutdownSimulators)
    }

    @Test
    fun devicesConfigShouldHaveDefaults() {
        val config = JsonMapper().fromJson<DevicesConfig>("{}")

        assertEquals(emptySet<String>(), config.whitelistApps)
        assertEquals(false, config.uninstallApps)
        assertEquals(emptySet<ConfiguredDevice>(), config.configuredDevices)
    }

    @Test
    fun ciIsOffUnlessTheDeploymentSaysSo() {
        assertEquals(false, JsonMapper().fromJson<DeviceServerConfig>("{}").ci)
        assertEquals(true, JsonMapper().fromJson<DeviceServerConfig>("""{"ci": true}""").ci)
    }

    @Test
    fun leaseTimeoutDefaultsTo3600Seconds() {
        assertEquals(Duration.ofSeconds(3600), DeviceServerConfig().deviceLeaseTimeout)
    }

    @Test
    fun leaseTimeoutReadsTimeoutsDevice() {
        val config = DeviceServerConfig(timeouts = mapOf("device" to "600"))

        assertEquals(Duration.ofSeconds(600), config.deviceLeaseTimeout)
    }

    @Test
    fun leaseTimeoutIgnoresNonPositive() {
        val config = DeviceServerConfig(timeouts = mapOf("device" to "0"))

        assertEquals(Duration.ofSeconds(3600), config.deviceLeaseTimeout)
    }

    @Test
    fun leaseTimeoutIgnoresNonNumeric() {
        val config = DeviceServerConfig(timeouts = mapOf("device" to "soon"))

        assertEquals(Duration.ofSeconds(3600), config.deviceLeaseTimeout)
    }

    @Test
    fun shouldDeserializeAuthAndArtifacts() {
        val json = """
            {
                "auth": { "required": false, "tokens_file": "/etc/device-server/tokens.json", "default_lease_quota": 2 },
                "artifacts": { "allowed_hosts": ["ci.example.com"], "max_download_bytes": 1000 }
            }
        """.trimIndent()

        val config = JsonMapper().fromJson<DeviceServerConfig>(json)

        assertEquals(false, config.auth?.required)
        assertEquals("/etc/device-server/tokens.json", config.auth?.tokensFile)
        assertEquals(2, config.auth?.defaultLeaseQuota)
        assertEquals(setOf("lease"), config.auth?.anonymousScopes)
        assertEquals(listOf("ci.example.com"), config.artifacts.allowedHosts)
        assertEquals(1000L, config.artifacts.maxDownloadBytes)
    }

    @Test
    fun authAndArtifactsDefaultToLegacyBehaviour() {
        val config = JsonMapper().fromJson<DeviceServerConfig>("{}")

        assertNull(config.auth)
        assertNull(config.artifacts.allowedHosts)
    }
}

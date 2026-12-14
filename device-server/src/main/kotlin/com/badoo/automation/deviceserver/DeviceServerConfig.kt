package com.badoo.automation.deviceserver

import com.badoo.automation.deviceserver.artifacts.ArtifactsConfig
import com.badoo.automation.deviceserver.auth.AuthConfig
import com.badoo.automation.deviceserver.health.HealthConfig
import com.badoo.automation.deviceserver.ios.device.ConfiguredDevice
import com.badoo.automation.deviceserver.util.NetworkUtils
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Duration

@JsonIgnoreProperties(ignoreUnknown = true)
data class DeviceServerConfig(
    val timeouts: Map<String, String> = emptyMap(),

    @JsonProperty("public_host")
    val publicHostName: String? = null,

    /**
     * Set by the CI deployment. CI hosts are strict: base simulators must be prepared, and with no `devices.configured`
     * every attached device is used. Elsewhere (laptops) missing base simulators are created and only the configured
     * devices are used.
     */
    val ci: Boolean = false,

    val simulators: SimulatorsConfig? = null,
    val devices: DevicesConfig? = null,
    val health: HealthConfig = HealthConfig(),

    /** Absent: no authentication, every caller is the anonymous principal with every scope. */
    val auth: AuthConfig? = null,

    val artifacts: ArtifactsConfig = ArtifactsConfig()
) {
    /**
     * The host clients reach devices on. Local runs use the loopback, so the macOS firewall does not block them; CI
     * deployments set `public_host` to the Mac's address.
     */
    fun publicHost(): String = publicHostName ?: NetworkUtils.LOOPBACK

    /** `timeouts.device` in seconds; the default applies when absent, non-numeric or not positive. */
    @get:JsonIgnore
    val deviceLeaseTimeout: Duration
        get() = timeouts["device"]?.toLongOrNull()?.takeIf { it > 0 }?.let(Duration::ofSeconds)
            ?: Duration.ofSeconds(DEFAULT_LEASE_TIMEOUT_SECONDS)

    private companion object {
        const val DEFAULT_LEASE_TIMEOUT_SECONDS = 3600L
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SimulatorsConfig(
    @JsonProperty("limit")
    val simulatorLimit: Int = 5,

    @JsonProperty("concurrent_boots")
    val concurrentBoots: Int = 1,

    @JsonProperty("disabled_services")
    val disabledSimulatorServices: List<String> = emptyList(),

    @JsonProperty("shutdown_simulators")
    val shutdownSimulators: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class DevicesConfig(
    @JsonProperty("whitelist_apps")
    val whitelistApps: Set<String> = emptySet(),

    @JsonProperty("uninstall_apps")
    val uninstallApps: Boolean = false,

    @JsonProperty("configured")
    val configuredDevices: Set<ConfiguredDevice> = emptySet()
)

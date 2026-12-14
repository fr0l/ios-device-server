package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceType
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/** What pool clones are prepared for: agent interaction (driver started before hand-out) or client test runs. */
enum class PoolProfile {
    @JsonProperty("interactive") Interactive,
    @JsonProperty("tests") Tests
}

/** The single simulator model and OS the hot pool serves. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PoolSpec(
    val model: String,
    val os: String,
    @JsonProperty("use_wda") val useWda: Boolean = false,
    @JsonProperty("lease_timeout_minutes") val leaseTimeoutMinutes: Long? = null,
    val profile: PoolProfile? = null
) {
    /** [profile] decides [useWda]: the interactive profile needs the driver, the tests profile must not run one. */
    fun withProfileApplied(): PoolSpec = when (profile) {
        PoolProfile.Interactive -> copy(useWda = true)
        PoolProfile.Tests -> if (useWda) {
            throw PoolSpecMismatchException("Profile tests runs no driver; drop use_wda or use profile interactive")
        } else this
        null -> copy(profile = if (useWda) PoolProfile.Interactive else PoolProfile.Tests)
    }

    fun matches(caps: DesiredCapabilities): Boolean =
        caps.udid.isNullOrBlank() &&
            isSameSimulator(caps) &&
            caps.requestedDeviceType == DeviceType.Simulator &&
            caps.isSimulatorClone &&
            caps.useWda == useWda

    fun mismatchMessage(caps: DesiredCapabilities): String {
        val mismatch = if (isSameSimulator(caps) && isCloneRequest(caps)) {
            "Pool serves only $model / $os clones ${wdaLabel(useWda)}; requested one ${wdaLabel(caps.useWda)}"
        } else if (isSameSimulator(caps)) {
            "Pool serves only cloned simulators of $model / $os; requested ${otherKindOf(caps)}"
        } else {
            "Pool serves only $model / $os; requested ${caps.model ?: "any model"} / ${caps.os ?: "any OS"}"
        }
        return "$mismatch. Disable the pool to get other devices."
    }

    fun toDesiredCapabilities(): DesiredCapabilities = DesiredCapabilities(
        udid = null,
        model = model,
        os = os,
        useWda = useWda,
        isSimulatorClone = true,
        deviceType = DeviceType.Simulator
    )

    private val osVersion: String get() = os.substringAfter("iOS").trim()

    private fun isSameSimulator(caps: DesiredCapabilities): Boolean =
        caps.model == model && caps.osVersion == osVersion

    private fun isCloneRequest(caps: DesiredCapabilities): Boolean =
        caps.udid.isNullOrBlank() && caps.requestedDeviceType == DeviceType.Simulator && caps.isSimulatorClone

    private fun wdaLabel(wda: Boolean): String = if (wda) "with WDA" else "without WDA"

    private fun otherKindOf(caps: DesiredCapabilities): String = when {
        !caps.udid.isNullOrBlank() -> "udid ${caps.udid}"
        caps.requestedDeviceType != DeviceType.Simulator -> "a real device"
        else -> "a base simulator"
    }
}

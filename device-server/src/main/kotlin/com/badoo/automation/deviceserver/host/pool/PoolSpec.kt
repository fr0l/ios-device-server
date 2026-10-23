package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceType
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

/** The single simulator model and OS the hot pool serves. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PoolSpec(
    val model: String,
    val os: String,
    @JsonProperty("use_wda") val useWda: Boolean = false,
    @JsonProperty("lease_timeout_minutes") val leaseTimeoutMinutes: Long? = null
) {
    fun matches(caps: DesiredCapabilities): Boolean =
        caps.udid == null &&
            caps.model == model &&
            caps.osVersion == osVersion &&
            caps.requestedDeviceType == DeviceType.Simulator &&
            caps.isSimulatorClone

    fun mismatchMessage(caps: DesiredCapabilities): String =
        "Pool serves only $model / $os; requested ${caps.model ?: "any model"} / " +
            "${caps.os ?: "any OS"}. Disable the pool to get other devices."

    fun toDesiredCapabilities(): DesiredCapabilities = DesiredCapabilities(
        udid = null,
        model = model,
        os = os,
        useWda = useWda,
        isSimulatorClone = true,
        deviceType = DeviceType.Simulator
    )

    private val osVersion: String get() = os.substringAfter("iOS").trim()
}

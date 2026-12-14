package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.data.UDID
import java.net.URI

/** The simulator currently backing a lease; resolved per request because a reset swaps it. */
data class LeaseTarget(val ref: DeviceRef, val udid: UDID, val driverEndpoint: URI)

package com.badoo.automation.deviceserver.controllers

import com.badoo.automation.deviceserver.host.management.DeviceManager
import com.badoo.automation.deviceserver.host.pool.PoolSpec
import com.badoo.automation.deviceserver.host.pool.PoolStateConflictException
import com.badoo.automation.deviceserver.host.pool.PoolStatusDto

class PoolController(private val deviceManager: DeviceManager) {
    fun enable(spec: PoolSpec): PoolStatusDto = deviceManager.enablePool(spec.withProfileApplied())

    fun disable(): PoolStatusDto = deviceManager.disablePool()

    fun recycle(spec: PoolSpec?): PoolStatusDto = deviceManager.recyclePool(spec?.withProfileApplied())

    fun recycleClone(udid: String): PoolStatusDto = deviceManager.recyclePoolClone(udid)

    fun status(): PoolStatusDto =
        deviceManager.poolStatus() ?: throw PoolStateConflictException("Simulators are not enabled on this server.")
}

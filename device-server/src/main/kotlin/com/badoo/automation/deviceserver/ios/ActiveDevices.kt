package com.badoo.automation.deviceserver.ios

import com.badoo.automation.deviceserver.auth.QuotaExceededException
import com.badoo.automation.deviceserver.data.DeviceDTO
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.host.IDeviceNode
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

data class SessionEntry(
    val ref: DeviceRef,
    val node: IDeviceNode,
    val userId: String?
)

class ActiveDevices(
        private val sessionId: String = "defaultSessionId",
) {
    private val devices: MutableMap<DeviceRef, SessionEntry> = ConcurrentHashMap()
    private val quotaLocks: MutableMap<String, Any> = ConcurrentHashMap()
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)

    fun deviceRefs(): Set<DeviceRef> {
        return devices.keys
    }

    /** Leases of [userId], or of everyone when null. */
    fun deviceList(userId: String? = null): List<DeviceDTO> {
        val disconnected = mutableListOf<DeviceRef>()

        val list = devices.filter { userId == null || it.value.userId == userId }.map {
            try {
                it.value.node.getDeviceDTO(it.value.ref)
            } catch (ex: LeaseExpiredException) {
                // Kept registered so later calls still answer 410; dropped on release or delete.
                null
            } catch (ex: DeviceNotFoundException) {
                disconnected.add(it.key)
                null
            }
        }.filterNotNull()

        disconnected.forEach { unregisterDeleteDevice(it) }

        return list
    }

    fun registerDevice(ref: DeviceRef, node: IDeviceNode, userId: String?) {
        devices[ref] = SessionEntry(ref, node, userId)
    }

    fun unregisterNodeDevices(node: IDeviceNode) {
        devices.entries
                .filter { it.value.node == node }
                .forEach { unregisterDeleteDevice(it.key) }
    }

    private fun tryGetNodeFor(ref: DeviceRef): IDeviceNode? {
        val sessionEntry = devices[ref]
        if (sessionEntry != null) {
            return sessionEntry.node
        } else {
            return null
        }
    }

    fun getNodeFor(ref: DeviceRef): IDeviceNode {
        val node = tryGetNodeFor(ref)
        if (node == null) {
            throw DeviceNotFoundException("Device [$ref] not found in [$sessionId] activeDevices")
        } else {
            return node
        }
    }

    fun getStatus(): String {
        return devices
                .map { "\n" + it.key to it.value }
                .toString()
    }

    fun unregisterDeleteDevice(ref: DeviceRef) {
        devices.remove(ref)
    }

    fun deleteSimulatorWithForce(ref: DeviceRef, reason: String) {
        logger.debug("Deleting a device due to reason: $reason")
        val session = sessionByRef(ref)
        try {
            session.node.deleteSimulatorWithForce(ref, reason)
        } finally {
            // Force means the entry goes even when the lease already expired (410) or the delete failed.
            unregisterDeleteDevice(session.ref)
        }
    }

    fun releaseDevice(ref: DeviceRef, reason: String) {
        logger.debug("Releasing a device due to reason: $reason")
        val session = sessionByRef(ref)
        try {
            session.node.deleteReleaseDeviceForTests(session.ref, reason)
        } catch (e: LeaseExpiredException) {
            // the lease is already gone; other failures keep the entry so the user can retry
            unregisterDeleteDevice(session.ref)
            throw e
        }
        unregisterDeleteDevice(session.ref)
    }

    fun releaseDevices(entries: List<DeviceRef>, reason: String) {
        logger.debug("Releasing active devices: ${entries.joinToString(", ")}")
        if (entries == null || entries.isEmpty()) {
            logger.debug("Nothing to release as active devices list is empty")
            return
        }

        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val tasks: List<Future<*>> = entries.map {
            executor.submit {
                try {
                    releaseDevice(it, reason)
                } catch (e: RuntimeException) {
                    logger.warn("Failed to release device $it", e)
                }
            }
        }

        executor.shutdown()

        tasks.forEach { it.get() }

        try {
            executor.awaitTermination(120, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            logger.error("Failed to awaitTermination while releasing devices due to issue. ${e.javaClass.name}, ${e.message}", e)
            Thread.currentThread().interrupt()
        }
    }

    fun ownerOf(ref: DeviceRef): String? = devices[ref]?.userId

    /**
     * Runs [create], which registers the new lease, only while [userId] holds fewer than [quota] live leases. Creates
     * of one principal run one at a time so concurrent requests cannot overshoot; null [quota] means no limit.
     */
    fun <T> withinLeaseQuota(userId: String, quota: Int?, create: () -> T): T {
        if (quota == null) return create()
        synchronized(quotaLocks.computeIfAbsent(userId) { Any() }) {
            val live = devices.values.count { it.userId == userId && isLive(it) }
            if (live >= quota) {
                throw QuotaExceededException("Principal \"$userId\" already holds $live of $quota allowed leases")
            }
            return create()
        }
    }

    private fun isLive(entry: SessionEntry): Boolean =
        try {
            entry.node.getDeviceDTO(entry.ref)
            true
        } catch (e: DeviceNotFoundException) {
            false // also LeaseExpiredException: kept registered for 410 answers, but no longer counted
        } catch (e: RuntimeException) {
            logger.warn("Counting lease ${entry.ref} against the quota: its state is unknown", e)
            true
        }

    fun getUserDeviceRefs(userId: String): List<DeviceRef> {
        return devices.filter { it.value.userId == userId }.map { it.key }
    }

    private fun sessionByRef(ref: String): SessionEntry {
        return devices[ref] ?: throw DeviceNotFoundException("Device [$ref] not found in active devices")
    }

}

package com.badoo.automation.deviceserver.host

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.SimulatorsDto
import com.badoo.automation.deviceserver.data.UDID
import com.badoo.automation.deviceserver.host.pool.BaseSimulatorMissingException
import com.badoo.automation.deviceserver.repository.SimulatorRegistry
import com.badoo.automation.deviceserver.repository.SimulatorRepository
import com.badoo.automation.deviceserver.simctl.SimCtlException
import com.badoo.automation.deviceserver.simctl.SimulatorTempFiles
import com.badoo.automation.deviceserver.simctl.models.DeviceType
import com.badoo.automation.deviceserver.simctl.models.Simulator
import com.badoo.automation.deviceserver.simctl.models.SimulatorPlatform
import com.badoo.automation.deviceserver.simctl.models.SimulatorRuntime
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.RuntimeException

class SimulatorProvider(
    val remote: IRemote,
    private val simulatorRepository: SimulatorRepository,
    private val simulatorRegistry: SimulatorRegistry,
    private val simulatorTempFiles: SimulatorTempFiles = SimulatorTempFiles(),
    private val createMissingBaseSimulators: Boolean = true
) {
    private val logger = LoggerFactory.getLogger(javaClass.simpleName)

    fun syncSimulatorsWithRegistry() {
        val simulators = listSimulators()
        simulators.baseSimulators.forEach { baseSimulator: Simulator ->
            val simulator = simulatorRepository.findSimulatorByUdid(baseSimulator.udid)
            if (simulator == null) {
                simulatorRegistry.removeSimulator(baseSimulator.udid)
            }
        }

        simulators.clonedSimulators.forEach { clonedSimulator: Simulator ->
            val simulator = simulatorRepository.findSimulatorByUdid(clonedSimulator.udid)
            if (simulator == null) {
                simulatorRegistry.removeSimulator(clonedSimulator.udid)
            }
        }
    }

    // Pool spawns run in parallel; one model and OS must still get exactly one base simulator.
    private val baseSimulatorLock = Any()

    fun createBaseSimulator(desiredCaps: DesiredCapabilities): Simulator = synchronized(baseSimulatorLock) {
        val deviceType: DeviceType = desiredCaps.toDeviceType(simulatorRepository)
        val runtime = desiredCaps.toRuntime(simulatorRepository)

        registeredBaseSimulator(deviceType, runtime)?.let { return it }

        val simulator = simulatorRepository.createSimulator(deviceType.name, deviceType, runtime)
            ?: throw RuntimeException("Failed to create base simulator with deviceName: ${desiredCaps.model ?: "null"}, deviceType: ${deviceType}, runtime: $runtime")
        simulatorRegistry.addBaseSimulator(simulator)
        simulator
    }

    fun createSimulatorClone(desiredCaps: DesiredCapabilities, usedUdids: Set<String>): Simulator {
        if (desiredCaps.udid != null && desiredCaps.udid.isNotBlank()) {
            return provideSimulatorByUdid(usedUdids = usedUdids, udid = desiredCaps.udid, simulators = simulatorRepository.listDevices().values.flatten())
        }

        val baseSimulator = synchronized(baseSimulatorLock) {
            findBaseSimulator(desiredCaps)
                // A laptop that never had this model and OS (or a new Xcode) gets its base simulator now
                ?: createBaseSimulator(desiredCaps).also {
                    logger.info("Created base simulator ${it.udid} for ${it.deviceTypeIdentifier} and ${it.runtimeIdentifier}")
                }
        }

        val clone = simulatorRepository.cloneSimulator(baseSimulator) ?: throw RuntimeException("Unable to clone base simulator: $baseSimulator")
        simulatorRegistry.addClonedSimulator(clone)
        return clone
    }

    /** Throws [BaseSimulatorMissingException] when no clone of [desiredCaps] could be raised; clones nothing. */
    fun checkCloneable(desiredCaps: DesiredCapabilities) {
        synchronized(baseSimulatorLock) { findBaseSimulator(desiredCaps) }
    }

    /** The registered base simulator, or null when there is none and one may be created. */
    private fun findBaseSimulator(desiredCaps: DesiredCapabilities): Simulator? {
        val (deviceType, runtime) = try {
            desiredCaps.toDeviceType(simulatorRepository) to desiredCaps.toRuntime(simulatorRepository)
        } catch (e: SimCtlException) {
            throw e // simctl itself failed: transient, not a missing base
        } catch (e: RuntimeException) {
            throw BaseSimulatorMissingException(e.message ?: e.toString(), e)
        }
        return registeredBaseSimulator(deviceType, runtime) ?: when {
            createMissingBaseSimulators -> null
            else -> throw BaseSimulatorMissingException("Base simulator not found for device type: $deviceType and runtime: $runtime")
        }
    }

    fun deleteSimulator(udid: UDID) {
        simulatorRepository.deleteSimulator(udid)
        simulatorRegistry.removeSimulator(udid)
        simulatorTempFiles.delete(udid)
    }

    /** Deletes temp files of simulators that no longer exist. */
    fun deleteOrphanTempFiles(): List<File> = simulatorTempFiles.deleteOrphans {
        simulatorRepository.listDevices().values.flatten().map { it.udid }.toSet()
    }

    /**
     * Deletes clones left on disk (registered, or named like ours) that [inUse] does not hold, e.g. after a restart
     * or a failed release. Base simulators are never touched.
     */
    /** [inUse] returns null when the caller cannot tell which clones are in use now; nothing is deleted then. */
    fun deleteOrphanClones(inUse: () -> Set<UDID>?): List<UDID> {
        val registeredClones = simulatorRegistry.getClonedSimulators().map { it.udid }.toSet()
        val baseSimulators = simulatorRegistry.getBaseSimulators().map { it.udid }.toSet()
        val clones = simulatorRepository.listDevices().values.flatten()
            .filter { (it.udid in registeredClones || simulatorRepository.isClone(it)) && it.udid !in baseSimulators }
            .map { it.udid }
        // Taken after listing, so a clone being created right now is either not listed or already in use.
        val used = inUse() ?: return emptyList()
        return clones.filterNot { it in used }.filter { udid ->
            try {
                simulatorRepository.shutdownSimulator(udid)
                deleteSimulator(udid)
                true
            } catch (e: Exception) {
                logger.warn("Failed to delete orphan simulator clone $udid: $e")
                false
            }
        }
    }

    fun listSimulators(): SimulatorsDto {
        return SimulatorsDto(
            baseSimulators = simulatorRegistry.getBaseSimulators(),
            clonedSimulators = simulatorRegistry.getClonedSimulators(),
            allSimulators = simulatorRepository.listDevices().values.flatten().toSet()
        )
    }

    /**
     * The registered base simulator for [deviceType] and [runtime], checked against simctl on every request: one
     * deleted with `simctl delete`, or left without its data directory, is forgotten so a laptop creates a new one.
     */
    private fun registeredBaseSimulator(deviceType: DeviceType, runtime: SimulatorRuntime): Simulator? {
        val record = simulatorRegistry.getBaseSimulators().find {
            it.deviceTypeIdentifier == deviceType.identifier && it.runtimeIdentifier == runtime.runtimeIdentifier
        } ?: return null

        val simulator = simulatorRepository.findSimulatorByUdid(record.udid)
        if (simulator != null && File(simulator.dataPath).isDirectory) {
            return simulator
        }

        // simctl clone of a simulator without data/ fails with "Device was allocated but was stuck in creation state"
        val problem = if (simulator == null) "no longer exists" else "has no data directory ${simulator.dataPath}"
        logger.warn("Base simulator ${record.udid} for $deviceType and $runtime $problem. Forgetting it")
        simulatorRegistry.removeSimulator(record.udid)
        return null
    }

    private fun provideSimulatorByUdid(usedUdids: Set<String>, udid: String, simulators: List<Simulator>): Simulator {
        if (usedUdids.contains(udid)) {
            throw RuntimeException("Simulator with UDID ${udid} is already in use. List of used devices is $usedUdids")
        }

        val matched = simulators.find { it.udid == udid }

        if (matched == null) {
            throw RuntimeException("Unable to find requested device with UDID ${udid}. List of known devices is $simulators")
        }

        return matched
    }
}

private fun DesiredCapabilities.toDeviceType(simulatorRepository: SimulatorRepository): DeviceType {
    model?.let {
        return simulatorRepository.listDeviceTypes().find { deviceType -> deviceType.name == it }
            ?: throw RuntimeException("Unable to device type for desired capabilities: $this. Available runtimes: ${simulatorRepository.listDeviceTypes()}")
    }

    throw RuntimeException("Device \"model\" cannot be null. $this")
}

private fun DesiredCapabilities.toRuntime(simulatorRepository: SimulatorRepository): SimulatorRuntime {
    osVersion?.let {
        // tvOS, watchOS and visionOS runtimes have the same version numbers
        return simulatorRepository.listRuntimes().find { runtime ->
            runtime.version == it && runtime.platformIdentifier == SimulatorPlatform.IOS.platformIdentifier
        }
            ?: throw RuntimeException("Unable to find runtime for desired capabilities: $this. Available runtimes: ${simulatorRepository.listRuntimes()}")
    }

    throw RuntimeException("Device \"osVersion\" cannot be null. $this")
}

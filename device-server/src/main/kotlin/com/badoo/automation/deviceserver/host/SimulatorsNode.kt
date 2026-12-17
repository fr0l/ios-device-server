package com.badoo.automation.deviceserver.host

import com.badoo.automation.deviceserver.LogMarkers.Companion.DEVICE_REF
import com.badoo.automation.deviceserver.LogMarkers.Companion.HOSTNAME
import com.badoo.automation.deviceserver.LogMarkers.Companion.UDID
import com.badoo.automation.deviceserver.data.*
import com.badoo.automation.deviceserver.data.DeviceType
import com.badoo.automation.deviceserver.host.management.ApplicationBundle
import com.badoo.automation.deviceserver.host.management.PortAllocator
import com.badoo.automation.deviceserver.host.management.PublicPortPool
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.management.errors.OverCapacityException
import com.badoo.automation.deviceserver.host.pool.BaseSimulatorMissingException
import com.badoo.automation.deviceserver.host.pool.CloneLifecycle
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.LeaseTable
import com.badoo.automation.deviceserver.host.pool.PoolModeController
import com.badoo.automation.deviceserver.host.pool.PoolSpec
import com.badoo.automation.deviceserver.host.pool.PoolSpecMismatchException
import com.badoo.automation.deviceserver.host.pool.PoolState
import com.badoo.automation.deviceserver.host.pool.jsonName
import com.badoo.automation.deviceserver.host.pool.PoolStateConflictException
import com.badoo.automation.deviceserver.host.pool.PoolClone
import com.badoo.automation.deviceserver.host.pool.PoolCloneView
import com.badoo.automation.deviceserver.host.pool.PoolStatusDto
import com.badoo.automation.deviceserver.host.pool.SimulatorLease
import com.badoo.automation.deviceserver.host.pool.SpawnedSimulator
import com.badoo.automation.deviceserver.host.pool.UnsupportedResetException
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.ios.simulator.periodicTasksPool
import com.badoo.automation.deviceserver.repository.SimulatorRegistry
import com.badoo.automation.deviceserver.repository.SimulatorRepository
import com.badoo.automation.deviceserver.simctl.models.Simulator
import com.badoo.automation.deviceserver.util.AppInstaller
import com.badoo.automation.deviceserver.util.TcpRelay
import com.badoo.automation.deviceserver.util.WdaSimulatorBundles
import com.badoo.automation.deviceserver.util.deviceRefFromUDID
import com.badoo.automation.deviceserver.util.NetworkUtils
import com.badoo.automation.deviceserver.util.newLeaseRef
import com.badoo.automation.deviceserver.util.pollFor
import net.logstash.logback.marker.MapEntriesAppendingMarker
import org.slf4j.LoggerFactory
import java.io.File
import java.net.BindException
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Duration
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.collections.set
import kotlin.concurrent.withLock

class SimulatorsNode(
    val remote: IRemote,
    override val publicHostName: String,
    private val simulatorLimit: Int,
    concurrentBoots: Int,
    private val wdaSimulatorBundles: WdaSimulatorBundles,
    createMissingBaseSimulators: Boolean = true,
    private val concurrentBootsSemaphore: Semaphore = Semaphore(concurrentBoots, true),
    private val simulatorRepository: SimulatorRepository = SimulatorRepository(remote.commandExecutor),
    simulatorRegistry: SimulatorRegistry = SimulatorRegistry(
        registryFile = File(System.getProperty("user.home"), ".iosctl/simulator_registry_$publicHostName.json")
    ),
    private val simulatorProvider: SimulatorProvider = SimulatorProvider(
        remote, simulatorRepository, simulatorRegistry, createMissingBaseSimulators = createMissingBaseSimulators
    ),
    private val portAllocator: PortAllocator,
    private val publicPortPool: PublicPortPool,
    private val simulatorFactory: ISimulatorFactory = object : ISimulatorFactory {},
    private val disabledServices: List<String> = emptyList(),
    private val defaultLeaseTimeout: Duration = Duration.ofHours(1),
    private val clock: Clock = Clock.systemUTC(),
    private val relayFactory: (listen: Int, targetHost: String, target: Int) -> TcpRelay = ::TcpRelay
) : IDeviceNode {
    private val simulatorsBootExecutorService: ExecutorService = Executors.newFixedThreadPool(simulatorLimit)
    private val simulatorsDisposeExecutorService: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
    // Refills after release/reset, so their requests never wait for a simctl clone.
    private val poolRefillExecutorService: ExecutorService = Executors.newSingleThreadExecutor()
    private val prepareTasks = ConcurrentHashMap<String, Future<*>>()

    // Keyed by internal simulator id; holds every live simulator, including ones being disposed.
    private val createdSimulators = ConcurrentHashMap<String, ISimulator>()
    private val privatePortsById = ConcurrentHashMap<String, DeviceAllocatedPorts>()
    private val disposing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    // Spawns between simctl clone and registration in createdSimulators; orphan cleanup skips a run while any is.
    private val pendingSpawns = AtomicInteger()
    private val leases = LeaseTable(clock)
    // Short: guards lease removal against a reset's swap, so a removed lease never gets a new simulator.
    private val leasesLock = Any()

    private val logger = LoggerFactory.getLogger(javaClass.simpleName)
    private val logMarker = MapEntriesAppendingMarker(
        mapOf(
            HOSTNAME to remote.publicHostName
        )
    )

    // Node lock: pool mode and the decisions of create, reset and post-release refill. Taken before leasesLock.
    private val createSimulatorForTestsLock = ReentrantLock(true)

    // Read without the node lock (it is held across simctl calls); refreshed when a lock hold ends.
    @Volatile private var poolSnapshot: PoolStatusDto

    // Same idea for the dashboard, which polls often and must not queue behind a create
    @Volatile private var cloneSnapshot: List<PoolClone> = emptyList()

    private inline fun <T> underNodeLock(block: () -> T): T = createSimulatorForTestsLock.withLock {
        try {
            block()
        } finally {
            refreshSnapshots()
        }
    }

    private fun refreshSnapshots() {
        poolSnapshot = poolMode.status(leases.size)
        cloneSnapshot = poolMode.clones()
    }

    /** Runs [block] with the node lock released, so hand-out and release do not wait for a simctl clone. */
    private inline fun <T> outsideNodeLock(block: () -> T): T {
        val holds = createSimulatorForTestsLock.holdCount
        if (holds > 0) refreshSnapshots()
        repeat(holds) { createSimulatorForTestsLock.unlock() }
        try {
            return block()
        } finally {
            repeat(holds) { createSimulatorForTestsLock.lock() }
        }
    }

    private val poolMode = PoolModeController(simulatorLimit, defaultLeaseTimeout, object : CloneLifecycle {
        override fun spawn(spec: PoolSpec): SpawnedSimulator =
            outsideNodeLock { spawnSimulator(spec.toDesiredCapabilities(), isSimulatorClone = true) }

        override fun dispose(clone: SpawnedSimulator, reason: String) =
            disposeSimulator(clone.simulator, deleteOnDispose = true, reason)
    }, clock, currentLeases = { leases.size }, pendingDisposals = { if (restarting) disposing.size else 0 })

    // Set by a restart until every old clone, retired booting ones included, is deleted; a release keeps its fast refill
    @Volatile private var restarting = false

    init {
        poolSnapshot = poolMode.status(0)
    }

    // region: Pool mode
    fun enablePool(spec: PoolSpec): PoolStatusDto = underNodeLock {
        checkLeaseTimeout(spec)
        poolMode.checkCanEnable() // 409 before any simctl call
        checkCloneable(spec)
        poolMode.enable(spec, leases.size)
        logger.info(logMarker, "Pool enabled for ${spec.model} / ${spec.os}, state ${poolMode.state}")
        poolMode.status(leases.size)
    }

    /** Ends every lease and replaces every clone, with [newSpec] or the current spec. */
    fun recyclePool(newSpec: PoolSpec?): PoolStatusDto = underNodeLock {
        checkPoolState()
        val spec = newSpec?.also {
            checkLeaseTimeout(it)
            checkCloneable(it)
        } ?: requireNotNull(poolMode.spec)
        restarting = true
        leases.all().forEach { endLease(it.ref, "pool restarted") }
        poolMode.recycle(spec, leases.size)
        logger.info(logMarker, "Pool restarted for ${spec.model} / ${spec.os}")
        poolMode.status(leases.size)
    }

    /** Replaces the pool clone [udid]; a lease on it ends. */
    fun recycleClone(udid: String): PoolStatusDto = underNodeLock {
        checkPoolState()
        restarting = true
        val lease = leases.all().firstOrNull { it.current.simulator.udid == udid }
        val recycled = if (lease != null) endLease(lease.ref, "simulator restarted") else poolMode.recycleClone(udid, leases.size)
        if (!recycled) throw DeviceNotFoundException("No pool simulator $udid")
        logger.info(logMarker, "Pool simulator $udid restarted")
        poolMode.status(leases.size)
    }

    /** Every pool clone: ready and warming ones, then leased ones. */
    fun poolClones(): List<PoolCloneView> {
        // On-demand leases are not pool clones; the dashboard shows them as unmanaged
        if (poolSnapshot.state != PoolState.Pool) return emptyList()
        val free = cloneSnapshot.map { PoolCloneView(it.udid, it.state.name.lowercase(), null, null) }
        return free + leases.all().map { PoolCloneView(it.current.simulator.udid, "leased", it.ref, it.createdAt) }
    }

    private fun endLease(ref: DeviceRef, reason: String): Boolean {
        val lease = synchronized(leasesLock) { leases.end(ref, reason) } ?: return false
        releaseLease(lease, "lease_ended", reason)
        return true
    }

    private fun checkPoolState() {
        if (poolMode.state != PoolState.Pool) {
            throw PoolStateConflictException("Pool is ${poolMode.state.jsonName}; restart works only in pool state")
        }
    }

    private fun checkLeaseTimeout(spec: PoolSpec) {
        if (spec.leaseTimeoutMinutes != null && spec.leaseTimeoutMinutes <= 0) {
            throw PoolSpecMismatchException("lease_timeout_minutes must be positive")
        }
    }

    private fun checkCloneable(spec: PoolSpec) {
        try {
            simulatorProvider.checkCloneable(spec.toDesiredCapabilities())
        } catch (e: BaseSimulatorMissingException) {
            throw PoolSpecMismatchException(e.message ?: e.toString())
        }
    }

    fun disablePool(): PoolStatusDto = underNodeLock {
        poolMode.disable(leases.size)
        logger.info(logMarker, "Pool disabled, state ${poolMode.state}")
        poolMode.status(leases.size)
    }

    fun poolStatus(): PoolStatusDto = poolSnapshot
    // endregion

    // region: Simulator operations: Create, Delete
    override fun createDeviceForTests(desiredCaps: DesiredCapabilities): DeviceDTO {
        underNodeLock {
            if (poolMode.state == PoolState.OnDemand) {
                return createSimulatorForTests(desiredCaps, isSimulatorClone = desiredCaps.isSimulatorClone)
            }

            // No refill here: hand-out stays instant, the reconcile tick raises the replacement.
            val clone = poolMode.take(desiredCaps)
            // Pool caps, not the request's: a reset re-raises the clone the way the pool prepares them.
            return leaseSimulator(poolMode.cloneCaps, clone, deleteOnDispose = true, poolMode.leaseTimeout)
        }
    }

    private fun createSimulatorForTests(desiredCaps: DesiredCapabilities, isSimulatorClone: Boolean): DeviceDTO {
        underNodeLock {
            if (liveSimulatorsCount() >= simulatorLimit) {
                val message = "$this was asked for a newSimulator, but is already at capacity $simulatorLimit"
                logger.error(logMarker, message)
                throw OverCapacityException(message)
            }

            logger.info(logMarker, "Will create simulator for desired capabilities: $desiredCaps . ${Thread.currentThread().threadId()}")

            val spawned = spawnSimulator(desiredCaps, isSimulatorClone)
            // A udid-pinned request may name any simulator, base or hand-made, so it is never deleted.
            val deleteOnDispose = isSimulatorClone && desiredCaps.udid.isNullOrBlank()
            return leaseSimulator(desiredCaps, spawned, deleteOnDispose, defaultLeaseTimeout)
        }
    }

    private fun leaseSimulator(
        caps: DesiredCapabilities,
        spawned: SpawnedSimulator,
        deleteOnDispose: Boolean,
        timeout: Duration
    ): DeviceDTO {
        val host = remote.publicHostName
        val ref = newLeaseRef(host)
        val lease = try {
            startLease(ref, caps, spawned, deleteOnDispose, timeout)
        } catch (e: Exception) {
            disposeSimulator(spawned.simulator, deleteOnDispose, "Failed to start relays for $ref")
            throw e
        }

        leases.add(lease)
        logLeaseEvent(lease, "lease_created")
        logLeaseEvent(lease, "lease_attached")
        return lease.toDto()
    }

    /**
     * Binds the public ports itself instead of probing them: a port another process holds, or a child process briefly
     * inherited, fails the bind, and the next ports are tried. The failed ones go back to the end of the pool.
     */
    private fun startLease(
        ref: DeviceRef,
        caps: DesiredCapabilities,
        spawned: SpawnedSimulator,
        deleteOnDispose: Boolean,
        timeout: Duration
    ): SimulatorLease {
        var attempt = 1
        while (true) {
            val publicPorts = publicPortPool.allocateDAP(probe = false)
            val lease = SimulatorLease(
                ref, caps, publicPorts, remote.publicHostName, spawned.simulator, spawned.privatePorts,
                clock.instant(), timeout, deleteOnDispose,
                // The server reaches its own simulators over the loopback, which the macOS firewall does not filter.
                relayFactory = { listen, target -> relayFactory(listen, NetworkUtils.LOOPBACK, target) }
            )
            try {
                lease.start()
                return lease
            } catch (e: Exception) {
                lease.close()
                publicPortPool.deallocateDAP(publicPorts)
                if (e !is BindException || attempt == MAX_PUBLIC_PORT_ATTEMPTS) throw e
                logger.warn(simulatorMarker(ref, spawned.simulator.udid), "Lease $ref: ${e.message}; trying other public ports")
                attempt++
            }
        }
    }

    /** Swaps the lease's clone for a fresh one; ref, public endpoints and expiry stay the same. */
    fun resetDevice(ref: DeviceRef): DeviceDTO {
        val lease = leases.get(ref)
        if (!lease.deleteOnDispose) {
            throw UnsupportedResetException("Reset is supported only for cloned simulators")
        }

        // No capacity check: the old clone moves to disposing, so the extra one is transient.
        underNodeLock {
            try {
                val spawned = poolMode.takeForReset()
                    ?: outsideNodeLock { spawnSimulator(lease.userCaps, isSimulatorClone = true) }
                val previous = try {
                    synchronized(leasesLock) {
                        leases.get(ref) // a released or expired lease is terminal and must not get a new simulator
                        lease.swap(spawned.simulator, spawned.privatePorts)
                    }
                } catch (e: Exception) {
                    disposeSimulator(spawned.simulator, deleteOnDispose = true, "Lease $ref ended during reset")
                    throw e
                }
                disposeSimulator(previous, deleteOnDispose = true, "Reset of lease $ref")
                logger.info(
                    simulatorMarker(ref, spawned.simulator.udid, mapOf("lease_event" to "lease_reset", "old_udid" to previous.udid)),
                    "Lease $ref lease_reset, simulator ${previous.udid} replaced by ${spawned.simulator.udid}"
                )
                return lease.toDto()
            } finally {
                refillPoolAsync()
            }
        }
    }

    private fun spawnSimulator(desiredCaps: DesiredCapabilities, isSimulatorClone: Boolean): SpawnedSimulator {
        pendingSpawns.incrementAndGet()
        try {
            return registerNewSimulator(desiredCaps, isSimulatorClone)
        } finally {
            pendingSpawns.decrementAndGet()
        }
    }

    private fun registerNewSimulator(desiredCaps: DesiredCapabilities, isSimulatorClone: Boolean): SpawnedSimulator {
        val usedUdids = createdSimulators.map { it.value.udid }.toSet()

        val simulatorModel: Simulator = if (isSimulatorClone) {
            simulatorProvider.createSimulatorClone(desiredCaps, usedUdids)
        } else {
            simulatorProvider.createBaseSimulator(desiredCaps)
        }

        val id = deviceRefFromUDID(simulatorModel.udid, remote.publicHostName)
        val simLogMarker = MapEntriesAppendingMarker(
            mapOf(
                HOSTNAME to remote.hostName,
                UDID to simulatorModel.udid,
                DEVICE_REF to id
            )
        )

        logger.debug(simLogMarker, "Will create simulator $id")

        val privatePorts = portAllocator.allocateDAP()
        privatePortsById[id] = privatePorts

        val simulator = simulatorFactory.newSimulator(
            ref = id,
            remote = remote,
            simulatorModel = simulatorModel,
            privatePorts = privatePorts,
            wdaSimulatorBundles = wdaSimulatorBundles,
            useWda = desiredCaps.useWda,
            disabledServices = disabledServices
        )

        createdSimulators[id] = simulator
        prepareTasks[id] = simulatorsBootExecutorService.submit {
            simulator.bootAndPrepareSimulator(concurrentBootsSemaphore, isSimulatorClone)
        }

        logger.debug(simLogMarker, "Created simulator $id")

        return SpawnedSimulator(simulator, privatePorts)
    }

    // TODO: Remove simulator completely
    // This should be exposed and used not by tests but by infra code
    override fun deleteSimulatorWithForce(deviceRef: DeviceRef, reason: String) {
        val lease = removeLease(deviceRef)
        if (lease == null) {
            throwIfLeaseExpired(deviceRef)
            return
        }

        releaseLease(lease, "lease_released", "deleteSimulatorWithForce $reason")
        if (!lease.deleteOnDispose) {
            // Force also deletes kept simulators; their disposal is synchronous, so it is shut down by now.
            simulatorProvider.deleteSimulator(lease.simulator.udid)
        }
    }

    override fun deleteReleaseDeviceForTests(deviceRef: DeviceRef, reason: String): Boolean {
        val lease = removeLease(deviceRef)
        if (lease == null) {
            throwIfLeaseExpired(deviceRef)
            return false
        }

        releaseLease(lease, "lease_released", "deleteReleaseDeviceForTests $reason")
        return true
    }

    /** Unknown refs are not an error for release; expired ones answer 410. */
    private fun throwIfLeaseExpired(ref: DeviceRef) {
        try {
            leases.get(ref)
        } catch (e: LeaseExpiredException) {
            throw e
        } catch (e: DeviceNotFoundException) {
            // unknown
        }
    }

    private fun removeLease(ref: DeviceRef): SimulatorLease? = synchronized(leasesLock) { leases.remove(ref) }

    private fun releaseLease(lease: SimulatorLease, event: String, reason: String) {
        logLeaseEvent(lease, event)
        try {
            lease.close()
        } catch (e: Exception) {
            logger.error(simulatorMarker(lease.ref, lease.simulator.udid), "Failed to close relays of lease ${lease.ref}", e)
        }
        publicPortPool.deallocateDAP(lease.publicPorts)
        disposeSimulator(lease.simulator, lease.deleteOnDispose, "$reason ${lease.ref}")
        if (poolMode.state != PoolState.OnDemand) {
            underNodeLock { poolMode.onLeasesChanged(leases.size) }
            // After the dispose is scheduled, so the replacement clone does not wait for the old one's delete.
            refillPoolAsync()
        }
    }

    private fun refillPoolAsync() {
        if (poolMode.state != PoolState.Pool) return
        try {
            poolRefillExecutorService.execute {
                try {
                    underNodeLock { poolMode.refill(leases.size) }
                } catch (e: Exception) {
                    logger.error(logMarker, "Failed to refill the simulator pool", e)
                }
            }
        } catch (e: RejectedExecutionException) {
            logger.debug(logMarker, "Node is disposed; the pool is not refilled")
        }
    }

    /**
     * Clones are shut down and deleted in the background so their slot frees at once. Base and udid-pinned
     * simulators are reused by the next create, so they are released synchronously to keep two users off one.
     */
    private fun disposeSimulator(simulator: ISimulator, deleteOnDispose: Boolean, reason: String) {
        val id = simulator.ref
        disposing.add(id)

        val dispose = {
            try {
                simulator.release(reason)
                cancelPrepareSimulatorTask(id, reason)
                if (deleteOnDispose) {
                    simulatorProvider.deleteSimulator(simulator.udid)
                }
            } catch (e: Exception) {
                // A clone that failed to delete is left to the orphan clones cleanup, not kept holding a slot.
                logger.error(simulatorMarker(id, simulator.udid), "Failed to dispose simulator $id: $reason", e)
            } finally {
                underNodeLock {
                    createdSimulators.remove(id)
                    disposing.remove(id)
                }
                privatePortsById.remove(id)?.let { portAllocator.deallocateDAP(it) }
            }
        }

        if (!deleteOnDispose) return dispose()
        try {
            simulatorsDisposeExecutorService.submit(dispose)
        } catch (e: RejectedExecutionException) {
            dispose() // the node is shutting down; a clone back from simctl after that must still be deleted
        }
    }

    // Clones still inside simctl clone count too: a retired pool's in-flight clone registers only afterwards.
    private fun liveSimulatorsCount(): Int = createdSimulators.size - disposing.size + pendingSpawns.get()

    private fun simulatorMarker(ref: String, udid: String, extra: Map<String, String> = emptyMap()) =
        MapEntriesAppendingMarker(mapOf(HOSTNAME to remote.hostName, DEVICE_REF to ref, UDID to udid) + extra)

    private fun logLeaseEvent(lease: SimulatorLease, event: String) {
        val udid = lease.simulator.udid
        logger.info(simulatorMarker(lease.ref, udid, mapOf("lease_event" to event)), "Lease ${lease.ref} $event, simulator $udid")
    }

    private fun cancelPrepareSimulatorTask(deviceRef: DeviceRef, reason: String) {
        val task = prepareTasks[deviceRef]

        if (task == null || task.isDone) {
            return
        }

        val markerData = mutableMapOf(
            DEVICE_REF to deviceRef, "action_name" to "cancelRunningSimulatorTask", "action_reason" to reason
        )
        val marker = MapEntriesAppendingMarker(markerData)
        marker.add(logMarker)

        val startTime = System.nanoTime()
        task.cancel(true)

        pollFor(
            timeOut = Duration.ofSeconds(60),
            reasonName = "Waiting for async task to finish. Device: $deviceRef, reason: $reason",
            shouldReturnOnTimeout = true,
            retryInterval = Duration.ofMillis(50),
            logger = logger,
            marker = marker
        ) {
            task.isDone
        }

        val durationWaitingTime = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime)
        marker.add(MapEntriesAppendingMarker(mapOf("cancellation_wait_duration" to durationWaitingTime)))
        logger.info(marker, "Waited for async task to cancel and finish for Simulator $deviceRef while performing $reason. Waiting time took $durationWaitingTime ms")

        prepareTasks.remove(deviceRef)
    }
    // endregion

    // region: Node info operations: List Simulators, NodeInfo, getDeviceFor(ref)
    override fun list(): List<DeviceDTO> {
        return leases.all().map { it.toDto() }
    }

    override fun listAllSimulators(): SimulatorsDto {
        return simulatorProvider.listSimulators()
    }

    override fun getNodeInfo(): NodeInfo {
        return NodeInfo.getNodeInfo(remote)
    }

    override fun getDeviceFor(ref: DeviceRef): ISimulator = leases.get(ref).simulator

    /** The clone currently backing [ref] with its private ports; a reset swaps it. */
    fun leaseBacking(ref: DeviceRef): SpawnedSimulator = leases.get(ref).current
    // endregion

    // region: Node operations: Prepare & Reboot & Dispose
    override fun prepareNode() {
        logger.info(logMarker, "Preparing node ${remote.hostName}")
        simulatorRepository.dyldSharedCacheUpdate()
        simulatorProvider.syncSimulatorsWithRegistry()
        deleteOrphanClones()
        simulatorRepository.deleteUnavailableSimulators()
        simulatorProvider.listSimulators()
        simulatorRepository.listRuntimes()
        simulatorRepository.listDeviceTypes()
        orphanClonesCleaner = periodicTasksPool.scheduleWithFixedDelay(
            { deleteOrphanClones() },
            ORPHAN_CLONES_CLEANUP_INTERVAL.toMinutes(),
            ORPHAN_CLONES_CLEANUP_INTERVAL.toMinutes(),
            TimeUnit.MINUTES
        )
        leaseReaper = periodicTasksPool.scheduleWithFixedDelay(::reconcile, 1, 1, TimeUnit.SECONDS)
    }

    private var orphanClonesCleaner: ScheduledFuture<*>? = null
    private var leaseReaper: ScheduledFuture<*>? = null

    internal fun reconcile() {
        val now = clock.instant()
        // While enable waits, on-demand leases older than the pool's lease timeout are cut short.
        val pendingTimeout = underNodeLock {
            poolMode.leaseTimeout.takeIf { poolMode.state == PoolState.EnablePending }
        }
        val due = leases.all().mapNotNull { lease ->
            when {
                lease.isExpired(now) -> lease to null
                pendingTimeout != null && !now.isBefore(lease.createdAt.plus(pendingTimeout)) -> lease to pendingTimeout
                else -> null
            }
        }
        // Per lease: a throwing task would stop the periodic expiry and skip the other leases.
        due.forEach { (expired, timeout) ->
            try {
                synchronized(leasesLock) { leases.expire(expired.ref, timeout) }
                    ?.let { releaseLease(it, "lease_expired", "Lease expired") }
            } catch (e: Exception) {
                logger.error(logMarker, "Failed to expire simulator lease ${expired.ref}", e)
            }
        }
        try {
            underNodeLock {
                if (restarting && disposing.isEmpty() && !poolMode.hasRetiredClones) restarting = false
                poolMode.tick(leases.size)
            }
        } catch (e: Exception) {
            logger.error(logMarker, "Failed to reconcile the simulator pool", e)
        }
    }

    private fun deleteOrphanClones() {
        // A throwing task would silently stop the periodic cleanup.
        try {
            val deleted = simulatorProvider.deleteOrphanClones {
                // A clone simctl just made may not be registered yet; retry on the next run.
                underNodeLock { createdSimulators.values.map { it.udid }.toSet().takeIf { pendingSpawns.get() == 0 } }
            }
            if (deleted.isNotEmpty()) {
                logger.info(logMarker, "Deleted ${deleted.size} orphan simulator clones: $deleted")
            }
            val deletedFiles = simulatorProvider.deleteOrphanTempFiles()
            if (deletedFiles.isNotEmpty()) {
                logger.info(logMarker, "Deleted ${deletedFiles.size} temp files of deleted simulators")
            }
        } catch (e: Exception) {
            logger.error(logMarker, "Failed to delete orphan simulator clones", e)
        }
    }

    override fun dispose() {
        orphanClonesCleaner?.cancel(false)
        leaseReaper?.cancel(false)
        logger.info(logMarker, "Finalising simulator pool for ${remote.hostName}")
        underNodeLock {
            // Releases below must not raise replacement clones.
            if (poolMode.state == PoolState.Pool || poolMode.state == PoolState.EnablePending) {
                poolMode.disable(leases.size)
            }
        }

        leases.all().parallelStream().forEach { lease ->
            removeLease(lease.ref)?.let { releaseLease(it, "lease_released", "Finalising pool for ${remote.hostName}") }
        }
        poolRefillExecutorService.shutdown()
        simulatorsDisposeExecutorService.shutdown()
        try {
            if (!simulatorsDisposeExecutorService.awaitTermination(5, TimeUnit.MINUTES)) {
                logger.error(logMarker, "Timed out waiting for simulators to be disposed")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        logger.info(logMarker, "Finalised simulator pool for ${remote.hostName}")
    }
    // endregion

    // region: Node capabilities & capacity operations
    override fun supports(desiredCaps: DesiredCapabilities): Boolean {
        // TODO: Check support for desiredCaps.os && desiredCaps.model
        return desiredCaps.requestedDeviceType == DeviceType.Simulator
    }

    override fun capacityRemaining(desiredCaps: DesiredCapabilities): Float {
        val pool = poolStatus()
        if (pool.state == PoolState.Pool) return pool.ready * 1F / simulatorLimit
        return (simulatorLimit - liveSimulatorsCount()) * 1F / simulatorLimit
    }

    override fun totalCapacity(desiredCaps: DesiredCapabilities): Int {
        val pool = poolStatus()
        return when (pool.state) {
            PoolState.Pool -> if (pool.spec?.matches(desiredCaps) == true) simulatorLimit else 0
            PoolState.EnablePending, PoolState.Draining -> 0
            PoolState.OnDemand -> if (supports(desiredCaps)) simulatorLimit else 0
        }
    }
    // endregion

    // region: Node Standard Object methods
    override fun toString(): String {
        return "${javaClass.simpleName} at $publicHostName"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as SimulatorsNode

        return publicHostName == other.publicHostName
    }

    override fun hashCode(): Int {
        return publicHostName.hashCode()
    }
    // endregion

    // region: =============================================
    // endregion

    // region: Simulator App instalation operations
    private val appBinariesCache: MutableMap<String, File> = ConcurrentHashMap(200)

    override fun updateApplicationPlist(ref: DeviceRef, plistEntry: PlistEntryDTO) {
        val applicationContainer = getDeviceFor(ref).applicationContainer(plistEntry.bundleId)
        val path = File(plistEntry.fileName).toPath()
        val key = plistEntry.key
        val value = plistEntry.value

        if (plistEntry.command == "set") {
            applicationContainer.setPlistValue(path, key, value)
        } else {
            val type = plistEntry.type ?: throw RuntimeException("Unable to add new property $key as it requires value type.")
            applicationContainer.addPlistValue(path, key, value, type)
        }
    }

    private val appInstaller: AppInstaller = AppInstaller(remote)

    override fun installApplication(deviceRef: DeviceRef, appBundleDto: AppBundleDto) {
        val appBinaryPath = appBinariesCache[appBundleDto.appUrl]
            ?: throw RuntimeException("Unable to find requested binary. Deploy binary first from url ${appBundleDto.appUrl}")

        val device: ISimulator = getDeviceFor(deviceRef)
        device.installApplication(appInstaller, appBundleDto.appUrl, appBinaryPath, appBundleDto.bundleId)
    }

    override fun uninstallApplication(deviceRef: DeviceRef, bundleId: String) {
        getDeviceFor(deviceRef).uninstallApplication(bundleId, appInstaller)
    }

    override fun appInstallationStatus(deviceRef: DeviceRef): Map<String, Any> {
        return getDeviceFor(deviceRef).appInstallationStatus()
    }

    override fun deployApplication(appBundle: ApplicationBundle) {
        val appDirectory: File = appBundle.appDirectory
            ?: throw IllegalStateException("Application bundle not unpacked: ${appBundle.appUrl}")
        val key = appBundle.appUrl.toExternalForm()
        appBinariesCache[key] = appDirectory
    }

    override fun isApplicationDeployed(appBundle: ApplicationBundle): Boolean {
        val key = appBundle.appUrl.toExternalForm()
        return appBinariesCache[key] != null
    }

    override fun resetAppBundleCache() {
        appBinariesCache.clear()
    }

    override fun deleteAppData(deviceRef: DeviceRef, bundleId: String) {
        return getDeviceFor(deviceRef).dataContainer(bundleId).delete()
    }
    // endregion

    // region: Simulator enquiry operations: State, EndpointFor(port) & DeviceDTO & List Apps
    override fun state(deviceRef: DeviceRef): SimulatorStatusDTO {
        return getDeviceFor(deviceRef).status()
    }

    override fun endpointFor(deviceRef: DeviceRef, port: Int): URL {
        return leases.get(deviceRef).endpointFor(port)
    }

    override fun getDeviceDTO(deviceRef: DeviceRef): DeviceDTO {
        return leases.get(deviceRef).toDto()
    }

    override fun listApps(deviceRef: DeviceRef): List<AppInfo> = getDeviceFor(deviceRef).listApps()
    // endregion

    // region: Simulator Media operations
    override fun resetMedia(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).media.reset()
    }

    override fun listMedia(deviceRef: DeviceRef): List<String> {
        return getDeviceFor(deviceRef).media.list()
    }

    override fun listPhotoData(deviceRef: DeviceRef): List<String> {
        return getDeviceFor(deviceRef).media.listPhotoData()
    }

    override fun addMedia(deviceRef: DeviceRef, fileName: String, data: ByteArray) {
        getDeviceFor(deviceRef).media.addMedia(File(fileName), data)
    }
    // endregion

    // region: Simulator Syslog operations
    override fun syslogStart(deviceRef: DeviceRef, sysLogCaptureOptions: SysLogCaptureOptions) {
        getDeviceFor(deviceRef).osLog.startWritingLog(sysLogCaptureOptions)
    }

    override fun syslogStop(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).osLog.stopWritingLog()
    }

    override fun syslogDelete(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).osLog.deleteLogFiles()
    }
    // endregion

    // region: Simulator Push Notification & Pasteboard & Permissions & Shake operations
    override fun sendPushNotification(deviceRef: DeviceRef, bundleId: String, notificationContent: ByteArray) {
        getDeviceFor(deviceRef).sendPushNotification(bundleId, notificationContent)
    }

    override fun sendPasteboard(deviceRef: DeviceRef, payload: ByteArray) {
        getDeviceFor(deviceRef).sendPasteboard(payload)
    }

    override fun setPermissions(deviceRef: DeviceRef, appPermissions: AppPermissionsDto) {
        getDeviceFor(deviceRef).setPermissions(appPermissions.bundleId, appPermissions.permissions)
    }

    override fun shake(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).shake()
    }
    // endregion

    // region: Simulator Location operations
    override fun locationListScenarios(deviceRef: DeviceRef): List<String> {
        return getDeviceFor(deviceRef).locationManager.listScenarios()
    }

    override fun locationClear(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).locationManager.clear()
    }

    override fun locationSet(deviceRef: DeviceRef, latitude: Double, longitude: Double) {
        getDeviceFor(deviceRef).locationManager.setLocation(latitude, longitude)
    }

    override fun locationRunScenario(deviceRef: DeviceRef, scenarioName: String) {
        getDeviceFor(deviceRef).locationManager.runScenario(scenarioName)
    }

    override fun locationStartLocationSequence(
        deviceRef: DeviceRef, speed: Int, distance: Int, interval: Int, waypoints: List<LocationDto>
    ) {
        getDeviceFor(deviceRef).locationManager.startLocationSequence(speed, distance, interval, waypoints)
    }
    // endregion

    // region: Simulator Crash Log operations
    override fun syslog(deviceRef: DeviceRef): File {
        return getDeviceFor(deviceRef).osLog.osLogFile
    }

    override fun lastCrashLog(deviceRef: DeviceRef): CrashLog {
        return getDeviceFor(deviceRef).lastCrashLog()
    }

    override fun crashLogs(deviceRef: DeviceRef, pastMinutes: Long?): List<CrashLog> {
        return getDeviceFor(deviceRef).crashLogs(pastMinutes)
    }

    override fun crashLogs(deviceRef: DeviceRef, appName: String?): List<CrashLog> {
        throw NotImplementedError()
    }

    override fun deleteCrashLogs(deviceRef: DeviceRef): Boolean {
        return getDeviceFor(deviceRef).deleteCrashLogs()
    }

    override fun instrumentationAgentLog(deviceRef: DeviceRef): File {
        return getDeviceFor(deviceRef).instrumentationAgentLog
    }

    override fun deleteInstrumentationAgentLog(deviceRef: DeviceRef) {
        val logFile = getDeviceFor(deviceRef).instrumentationAgentLog

        if (logFile.exists()) {
            Files.write(logFile.toPath(), ByteArray(0), StandardOpenOption.TRUNCATE_EXISTING)
        } else {
            logFile.createNewFile()
        }
    }
    // endregion

    // region: Simulator Video Recording operations
    override fun videoRecordingDelete(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).videoRecorder.delete()
    }

    override fun videoRecordingGet(deviceRef: DeviceRef): File {
        return getDeviceFor(deviceRef).videoRecorder.getRecording()
    }

    override fun videoRecordingLogGet(deviceRef: DeviceRef): String {
        return getDeviceFor(deviceRef).videoRecorder.getRecordingLog()
    }

    override fun videoRecordingStart(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).videoRecorder.start()
    }

    override fun videoRecordingStop(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).videoRecorder.stop()
    }
    // endregion

    // region: Simulator Data Container operations (file operations)
    override fun listFiles(deviceRef: DeviceRef, dataPath: DataPath): List<String> {
        return getDeviceFor(deviceRef).dataContainer(dataPath.bundleId).listFiles(dataPath.path)
    }

    override fun pullFile(deviceRef: DeviceRef, dataPath: DataPath): File {
        return getDeviceFor(deviceRef).dataContainer(dataPath.bundleId).readFile(dataPath.path)
    }

    override fun pullFile(deviceRef: DeviceRef, path: Path): File {
        return getDeviceFor(deviceRef).sharedContainer().readFile(path)
    }

    override fun pushFile(ref: DeviceRef, fileName: String, data: ByteArray, bundleId: String) {
        getDeviceFor(ref).dataContainer(bundleId).writeFile(File(fileName), data)
    }

    override fun pushFile(ref: DeviceRef, data: ByteArray, path: Path) {
        getDeviceFor(ref).sharedContainer().writeFile(data, path)
    }

    override fun deleteFile(ref: DeviceRef, path: Path) {
        getDeviceFor(ref).sharedContainer().delete(path)
    }
    // endregion

    // region: Simulator Safari operations
    override fun openUrl(deviceRef: DeviceRef, url: String) {
        getDeviceFor(deviceRef).openUrl(url)
    }

    override fun clearSafariCookies(deviceRef: DeviceRef) {
        getDeviceFor(deviceRef).clearSafariCookies()
    }
    // endregion

    // region: Simulator Environment variables operations
    override fun setEnvironmentVariables(deviceRef: DeviceRef, envs: Map<String, String>) {
        getDeviceFor(deviceRef).setEnvironmentVariables(envs)
    }

    override fun getEnvironmentVariable(deviceRef: DeviceRef, variableName: String): String {
        return getDeviceFor(deviceRef).getEnvironmentVariable(variableName)
    }
    // endregion

    private companion object {
        private const val MAX_PUBLIC_PORT_ATTEMPTS = 5
        private val ORPHAN_CLONES_CLEANUP_INTERVAL: Duration = Duration.ofMinutes(10)
    }
}

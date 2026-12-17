package com.badoo.automation.deviceserver.host

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceAllocatedPorts
import com.badoo.automation.deviceserver.data.DeviceInfo
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.data.DeviceState
import com.badoo.automation.deviceserver.data.SimulatorStatusDTO
import com.badoo.automation.deviceserver.host.management.PortAllocator
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.management.errors.OverCapacityException
import com.badoo.automation.deviceserver.host.management.PublicPortPool
import com.badoo.automation.deviceserver.host.pool.BaseSimulatorMissingException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.PoolNotReadyException
import com.badoo.automation.deviceserver.host.pool.PoolSpec
import com.badoo.automation.deviceserver.host.pool.PoolSpecMismatchException
import com.badoo.automation.deviceserver.host.pool.PoolState
import com.badoo.automation.deviceserver.host.pool.PoolStateConflictException
import com.badoo.automation.deviceserver.host.pool.PoolStatusDto
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.util.TcpRelay
import com.badoo.automation.deviceserver.util.WdaSimulatorBundles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import com.badoo.automation.deviceserver.simctl.models.Simulator as SimulatorModel

class SimulatorsNodePoolTest {
    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val clock = MutableClock(Instant.parse("2026-10-23T09:00:00Z"))
    private val spec = PoolSpec(model = "iPhone 11", os = "iOS 26.5")
    private val caps = DesiredCapabilities(null, "iPhone 11", "iOS 26.5", isSimulatorClone = true)
    private val remote = mock<IRemote> {
        on { publicHostName } doReturn "host"
        on { hostName } doReturn "host"
    }
    private val udidCounter = AtomicInteger()
    private val simulators = ConcurrentHashMap<String, ISimulator>()
    private val states = ConcurrentHashMap<String, DeviceState>()
    private val simulatorProvider = mock<SimulatorProvider> {
        on { createSimulatorClone(any(), any()) } doAnswer { simulatorModel("CLONE-${udidCounter.incrementAndGet()}") }
    }
    private val privatePortsCounter = AtomicInteger(43000)
    private val portAllocator = mock<PortAllocator> {
        on { allocateDAP() } doAnswer {
            DeviceAllocatedPorts.fromList(List(3) { privatePortsCounter.getAndIncrement() })
        }
    }
    private val simulatorFactory = object : ISimulatorFactory {
        override fun newSimulator(
            ref: DeviceRef,
            remote: IRemote,
            simulatorModel: SimulatorModel,
            privatePorts: DeviceAllocatedPorts,
            wdaSimulatorBundles: WdaSimulatorBundles,
            useWda: Boolean,
            disabledServices: List<String>
        ): ISimulator = mockSimulator(simulatorModel.udid, ref, privatePorts).also {
            simulators[simulatorModel.udid] = it
        }
    }
    private val nodes = mutableListOf<SimulatorsNode>()

    @After
    fun tearDown() {
        nodes.forEach { it.dispose() }
    }

    @Test
    fun enableWithNoLeasesStartsWarming() {
        val node = node(limit = 3)

        val enabled = node.enablePool(spec)
        assertEquals(PoolState.Pool, enabled.state)
        assertEquals("pool", enabled.mode)
        assertEquals(1, enabled.warming)

        // one clone per lock hold: the rest come from the reconcile ticks
        repeat(2) { node.reconcile() }

        val status = node.poolStatus()
        assertEquals(PoolState.Pool, status.state)
        assertEquals(spec, status.spec)
        assertEquals(3, status.limit)
        assertEquals(3, status.warming)
        assertEquals(0, status.ready)
        assertEquals(0, status.leased)
    }

    @Test
    fun enableWithLeasesIsPendingAndRejectsCreate() {
        val node = node()
        node.createDeviceForTests(caps)

        val status = node.enablePool(spec)

        assertEquals(PoolState.EnablePending, status.state)
        assertEquals("on_demand", status.mode)
        assertEquals(1, status.leased)
        val e = assertFailsWith<PoolNotReadyException> { node.createDeviceForTests(caps) }
        assertEquals("Pool is enable_pending; retry later", e.message)
        verify(simulatorProvider, times(1)).createSimulatorClone(any(), any())
    }

    @Test
    fun pendingBecomesPoolWhenLastLeaseReleased() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        node.enablePool(spec)

        node.deleteReleaseDeviceForTests(dto.ref, "test")

        assertEquals(PoolState.Pool, node.poolStatus().state)
        awaitSpawned(2)
        assertEquals(1, node.poolStatus().warming)
    }

    @Test
    fun createServesReadyCloneInstantly() {
        val node = node(limit = 2)
        warmUp(node, ready = 1)
        val spawnedBefore = udidCounter.get()

        val dto = node.createDeviceForTests(caps)

        assertEquals("CLONE-1", dto.info.udid)
        assertEquals(DeviceState.CREATED, dto.state)
        assertEquals(spawnedBefore, udidCounter.get())
        assertEquals(1, node.poolStatus().leased)
    }

    @Test
    fun relaysReachSimulatorsOverLoopback() {
        val targets = mutableListOf<String>()
        val node = node(limit = 1, relayFactory = { _, host, _ -> targets += host; mock() })
        warmUp(node, ready = 1)

        node.createDeviceForTests(caps)

        assertEquals(listOf("127.0.0.1", "127.0.0.1", "127.0.0.1"), targets)
    }

    @Test
    fun busyPublicPortIsRetriedWithOtherPorts() {
        val listened = mutableListOf<Int>()
        val node = node(limit = 1, relayFactory = { listen, _, _ ->
            listened += listen
            mock<TcpRelay> {
                if (listen == 51800) on { start() } doAnswer { throw java.net.BindException("Port 51800: Address already in use") }
            }
        })

        val dto = node.createDeviceForTests(caps)

        assertEquals("http://host:51803/", dto.wda_endpoint.toString())
        assertEquals(listOf(51800, 51801, 51802, 51803, 51804, 51805), listened)
    }

    @Test
    fun handOutAndReleaseDoNotWaitForAPoolClone() {
        val node = node(limit = 3)
        warmUp(node, ready = 2)
        val cloning = CountDownLatch(1)
        val finishClone = CountDownLatch(1)
        whenever(simulatorProvider.createSimulatorClone(any(), any())) doAnswer {
            cloning.countDown()
            finishClone.await()
            simulatorModel("CLONE-${udidCounter.incrementAndGet()}")
        }
        val first = node.createDeviceForTests(caps)
        val releasing = Thread { node.deleteReleaseDeviceForTests(first.ref, "test") }.apply { start() }
        try {
            assertTrue(cloning.await(2, java.util.concurrent.TimeUnit.SECONDS)) // the refill is inside simctl clone
            val requests = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val second = requests.submit<DeviceRef> { node.createDeviceForTests(caps).ref }
                val ref = second.get(2, java.util.concurrent.TimeUnit.SECONDS)
                requests.submit { node.deleteReleaseDeviceForTests(ref, "test") }.get(2, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                requests.shutdownNow()
            }
        } finally {
            finishClone.countDown()
            releasing.join(2000)
        }
    }

    @Test
    fun onDemandCreateCountsAPoolCloneStillInSimctl() {
        val node = node(limit = 1)
        val cloning = CountDownLatch(1)
        val finishClone = CountDownLatch(1)
        whenever(simulatorProvider.createSimulatorClone(any(), any())) doAnswer {
            cloning.countDown()
            finishClone.await()
            simulatorModel("CLONE-${udidCounter.incrementAndGet()}")
        }
        val enabling = Thread { node.enablePool(spec) }.apply { start() }
        try {
            assertTrue(cloning.await(2, java.util.concurrent.TimeUnit.SECONDS))
            node.disablePool()

            assertFailsWith<OverCapacityException> { node.createDeviceForTests(caps) }
        } finally {
            finishClone.countDown()
            enabling.join(2000)
        }
    }

    @Test
    fun forceDeleteOfExpiredLeaseIsGone() {
        val node = node(limit = 1)
        node.enablePool(spec.copy(leaseTimeoutMinutes = 5))
        states["CLONE-1"] = DeviceState.CREATED
        node.reconcile()
        val dto = node.createDeviceForTests(caps)
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        node.reconcile()

        assertFailsWith<LeaseExpiredException> { node.deleteSimulatorWithForce(dto.ref, "test") }
    }

    @Test
    fun createUnderLimitDoesNotSpawn() {
        val node = node(limit = 3)
        node.enablePool(spec)
        states["CLONE-1"] = DeviceState.CREATED
        node.reconcile() // CLONE-1 ready, CLONE-2 warming: 2 of 3
        val spawnedBefore = udidCounter.get()

        val dto = node.createDeviceForTests(caps)

        assertEquals("CLONE-1", dto.info.udid)
        assertEquals(spawnedBefore, udidCounter.get())
    }

    @Test
    fun secondEnableIsConflictWithoutSimctl() {
        val node = node()
        node.enablePool(spec)

        val e = assertFailsWith<PoolStateConflictException> { node.enablePool(spec.copy(model = "iPhone 15")) }

        assertEquals("Pool is already enabled (iPhone 11 / iOS 26.5, state pool). Disable it first.", e.message)
        verify(simulatorProvider, times(1)).checkCloneable(any())
    }

    @Test
    fun createWithOtherModelIsMismatch() {
        val node = node()
        node.enablePool(spec)

        val e = assertFailsWith<PoolSpecMismatchException> {
            node.createDeviceForTests(caps.copy(model = "iPhone 15"))
        }

        assertEquals(
            "Pool serves only iPhone 11 / iOS 26.5; requested iPhone 15 / iOS 26.5. Disable the pool to get other devices.",
            e.message
        )
    }

    @Test
    fun createWhenNothingReadyIs503() {
        val node = node()
        node.enablePool(spec)

        val e = assertFailsWith<PoolNotReadyException> { node.createDeviceForTests(caps) }

        assertEquals("No ready simulator in the pool yet; retry later", e.message)
    }

    @Test
    fun releaseRefillsBeforeOldCloneIsDeleted() {
        val node = node(limit = 1)
        warmUp(node, ready = 1)
        val dto = node.createDeviceForTests(caps)
        val disposeGate = CountDownLatch(1)
        whenever(simulators.getValue("CLONE-1").release(any())).doAnswer { disposeGate.await() }

        try {
            node.deleteReleaseDeviceForTests(dto.ref, "test")

            awaitSpawned(2)
            assertEquals(1, node.poolStatus().warming)
            verify(simulatorProvider, never()).deleteSimulator("CLONE-1")
        } finally {
            disposeGate.countDown()
        }
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
    }

    @Test
    fun resetInPoolUsesReadyClone() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)
        val dto = node.createDeviceForTests(caps)

        val after = node.resetDevice(dto.ref)

        assertEquals(dto.ref, after.ref)
        assertEquals("CLONE-2", after.info.udid)
        assertEquals(DeviceState.CREATED, after.state)
        awaitSpawned(3)
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
    }

    @Test
    fun disableDrainsThenReturnsToOnDemand() {
        val node = node(limit = 3)
        warmUp(node, ready = 2)
        val dto = node.createDeviceForTests(caps)

        val draining = node.disablePool()

        assertEquals(PoolState.Draining, draining.state)
        assertEquals("pool", draining.mode)
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-2")
        val e = assertFailsWith<PoolNotReadyException> { node.createDeviceForTests(caps) }
        assertEquals("Pool is draining; retry later", e.message)

        node.deleteReleaseDeviceForTests(dto.ref, "test")

        val status = node.poolStatus()
        assertEquals(PoolState.OnDemand, status.state)
        assertEquals("on_demand", status.mode)
        assertNull(status.spec)
        assertEquals(3, udidCounter.get())

        // the clone still booting at disable is deleted once it is up, not handed out
        states["CLONE-3"] = DeviceState.CREATED
        node.reconcile()
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-3")

        assertEquals("CLONE-4", node.createDeviceForTests(caps.copy(model = "iPhone 15")).info.udid)
    }

    @Test
    fun disabledPoolStillReportsItsBootingClones() {
        val node = node(limit = 2)
        node.enablePool(spec)
        node.reconcile()

        val disabled = node.disablePool()

        assertEquals(PoolState.OnDemand, disabled.state)
        assertEquals(2, disabled.warming)
        assertEquals(2, node.poolStatus().warming)

        states["CLONE-1"] = DeviceState.CREATED
        states["CLONE-2"] = DeviceState.CREATED
        node.reconcile()
        assertEquals(0, node.poolStatus().warming)
    }

    @Test
    fun pendingExpiresOldOnDemandLeases() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        node.enablePool(spec.copy(leaseTimeoutMinutes = 10))

        clock.now = clock.now.plus(Duration.ofMinutes(11))
        node.reconcile()

        val e = assertFailsWith<LeaseExpiredException> { node.getDeviceFor(dto.ref) }
        assertTrue(e.message!!.startsWith("Lease ${dto.ref} expired after 10 min"))
        assertEquals(PoolState.Pool, node.poolStatus().state)
    }

    @Test
    fun poolLeaseUsesSpecTimeout() {
        val node = node(limit = 1)
        node.enablePool(spec.copy(leaseTimeoutMinutes = 5))
        states["CLONE-1"] = DeviceState.CREATED
        node.reconcile()
        val dto = node.createDeviceForTests(caps)

        clock.now = clock.now.plus(Duration.ofMinutes(5))
        node.reconcile()

        val e = assertFailsWith<LeaseExpiredException> { node.getDeviceFor(dto.ref) }
        assertTrue(e.message!!.startsWith("Lease ${dto.ref} expired after 5 min"))
    }

    @Test
    fun enableWithUnresolvableSpecIsMismatch() {
        val node = node()
        val message = "Unable to device type for desired capabilities"
        whenever(simulatorProvider.checkCloneable(any())).thenThrow(BaseSimulatorMissingException(message))

        val e = assertFailsWith<PoolSpecMismatchException> { node.enablePool(spec) }

        assertEquals(message, e.message)
        assertEquals(PoolState.OnDemand, node.poolStatus().state)
    }

    @Test
    fun enableWithNonPositiveLeaseTimeoutIsMismatch() {
        val node = node()

        listOf(0L, -5L).forEach { minutes ->
            val e = assertFailsWith<PoolSpecMismatchException> {
                node.enablePool(spec.copy(leaseTimeoutMinutes = minutes))
            }
            assertEquals("lease_timeout_minutes must be positive", e.message)
        }
        assertEquals(PoolState.OnDemand, node.poolStatus().state)
        verify(simulatorProvider, never()).checkCloneable(any())
    }

    @Test
    fun fatalPoolErrorDrainsToOnDemand() {
        val node = node(limit = 2)
        warmUp(node, ready = 1)
        val dto = node.createDeviceForTests(caps)
        val message = "Base simulator not found for device type: iPhone 11 and runtime: iOS 26.5"
        whenever(simulatorProvider.createSimulatorClone(any(), any())).thenThrow(BaseSimulatorMissingException(message))
        states["CLONE-2"] = DeviceState.FAILED
        node.reconcile() // transient boot failure pauses spawns for 2 s, or 5 s while the host is loaded
        clock.now = clock.now.plusSeconds(5)

        node.reconcile()

        val draining = node.poolStatus()
        assertEquals(PoolState.Draining, draining.state)
        assertEquals(message, draining.lastError)

        node.deleteReleaseDeviceForTests(dto.ref, "test")

        val status = node.poolStatus()
        assertEquals(PoolState.OnDemand, status.state)
        assertEquals(message, status.lastError)
    }

    @Test
    fun capacityInPoolStateFollowsSpecAndReadyClones() {
        val node = node(limit = 4)
        warmUp(node, ready = 1)
        val other = DesiredCapabilities(null, "iPhone 12", "iOS 26.5", isSimulatorClone = true)

        assertEquals(4, node.totalCapacity(caps))
        assertEquals(0.25F, node.capacityRemaining(caps))
        assertEquals(0, node.totalCapacity(other))
    }

    @Test
    fun totalCapacityIsZeroWhileEnablePending() {
        val pending = node()
        pending.createDeviceForTests(caps)
        pending.enablePool(spec)
        assertEquals(PoolState.EnablePending, pending.poolStatus().state)
        assertEquals(0, pending.totalCapacity(caps))
    }

    @Test
    fun totalCapacityIsZeroWhileDraining() {
        val node = node()
        warmUp(node, ready = 1)
        node.createDeviceForTests(caps)
        node.disablePool()

        assertEquals(PoolState.Draining, node.poolStatus().state)
        assertEquals(0, node.totalCapacity(caps))
    }

    @Test
    fun totalCapacityOnDemandIsLimit() {
        val node = node(limit = 3)

        assertEquals(3, node.totalCapacity(caps))
        assertEquals(3, node.totalCapacity(DesiredCapabilities(null, "iPhone 12", "iOS 26.5")))
    }

    @Test
    fun statusAndCapacityDoNotWaitForTheNodeLock() {
        val node = node(limit = 2)
        val spawning = CountDownLatch(1)
        val release = CountDownLatch(1)
        whenever(simulatorProvider.createSimulatorClone(any(), any())) doAnswer {
            spawning.countDown()
            release.await()
            simulatorModel("CLONE-${udidCounter.incrementAndGet()}")
        }
        val enabling = Thread { node.enablePool(spec) }.apply { start() }
        try {
            assertTrue(spawning.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val reads = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val result = reads.submit<Int> { node.poolStatus().limit + node.totalCapacity(caps) }
                assertEquals(4, result.get(2, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                reads.shutdownNow()
            }
        } finally {
            release.countDown()
            enabling.join(2000)
        }
    }

    @Test
    fun recyclePoolEndsLeasesAndRaisesNewClones() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)
        val dto = node.createDeviceForTests(caps)

        val status = node.recyclePool(null)

        assertEquals(PoolState.Pool, status.state)
        assertEquals(0, status.leased)
        val gone = assertFailsWith<LeaseExpiredException> { node.getDeviceDTO(dto.ref) }
        assertTrue(gone.message!!.contains("pool restarted"))
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-2")
        awaitPoolClones(node, listOf("CLONE-3", "CLONE-4"))
    }

    @Test
    fun recyclePoolRaisesNewClonesOnlyAsOldOnesAreDeleted() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)
        val deletes = CountDownLatch(1)
        whenever(simulatorProvider.deleteSimulator(any())).doAnswer { deletes.await() }
        try {
            node.recyclePool(null)
            repeat(3) { node.reconcile() }

            assertEquals(2, udidCounter.get())
            deletes.countDown()
            awaitPoolClones(node, listOf("CLONE-3", "CLONE-4"))
        } finally {
            deletes.countDown() // a blocked delete would hang the node teardown
        }
    }

    @Test
    fun recyclePoolCountsRetiredBootingClonesUntilDeleted() {
        val node = node(limit = 2)
        warmUp(node, ready = 1) // CLONE-1 ready, CLONE-2 still booting
        val slowDelete = CountDownLatch(1)
        whenever(simulatorProvider.deleteSimulator("CLONE-2")).doAnswer { slowDelete.await() }
        try {
            node.recyclePool(null)
            verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
            repeat(3) { node.reconcile() }
            states["CLONE-2"] = DeviceState.CREATED // boots, so the retired pool deletes it
            repeat(3) { node.reconcile() }

            assertEquals(3, udidCounter.get()) // CLONE-2 is still being deleted: no fourth simulator
            slowDelete.countDown()
            awaitPoolClones(node, listOf("CLONE-3", "CLONE-4"))
        } finally {
            slowDelete.countDown() // a blocked delete would hang the node teardown
        }
    }

    @Test
    fun recycleCloneRaisesReplacementOnlyAfterDelete() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)
        val slowDelete = CountDownLatch(1)
        whenever(simulatorProvider.deleteSimulator("CLONE-1")).doAnswer { slowDelete.await() }
        try {
            node.recycleClone("CLONE-1")
            repeat(3) { node.reconcile() }

            assertEquals(2, udidCounter.get())
            slowDelete.countDown()
            awaitPoolClones(node, listOf("CLONE-2", "CLONE-3"))
        } finally {
            slowDelete.countDown() // a blocked delete would hang the node teardown
        }
    }

    @Test
    fun recyclePoolWithNewSpecServesNewModel() {
        val node = node(limit = 1)
        warmUp(node, ready = 1)
        val newSpec = spec.copy(model = "iPhone 15")

        val status = node.recyclePool(newSpec)

        assertEquals(newSpec, status.spec)
        verify(simulatorProvider).checkCloneable(newSpec.toDesiredCapabilities())
    }

    @Test
    fun recyclePoolOutsidePoolModeIsConflict() {
        val node = node()

        assertFailsWith<PoolStateConflictException> { node.recyclePool(null) }

        verify(simulatorProvider, never()).createSimulatorClone(any(), any())
    }

    @Test
    fun recycleCloneReplacesReadyClone() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)

        node.recycleClone("CLONE-1")

        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        awaitPoolClones(node, listOf("CLONE-2", "CLONE-3"))
    }

    @Test
    fun recycleCloneOfLeasedSimulatorEndsLease() {
        val node = node(limit = 2)
        warmUp(node, ready = 2)
        val dto = node.createDeviceForTests(caps)

        node.recycleClone(dto.info.udid)

        val gone = assertFailsWith<LeaseExpiredException> { node.getDeviceDTO(dto.ref) }
        assertTrue(gone.message!!.contains("simulator restarted"))
        verify(simulatorProvider, timeout(2000)).deleteSimulator(dto.info.udid)
    }

    @Test
    fun recycleCloneOfUnknownUdidIsNotFound() {
        val node = node(limit = 1)
        warmUp(node, ready = 1)

        assertFailsWith<DeviceNotFoundException> { node.recycleClone("UNMANAGED") }

        verify(simulatorProvider, never()).deleteSimulator(any())
    }

    @Test
    fun poolClonesShowLeaseRef() {
        val node = node(limit = 2)
        warmUp(node, ready = 1)
        val dto = node.createDeviceForTests(caps)

        val leased = node.poolClones().single { it.udid == dto.info.udid }

        assertEquals("leased", leased.state)
        assertEquals(dto.ref, leased.ref)
        assertEquals(clock.now, leased.leasedSince)
        assertEquals("warming", node.poolClones().single { it.udid == "CLONE-2" }.state)
    }

    // A refill after a release runs on the node's refill thread
    private fun awaitPoolClones(node: SimulatorsNode, expected: List<String>) {
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (node.poolClones().map { it.udid }.sorted() != expected && System.nanoTime() < deadline) {
            node.reconcile()
            Thread.sleep(5)
        }
        assertEquals(expected, node.poolClones().map { it.udid }.sorted())
    }

    private fun awaitSpawned(count: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (udidCounter.get() < count && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(count, udidCounter.get())
    }

    /** Enables the pool, raises clones up to the limit and marks the first [ready] of them booted. */
    private fun warmUp(node: SimulatorsNode, ready: Int): PoolStatusDto {
        node.enablePool(spec)
        while (node.poolStatus().let { it.warming + it.ready } < node.poolStatus().limit) node.reconcile()
        (1..ready).forEach { states["CLONE-$it"] = DeviceState.CREATED }
        node.reconcile()
        return node.poolStatus().also { assertEquals(ready, it.ready) }
    }

    private fun node(
        limit: Int = 2,
        relayFactory: (Int, String, Int) -> TcpRelay = { _, _, _ -> mock() }
    ) = SimulatorsNode(
        remote = remote,
        publicHostName = "host",
        simulatorLimit = limit,
        concurrentBoots = 1,
        wdaSimulatorBundles = mock(),
        simulatorRepository = mock(),
        simulatorRegistry = mock(),
        simulatorProvider = simulatorProvider,
        portAllocator = portAllocator,
        publicPortPool = PublicPortPool(51800, 51899) { true },
        simulatorFactory = simulatorFactory,
        defaultLeaseTimeout = Duration.ofMinutes(60),
        clock = clock,
        relayFactory = relayFactory
    ).also { nodes += it }

    private fun simulatorModel(udid: String) = SimulatorModel(
        dataPath = "/tmp/$udid/data",
        logPath = "/tmp/$udid/logs",
        udid = udid,
        isAvailable = true,
        deviceTypeIdentifier = "iPhone-11",
        model = "iPhone 11",
        osVersion = "26.5",
        state = "Shutdown",
        name = "iPhone 11"
    )

    private fun mockSimulator(udid: String, ref: DeviceRef, privatePorts: DeviceAllocatedPorts): ISimulator {
        states[udid] = DeviceState.CREATING
        return mock {
            on { this.udid } doReturn udid
            on { this.ref } doReturn ref
            on { deviceState } doAnswer { states.getValue(udid) }
            on { status() } doAnswer {
                val state = states.getValue(udid)
                SimulatorStatusDTO(state == DeviceState.CREATED, false, state.value, null)
            }
            on { deviceInfo } doReturn DeviceInfo(udid, "iPhone 11", "iOS 26.5", "iPhone 11")
            on { wdaEndpoint } doReturn URI("http://host:${privatePorts.wdaPort}/")
            on { calabashEndpoint } doReturn URI("http://host:${privatePorts.calabashPort}/")
            on { calabashPort } doReturn privatePorts.calabashPort
            on { mjpegServerPort } doReturn privatePorts.mjpegServerPort
        }
    }
}

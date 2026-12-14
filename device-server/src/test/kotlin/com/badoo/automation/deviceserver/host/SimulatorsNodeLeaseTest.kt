package com.badoo.automation.deviceserver.host

import com.badoo.automation.deviceserver.ApplicationConfiguration
import com.badoo.automation.deviceserver.DeviceServerConfig
import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceAllocatedPorts
import com.badoo.automation.deviceserver.data.DeviceInfo
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.data.DeviceState
import com.badoo.automation.deviceserver.host.management.DeviceManager
import com.badoo.automation.deviceserver.host.management.PortAllocator
import com.badoo.automation.deviceserver.host.management.PublicPortPool
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.UnsupportedResetException
import com.badoo.automation.deviceserver.ios.ActiveDevices
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.util.TcpRelay
import com.badoo.automation.deviceserver.util.WdaSimulatorBundles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.after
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import com.badoo.automation.deviceserver.simctl.models.Simulator as SimulatorModel

class SimulatorsNodeLeaseTest {
    private class MutableClock(var now: Instant) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    private val clock = MutableClock(Instant.parse("2026-10-23T09:00:00Z"))
    private val caps = DesiredCapabilities(null, "iPhone 11", "iOS 26.5", isSimulatorClone = true)
    private val remote = mock<IRemote> {
        on { publicHostName } doReturn "host"
        on { hostName } doReturn "host"
    }
    private val udidCounter = AtomicInteger()
    private val simulators = java.util.concurrent.ConcurrentHashMap<String, ISimulator>()
    private val simulatorProvider = mock<SimulatorProvider> {
        on { createSimulatorClone(any(), any()) } doAnswer { simulatorModel("CLONE-${udidCounter.incrementAndGet()}") }
        on { createBaseSimulator(any()) } doAnswer { simulatorModel("BASE-1") }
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
    private var relayCloseFails = false

    @After
    fun tearDown() {
        nodes.forEach { it.dispose() }
    }

    @Test
    fun createReturnsLeaseRefNotUdidRef() {
        val dto = node().createDeviceForTests(caps)

        assertEquals("CLONE-1", dto.info.udid)
        assertFalse(dto.ref.startsWith("CLONE-1"))
        assertTrue(dto.ref.endsWith("-host"))
    }

    @Test
    fun perDeviceCallsResolveThroughLease() {
        val node = node()
        val dto = node.createDeviceForTests(caps)

        assertSame(simulators.getValue("CLONE-1"), node.getDeviceFor(dto.ref))
        assertEquals(dto.ref, node.getDeviceDTO(dto.ref).ref)
        assertEquals(listOf(dto.ref), node.list().map { it.ref })
    }

    @Test
    fun releaseDisposesCloneAndForgetsRef() {
        val node = node()
        val dto = node.createDeviceForTests(caps)

        assertTrue(node.deleteReleaseDeviceForTests(dto.ref, "test"))

        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        verify(portAllocator, timeout(2000)).deallocateDAP(DeviceAllocatedPorts(43000, 43001, 43002))
        val e = assertFailsWith<DeviceNotFoundException> { node.getDeviceFor(dto.ref) }
        assertEquals(DeviceNotFoundException::class, e::class)
        assertFalse(node.deleteReleaseDeviceForTests(dto.ref, "again"))
    }

    @Test
    fun expiredLeaseIsDisposedAndAnswersGone() {
        val node = node()
        val dto = node.createDeviceForTests(caps)

        clock.now = clock.now.plus(Duration.ofMinutes(61))
        node.reconcile()

        val e = assertFailsWith<LeaseExpiredException> { node.getDeviceFor(dto.ref) }
        assertTrue(e.message!!.startsWith("Lease ${dto.ref} expired after 60 min"))
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        assertTrue(node.list().isEmpty())
    }

    @Test
    fun failingExpiryOfOneLeaseStillCleansUpEveryLease() {
        val node = node()
        relayCloseFails = true
        val first = node.createDeviceForTests(caps)
        val second = node.createDeviceForTests(caps)
        clock.now = clock.now.plus(Duration.ofMinutes(61))

        node.reconcile()

        assertFailsWith<LeaseExpiredException> { node.getDeviceFor(first.ref) }
        assertFailsWith<LeaseExpiredException> { node.getDeviceFor(second.ref) }
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-2")
    }

    @Test
    fun releaseOfExpiredRefIsGone() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        clock.now = clock.now.plus(Duration.ofMinutes(61))
        node.reconcile()

        assertFailsWith<LeaseExpiredException> { node.deleteReleaseDeviceForTests(dto.ref, "test") }

        val activeDevices = ActiveDevices()
        activeDevices.registerDevice(dto.ref, node, "user")
        val manager = DeviceManager(mock<DeviceServerConfig>(), mock<ApplicationConfiguration>(), mock(), activeDevices)

        assertFailsWith<LeaseExpiredException> { manager.deleteReleaseDevice(dto.ref, "test") }
        assertTrue(activeDevices.deviceRefs().isEmpty())
    }

    @Test
    fun capacityIgnoresDisposingClones() {
        val node = node(limit = 1)
        val first = node.createDeviceForTests(caps)
        val disposeGate = CountDownLatch(1)
        whenever(simulators.getValue("CLONE-1").release(any())).doAnswer { disposeGate.await() }

        try {
            node.deleteReleaseDeviceForTests(first.ref, "test")
            val second = node.createDeviceForTests(caps)

            assertEquals("CLONE-2", second.info.udid)
        } finally {
            disposeGate.countDown()
        }
    }

    @Test
    fun agentTargetFollowsResetToNewClone() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        val before = node.agentTarget(dto.ref)

        node.resetDevice(dto.ref)
        val after = node.agentTarget(dto.ref)

        assertEquals("CLONE-1", before.udid)
        assertEquals("CLONE-2", after.udid)
        assertEquals(dto.ref, after.ref)
        assertEquals("127.0.0.1", after.driverEndpoint.host)
        assertNotEquals(before.driverEndpoint.port, after.driverEndpoint.port)
    }

    @Test
    fun resetKeepsRefAndPublicEndpoints() {
        val node = node()
        val before = node.createDeviceForTests(caps)

        val after = node.resetDevice(before.ref)

        assertEquals(before.ref, after.ref)
        assertEquals(before.wda_endpoint, after.wda_endpoint)
        assertEquals(before.calabash_endpoint, after.calabash_endpoint)
        assertEquals(before.mjpeg_server_port, after.mjpeg_server_port)
        assertNotEquals(before.info.udid, after.info.udid)
        assertEquals("CLONE-2", node.getDeviceDTO(before.ref).info.udid)
    }

    @Test
    fun resetDisposesOldClone() {
        val node = node()
        val dto = node.createDeviceForTests(caps)

        node.resetDevice(dto.ref)

        verify(simulators.getValue("CLONE-1"), timeout(2000)).release(any())
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-1")
        verify(portAllocator, timeout(2000)).deallocateDAP(DeviceAllocatedPorts(43000, 43001, 43002))
        assertSame(simulators.getValue("CLONE-2"), node.getDeviceFor(dto.ref))
    }

    @Test
    fun resetDoesNotExtendLease() {
        val node = node()
        val dto = node.createDeviceForTests(caps)

        clock.now = clock.now.plus(Duration.ofMinutes(59))
        node.resetDevice(dto.ref)
        clock.now = clock.now.plus(Duration.ofMinutes(2))
        node.reconcile()

        assertFailsWith<LeaseExpiredException> { node.getDeviceFor(dto.ref) }
        verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-2")
    }

    @Test
    fun resetOfBaseSimulatorIsRejected() {
        val node = node()
        val dto = node.createDeviceForTests(caps.copy(isSimulatorClone = false))

        val e = assertFailsWith<UnsupportedResetException> { node.resetDevice(dto.ref) }

        assertEquals("Reset is supported only for cloned simulators", e.message)
        assertEquals("BASE-1", node.getDeviceDTO(dto.ref).info.udid)
    }

    @Test
    fun releaseOfUdidPinnedLeaseKeepsSimulator() {
        val node = node()
        val dto = node.createDeviceForTests(caps.copy(udid = "CLONE-1"))

        node.deleteReleaseDeviceForTests(dto.ref, "test")

        verify(simulators.getValue("CLONE-1"), timeout(2000)).release(any())
        verify(simulatorProvider, after(300).never()).deleteSimulator(any())
    }

    @Test
    fun expiryOfUdidPinnedLeaseKeepsSimulator() {
        val node = node()
        node.createDeviceForTests(caps.copy(udid = "CLONE-1"))

        clock.now = clock.now.plus(Duration.ofMinutes(61))
        node.reconcile()

        verify(simulators.getValue("CLONE-1"), timeout(2000)).release(any())
        verify(simulatorProvider, after(300).never()).deleteSimulator(any())
    }

    @Test
    fun resetOfUdidPinnedLeaseIsRejected() {
        val node = node()
        val dto = node.createDeviceForTests(caps.copy(udid = "CLONE-1"))

        val e = assertFailsWith<UnsupportedResetException> { node.resetDevice(dto.ref) }

        assertEquals("Reset is supported only for cloned simulators", e.message)
        assertEquals("CLONE-1", node.getDeviceDTO(dto.ref).info.udid)
    }

    @Test
    fun forceDeleteOfUdidPinnedLeaseDeletesSimulatorOnce() {
        val node = node()
        val dto = node.createDeviceForTests(caps.copy(udid = "CLONE-1"))

        node.deleteSimulatorWithForce(dto.ref, "test")

        verify(simulatorProvider, after(300).times(1)).deleteSimulator("CLONE-1")
    }

    @Test
    fun listingExpiredLeaseKeepsItGone() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        clock.now = clock.now.plus(Duration.ofMinutes(61))
        node.reconcile()
        val activeDevices = ActiveDevices()
        activeDevices.registerDevice(dto.ref, node, "user")
        val manager = DeviceManager(mock<DeviceServerConfig>(), mock<ApplicationConfiguration>(), mock(), activeDevices)

        assertTrue(manager.getDeviceRefs().isEmpty())

        assertFailsWith<LeaseExpiredException> { manager.getGetDeviceDTO(dto.ref) }
        assertFailsWith<LeaseExpiredException> { manager.deleteReleaseDevice(dto.ref, "test") }
        assertTrue(activeDevices.deviceRefs().isEmpty())
    }

    @Test
    fun resetOfReleasedLeaseIsNotFound() {
        val node = node()
        val dto = node.createDeviceForTests(caps)
        node.deleteReleaseDeviceForTests(dto.ref, "test")

        assertFailsWith<DeviceNotFoundException> { node.resetDevice(dto.ref) }
    }

    @Test
    fun resetRacingReleaseLeavesNoOrphan() {
        val node = node()
        // A slow clone lets releases land before, during and after the reset's spawn.
        whenever(simulatorProvider.createSimulatorClone(any(), any())).doAnswer {
            Thread.sleep(3)
            simulatorModel("CLONE-${udidCounter.incrementAndGet()}")
        }

        val failures = ConcurrentLinkedQueue<Throwable>()
        repeat(50) { iteration ->
            val dto = node.createDeviceForTests(caps)
            val barrier = CyclicBarrier(2)
            val reset = Thread {
                barrier.await()
                try {
                    node.resetDevice(dto.ref)
                } catch (e: DeviceNotFoundException) {
                    // lost the race to release
                }
            }
            val release = Thread {
                barrier.await()
                // Staggered against the slow clone above.
                Thread.sleep(iteration % 8L)
                node.deleteReleaseDeviceForTests(dto.ref, "race")
            }
            listOf(reset, release)
                .onEach { it.setUncaughtExceptionHandler { _, e -> failures += e } }
                .onEach { it.start() }
                .forEach { it.join() }
        }
        assertTrue(failures.joinToString { it.toString() }, failures.isEmpty())

        val spawned = udidCounter.get()
        (1..spawned).forEach { verify(simulatorProvider, timeout(2000)).deleteSimulator("CLONE-$it") }
        assertTrue(node.list().isEmpty())
        val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
        while (node.capacityRemaining(caps) < 1F && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(1F, node.capacityRemaining(caps))
    }

    private fun node(limit: Int = 2) = SimulatorsNode(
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
        relayFactory = { _, _, _ -> relay() }
    ).also { nodes += it }

    private fun relay(): TcpRelay = mock<TcpRelay>().also {
        if (relayCloseFails) whenever(it.close()).thenThrow(IllegalStateException("close failed"))
    }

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

    private fun mockSimulator(udid: String, ref: DeviceRef, privatePorts: DeviceAllocatedPorts) = mock<ISimulator> {
        on { this.udid } doReturn udid
        on { this.ref } doReturn ref
        on { deviceState } doReturn DeviceState.CREATING
        on { deviceInfo } doReturn DeviceInfo(udid, "iPhone 11", "iOS 26.5", "iPhone 11")
        on { wdaEndpoint } doReturn URI("http://host:${privatePorts.wdaPort}/")
        on { calabashEndpoint } doReturn URI("http://host:${privatePorts.calabashPort}/")
        on { calabashPort } doReturn privatePorts.calabashPort
        on { mjpegServerPort } doReturn privatePorts.mjpegServerPort
    }
}

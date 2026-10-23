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
import com.badoo.automation.deviceserver.ios.ActiveDevices
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.util.TcpRelay
import com.badoo.automation.deviceserver.util.WdaSimulatorBundles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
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
    private val simulators = mutableMapOf<String, ISimulator>()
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

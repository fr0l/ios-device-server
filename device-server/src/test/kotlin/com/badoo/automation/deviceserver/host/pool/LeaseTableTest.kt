package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceAllocatedPorts
import com.badoo.automation.deviceserver.host.management.errors.DeviceNotFoundException
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.util.TcpRelay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertFailsWith

class LeaseTableTest {
    private val created = Instant.parse("2026-10-23T09:00:00Z")
    private val timeout = Duration.ofMinutes(60)
    private val publicPorts = DeviceAllocatedPorts(41800, 41801, 41802)
    private val privatePorts = DeviceAllocatedPorts(43000, 43001, 43002)
    private val caps = DesiredCapabilities(null, "iPhone 11", "iOS 26.5")

    private fun clockAt(instant: String) = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)

    private fun lease(
        ref: String = "r1",
        simulator: ISimulator = mock(),
        relays: MutableList<TcpRelay> = mutableListOf()
    ) = SimulatorLease(
        ref, caps, publicPorts, "host", simulator, privatePorts, created, timeout, deleteOnDispose = true,
        relayFactory = { _, _ -> mock<TcpRelay>().also { relays.add(it) } }
    )

    @Test
    fun getReturnsAddedLease() {
        val table = LeaseTable(clockAt("2026-10-23T09:30:00Z"))
        val lease = lease()
        table.add(lease)

        assertSame(lease, table.get("r1"))
        assertEquals(1, table.size)
    }

    @Test
    fun getUnknownThrowsNotFound() {
        val table = LeaseTable(clockAt("2026-10-23T09:30:00Z"))

        val e = assertFailsWith<DeviceNotFoundException> { table.get("nope") }
        assertEquals(DeviceNotFoundException::class, e::class)
    }

    @Test
    fun getExpiredThrowsGoneWithMessage() {
        val table = LeaseTable(clockAt("2026-10-23T10:00:00Z"))
        table.add(lease())

        assertTrue(table.expire("r1") != null)
        val e = assertFailsWith<LeaseExpiredException> { table.get("r1") }
        assertEquals(
            "Lease r1 expired after 60 min at 2026-10-23T10:00:00Z; its simulator was deleted. " +
                "Create a new device.",
            e.message
        )
    }

    @Test
    fun expiringLeaseIsNeverReportedAsUnknown() {
        val table = LeaseTable(clockAt("2026-10-23T10:00:00Z"))
        var seenDuringExpire: Throwable? = null
        val lease = mock<SimulatorLease>()
        whenever(lease.ref).thenReturn("r1")
        whenever(lease.expiresAt).thenReturn(created.plus(timeout))
        // the tombstone message reads the timeout while expire is in progress
        whenever(lease.timeout).thenAnswer {
            seenDuringExpire = runCatching { table.get("r1") }.exceptionOrNull()
            timeout
        }
        table.add(lease)

        table.expire("r1")

        assertNull("get during expire threw $seenDuringExpire", seenDuringExpire)
        assertFailsWith<LeaseExpiredException> { table.get("r1") }
    }

    @Test
    fun expiredListsOnlyLeasesPastTimeout() {
        val table = LeaseTable(clockAt("2026-10-23T10:00:00Z"))
        val old = lease("old")
        val fresh = SimulatorLease(
            "fresh", caps, publicPorts, "host", mock(), privatePorts,
            Instant.parse("2026-10-23T09:30:00Z"), timeout, deleteOnDispose = true, relayFactory = { _, _ -> mock() }
        )
        table.add(old)
        table.add(fresh)

        assertEquals(listOf(old), table.expired(Instant.parse("2026-10-23T10:00:00Z")))
        assertEquals(2, table.all().size)
    }

    @Test
    fun tombstonesPrunedAfterTtl() {
        var now = Instant.parse("2026-10-23T10:00:00Z")
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId) = this
            override fun instant(): Instant = now
        }
        val table = LeaseTable(clock, Duration.ofHours(24))
        table.add(lease("r1"))
        table.expire("r1")
        assertFailsWith<LeaseExpiredException> { table.get("r1") }

        now = now.plus(Duration.ofHours(25))
        table.add(lease("r2"))
        table.expire("r2")

        assertEquals(DeviceNotFoundException::class, assertFailsWith<DeviceNotFoundException> { table.get("r1") }::class)
        assertFailsWith<LeaseExpiredException> { table.get("r2") }
    }

    @Test
    fun removeDoesNotLeaveTombstone() {
        val table = LeaseTable(clockAt("2026-10-23T10:00:00Z"))
        table.add(lease())

        assertTrue(table.remove("r1") != null)
        assertEquals(DeviceNotFoundException::class, assertFailsWith<DeviceNotFoundException> { table.get("r1") }::class)
    }

    @Test
    fun swapRetargetsAllRelaysAndReturnsPrevious() {
        val relays = mutableListOf<TcpRelay>()
        val first = mock<ISimulator>()
        val second = mock<ISimulator>()
        val lease = lease(simulator = first, relays = relays)
        val next = DeviceAllocatedPorts(44000, 44001, 44002)

        val previous = lease.swap(second, next)

        assertSame(first, previous)
        assertSame(second, lease.simulator)
        assertEquals(next, lease.privatePorts)
        verify(relays[0]).retarget(44000)
        verify(relays[1]).retarget(44001)
        verify(relays[2]).retarget(44002)
    }

    @Test
    fun toDtoUsesLeaseRefAndPublicPorts() {
        val sim = mock<ISimulator>()
        whenever(sim.ref).thenReturn("sim-ref")
        whenever(sim.deviceState).thenReturn(com.badoo.automation.deviceserver.data.DeviceState.CREATED)
        whenever(sim.wdaEndpoint).thenReturn(java.net.URI("http://other:1/"))
        whenever(sim.calabashEndpoint).thenReturn(java.net.URI("http://other:2/"))
        whenever(sim.calabashPort).thenReturn(43001)
        whenever(sim.mjpegServerPort).thenReturn(5)
        whenever(sim.deviceInfo).thenReturn(
            com.badoo.automation.deviceserver.data.DeviceInfo("", "", "iOS 16.4.1", "")
        )
        val dto = lease(simulator = sim).toDto()

        assertEquals("r1", dto.ref)
        assertEquals("http://host:41800/", dto.wda_endpoint.toString())
        assertEquals("http://host:41801/", dto.calabash_endpoint.toString())
        assertEquals(43001, dto.calabash_port)
        assertEquals(41802, dto.mjpeg_server_port)
    }

    @Test
    fun endpointForMapsPrivateAndPublicPorts() {
        val lease = lease()

        assertEquals("http://host:41800/", lease.endpointFor(43000).toString())
        assertEquals("http://host:41801/", lease.endpointFor(41801).toString())
        assertFailsWith<IllegalArgumentException> { lease.endpointFor(1234) }
    }

    @Test
    fun endLeavesTombstoneWithReason() {
        val table = LeaseTable(clockAt("2026-10-23T09:30:00Z"))
        val lease = lease()
        table.add(lease)

        assertSame(lease, table.end("r1", "pool restarted"))

        val error = assertFailsWith<LeaseExpiredException> { table.get("r1") }
        assertTrue(error.message!!.contains("pool restarted"))
        assertEquals(0, table.size)
    }

    @Test
    fun endOfUnknownRefIsNull() {
        assertNull(LeaseTable(clockAt("2026-10-23T09:30:00Z")).end("missing", "pool restarted"))
    }
}

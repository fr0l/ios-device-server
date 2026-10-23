package com.badoo.automation.deviceserver.host.pool

import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.data.DeviceAllocatedPorts
import com.badoo.automation.deviceserver.data.DeviceDTO
import com.badoo.automation.deviceserver.data.DeviceRef
import com.badoo.automation.deviceserver.ios.simulator.ISimulator
import com.badoo.automation.deviceserver.util.TcpRelay
import java.net.URI
import java.net.URL
import java.time.Duration
import java.time.Instant

data class SpawnedSimulator(val simulator: ISimulator, val privatePorts: DeviceAllocatedPorts)

/** Client-facing handle: stable ref and public ports, relayed to a swappable backing simulator. */
class SimulatorLease(
    val ref: DeviceRef,
    val userCaps: DesiredCapabilities,
    val publicPorts: DeviceAllocatedPorts,
    private val publicHost: String,
    initial: ISimulator,
    initialPrivatePorts: DeviceAllocatedPorts,
    val createdAt: Instant,
    val timeout: Duration,
    relayFactory: (listen: Int, target: Int) -> TcpRelay = { l, t -> TcpRelay(l, publicHost, t) }
) {
    @Volatile var simulator: ISimulator = initial
        private set

    @Volatile var privatePorts: DeviceAllocatedPorts = initialPrivatePorts
        private set

    private val relays: List<TcpRelay> = publicPorts.toList().zip(initialPrivatePorts.toList())
        .map { (listen, target) -> relayFactory(listen, target) }

    fun start() = relays.forEach { it.start() }

    @Synchronized
    fun swap(next: ISimulator, nextPrivatePorts: DeviceAllocatedPorts): ISimulator {
        val previous = simulator
        relays.zip(nextPrivatePorts.toList()).forEach { (relay, port) -> relay.retarget(port) }
        simulator = next
        privatePorts = nextPrivatePorts
        return previous
    }

    fun close() = relays.forEach { it.close() }

    fun isExpired(now: Instant): Boolean = !now.isBefore(expiresAt)

    internal val expiresAt: Instant get() = createdAt.plus(timeout)

    fun toDto(): DeviceDTO = DeviceDTO(simulator).copy(
        ref = ref,
        wda_endpoint = URI("http://$publicHost:${publicPorts.wdaPort}/"),
        calabash_endpoint = URI("http://$publicHost:${publicPorts.calabashPort}/"),
        calabash_port = privatePorts.calabashPort,
        mjpeg_server_port = publicPorts.mjpegServerPort
    )

    fun endpointFor(port: Int): URL {
        val publicList = publicPorts.toList()
        val publicPort = privatePorts.toList().zip(publicList).toMap()[port] ?: port
        require(publicList.contains(publicPort)) { "Port $port is not in user ports range $publicList" }

        return URI("http://$publicHost:$publicPort/").toURL()
    }
}

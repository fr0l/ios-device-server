package com.badoo.automation.deviceserver.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.fail

class TcpRelayTest {
    private val closeables = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() = closeables.forEach { it.close() }

    private fun <T : AutoCloseable> T.cleanedUp(): T = also { closeables += it }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    // -1 for a closed or reset connection; a timeout means it was left open.
    private fun readAfterDrop(client: Socket): Int = try {
        client.getInputStream().read()
    } catch (e: SocketTimeoutException) {
        fail("Connection was not closed: ${e.message}")
    } catch (e: IOException) {
        -1
    }

    private fun echoServer(accepted: AtomicInteger = AtomicInteger()): ServerSocket {
        val server = ServerSocket(0).cleanedUp()
        Thread.startVirtualThread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { return@startVirtualThread }
                accepted.incrementAndGet()
                Thread.startVirtualThread {
                    socket.use { it.getInputStream().copyTo(it.getOutputStream()) }
                }
            }
        }
        return server
    }

    @Test
    fun relaysBytesInBothDirections() {
        val target = echoServer()
        val listenPort = freePort()
        TcpRelay(listenPort, "127.0.0.1", target.localPort).cleanedUp().start()

        Socket("127.0.0.1", listenPort).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write("ping".toByteArray())
            client.shutdownOutput()

            assertEquals("ping", client.getInputStream().readBytes().decodeToString())
        }
    }

    @Test
    fun closesClientWhenTargetIsNotListening() {
        val listenPort = freePort()
        TcpRelay(listenPort, "127.0.0.1", freePort()).cleanedUp().start()

        Socket("127.0.0.1", listenPort).use { client ->
            client.soTimeout = 5_000

            assertEquals(-1, client.getInputStream().read())
        }
    }

    @Test
    fun closeFreesListenPort() {
        val listenPort = freePort()
        val relay = TcpRelay(listenPort, "127.0.0.1", freePort())
        relay.start()

        relay.close()

        ServerSocket(listenPort).use { assertEquals(listenPort, it.localPort) }
    }

    @Test
    fun closeDropsEstablishedConnections() {
        val target = echoServer()
        val listenPort = freePort()
        val relay = TcpRelay(listenPort, "127.0.0.1", target.localPort)
        relay.start()

        Socket("127.0.0.1", listenPort).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(1)
            assertEquals(1, client.getInputStream().read())

            relay.close()

            assertEquals(-1, readAfterDrop(client))
        }
    }

    @Test
    fun startFailsWhenPortIsTaken() {
        val taken = ServerSocket(0).cleanedUp()

        val error = runCatching { TcpRelay(taken.localPort, "127.0.0.1", freePort()).start() }.exceptionOrNull()

        assertTrue(error is java.io.IOException)
    }

    @Test
    fun retargetSendsNewConnectionsToNewTarget() {
        val acceptedByA = AtomicInteger()
        val acceptedByB = AtomicInteger()
        val a = echoServer(acceptedByA)
        val b = echoServer(acceptedByB)
        val listenPort = freePort()
        val relay = TcpRelay(listenPort, "127.0.0.1", a.localPort).cleanedUp()
        relay.start()

        relay.retarget(b.localPort)

        Socket("127.0.0.1", listenPort).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write("ping".toByteArray())
            client.shutdownOutput()

            assertEquals("ping", client.getInputStream().readBytes().decodeToString())
        }
        assertEquals(1, acceptedByB.get())
        assertEquals(0, acceptedByA.get())
    }

    @Test
    fun retargetClosesLiveConnections() {
        val a = echoServer()
        val b = echoServer()
        val listenPort = freePort()
        val relay = TcpRelay(listenPort, "127.0.0.1", a.localPort).cleanedUp()
        relay.start()

        Socket("127.0.0.1", listenPort).use { client ->
            client.soTimeout = 5_000
            client.getOutputStream().write(1)
            assertEquals(1, client.getInputStream().read())

            relay.retarget(b.localPort)

            assertEquals(-1, readAfterDrop(client))
        }
    }
}

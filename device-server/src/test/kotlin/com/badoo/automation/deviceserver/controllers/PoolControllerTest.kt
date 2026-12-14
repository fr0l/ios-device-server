package com.badoo.automation.deviceserver.controllers

import com.badoo.automation.deviceserver.auth.AuthConfig
import com.badoo.automation.deviceserver.auth.Authenticator
import com.badoo.automation.deviceserver.auth.BearerAuthentication
import com.badoo.automation.deviceserver.auth.authPrincipal
import com.badoo.automation.deviceserver.data.DesiredCapabilities
import com.badoo.automation.deviceserver.host.management.DeviceManager
import com.badoo.automation.deviceserver.host.pool.LeaseExpiredException
import com.badoo.automation.deviceserver.host.pool.PoolNotReadyException
import com.badoo.automation.deviceserver.host.pool.PoolSpec
import com.badoo.automation.deviceserver.host.pool.PoolState
import com.badoo.automation.deviceserver.host.pool.PoolStateConflictException
import com.badoo.automation.deviceserver.host.pool.PoolStatusDto
import com.badoo.automation.deviceserver.installStatusPages
import com.badoo.automation.deviceserver.mockThis
import com.badoo.automation.deviceserver.poolRoutes
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.whenever

class PoolControllerTest {
    private val deviceManager: DeviceManager = mockThis()
    private val spec = PoolSpec(model = "iPhone 15", os = "iOS 17.5")
    private val status = PoolStatusDto(
        mode = "pool", state = PoolState.Pool, spec = spec, limit = 4, ready = 2, warming = 1, leased = 1,
        failures = 0, degraded = false, lastError = null
    )

    private fun poolApplication(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { jackson() }
            installStatusPages()
            install(BearerAuthentication) { authenticator = Authenticator(AuthConfig.LEGACY, null) }
            routing {
                poolRoutes(PoolController(deviceManager))
                val devices = DevicesController(deviceManager)
                post("devices") { call.respond(devices.createDevice(DesiredCapabilities(null, "m", "o", false, true), call.authPrincipal())) }
                get("devices/{ref}") { call.respond(devices.getDeviceContactDetails(call.parameters["ref"]!!)) }
            }
        }
        test()
    }

    @Test
    fun postPoolReturnsStatus() = poolApplication {
        whenever(deviceManager.enablePool(spec.withProfileApplied())).thenReturn(status)

        val response = client.post("/pool") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"iPhone 15","os":"iOS 17.5"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(body, body.contains("\"state\":\"pool\""))
        assertTrue(body, body.contains("\"mode\":\"pool\""))
    }

    @Test
    fun postPoolWithInteractiveProfileEnablesDriver() = poolApplication {
        val interactive = PoolSpec(model = "iPhone 15", os = "iOS 17.5", useWda = true, profile = com.badoo.automation.deviceserver.host.pool.PoolProfile.Interactive)
        whenever(deviceManager.enablePool(interactive)).thenReturn(status.copy(spec = interactive))

        val response = client.post("/pool") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"iPhone 15","os":"iOS 17.5","profile":"interactive"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"profile\":\"interactive\""))
    }

    @Test
    fun postPoolWhenEnabledIs409() = poolApplication {
        whenever(deviceManager.enablePool(any())).thenThrow(PoolStateConflictException("Pool is already enabled"))

        val response = client.post("/pool") {
            contentType(ContentType.Application.Json)
            setBody("""{"model":"iPhone 15","os":"iOS 17.5"}""")
        }

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertTrue(response.bodyAsText().contains("Pool is already enabled"))
    }

    @Test
    fun postPoolWithoutBodyIs400() = poolApplication {
        assertEquals(HttpStatusCode.BadRequest, client.post("/pool").status)
    }

    @Test
    fun postPoolWithMalformedBodyIs400() = poolApplication {
        listOf("""{"model":""", """{"model":"iPhone 15"}""", "[]").forEach { body ->
            val response = client.post("/pool") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }

            assertEquals(body, HttpStatusCode.BadRequest, response.status)
        }
    }

    @Test
    fun getPoolReturnsStatus() = poolApplication {
        whenever(deviceManager.poolStatus()).thenReturn(status)

        val response = client.get("/pool")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"ready\":2"))
    }

    @Test
    fun deletePoolReturnsStatus() = poolApplication {
        whenever(deviceManager.disablePool()).thenReturn(status.copy(state = PoolState.Draining))

        val response = client.delete("/pool")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("\"state\":\"draining\""))
    }

    @Test
    fun getPoolWithoutSimulatorsIs409() = poolApplication {
        whenever(deviceManager.poolStatus()).thenReturn(null)

        assertEquals(HttpStatusCode.Conflict, client.get("/pool").status)
    }

    @Test
    fun createInPoolNotReadyIs503WithRetryAfter() = poolApplication {
        whenever(deviceManager.createDeviceAsync(any(), anyOrNull(), anyOrNull())).thenThrow(PoolNotReadyException("warming"))

        val response = client.post("/devices")

        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals("10", response.headers["Retry-After"])
    }

    @Test
    fun expiredRefIs410() = poolApplication {
        whenever(deviceManager.getGetDeviceDTO("r1")).thenThrow(LeaseExpiredException("Lease r1 expired"))

        assertEquals(HttpStatusCode.Gone, client.get("/devices/r1").status)
    }
}

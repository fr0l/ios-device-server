package com.badoo.automation.deviceserver.ui

import com.badoo.automation.deviceserver.host.pool.PoolCloneView
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.jackson.jackson
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import java.time.Instant

class UiRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ui = UiController(
        booted = { listOf(BootedSimulator("00000000-0000-0000-0000-000000000001", "iPhone 11 clone 1", "iOS 26.5")) },
        poolClones = {
            listOf(
                PoolCloneView("00000000-0000-0000-0000-000000000001", "ready", null, null),
                PoolCloneView("00000000-0000-0000-0000-000000000002", "leased", "ref-1", Instant.parse("2026-12-17T09:00:00Z"))
            )
        },
        memoryByUdid = { emptyMap() }
    )

    private fun withUi(block: suspend io.ktor.server.testing.ApplicationTestBuilder.() -> Unit) = testApplication {
        val thumbnails = ThumbnailCache(mock(), tmp.root) { it.run() }
        application {
            // As the server configures it: dates as timestamps by default
            install(ContentNegotiation) { jackson { registerModule(JavaTimeModule()) } }
            routing { uiRoutes(ui, thumbnails) }
        }
        block()
    }

    @Test
    fun servesIndex() = withUi {
        val response = client.get("/ui/index.html")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("<title>"))
    }

    @Test
    fun listsSimulators() = withUi {
        val body = client.get("/ui/api/simulators?interval=2").bodyAsText()

        assertTrue(body, body.contains("\"status\":\"ready\""))
        assertTrue(body, body.contains("\"memory_gb\":null"))
        assertTrue(body, body.contains("\"leased_since\":\"2026-12-17T09:00:00Z\""))
        assertTrue(body, body.contains("\"booted\":false"))
    }

    @Test
    fun thumbnailIsNotFoundBeforeFirstCapture() = withUi {
        assertEquals(HttpStatusCode.NotFound, client.get("/ui/api/simulators/00000000-0000-0000-0000-000000000001/thumb.jpg").status)
    }
}

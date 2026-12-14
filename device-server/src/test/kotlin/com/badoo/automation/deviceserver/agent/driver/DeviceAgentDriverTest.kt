package com.badoo.automation.deviceserver.agent.driver

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI
import java.time.Duration

class DeviceAgentDriverTest {
    private val server = MockWebServer()
    private lateinit var driver: DeviceAgentDriver

    @Before
    fun setUp() {
        server.start()
        driver = DeviceAgentDriver(server.url("/").toUri(), OkHttpClient())
    }

    @After
    fun tearDown() = server.close()

    @Test
    fun treeIsParsedFromTreeCurrent() {
        server.enqueue(
            MockResponse(
                body = """{"type":"Application","label":"MyApp","rect":{"x":0,"y":0,"width":375,"height":667},"enabled":true,"hitable":false,
                "children":[{"type":"Button","label":"Log in","id":"login","value":"","rect":{"x":16,"y":600,"width":343,"height":50},
                 "enabled":false,"selected":false,"has_keyboard_focus":false,"hitable":true,"hit_point":{"x":187.5,"y":625}}]}"""
            )
        )

        val root = driver.tree()

        assertEquals("/1.0/tree_current", server.takeRequest().url.encodedPath)
        assertEquals(Frame(0.0, 0.0, 375.0, 667.0), root.frame)
        assertFalse(root.visible)
        val button = root.children.single()
        assertEquals("login", button.identifier)
        assertEquals(null, button.value)
        assertFalse(button.enabled)
        assertEquals(Point(187.5, 625.0), button.tapPoint)
    }

    @Test
    fun tapSendsTouchAtCoordinate() {
        server.enqueue(MockResponse(body = """{"status":"success"}"""))

        driver.tap(Point(10.0, 20.0), Duration.ofMillis(1500))

        val body = json(server.takeRequest().body!!.utf8())
        assertEquals("touch", body["gesture"].asText())
        assertEquals(10.0, body["specifiers"]["coordinate"]["x"].asDouble(), 0.0)
        assertEquals(1.5, body["options"]["duration"].asDouble(), 0.0)
    }

    @Test
    fun dragSendsTwoCoordinates() {
        server.enqueue(MockResponse(body = """{"status":"success"}"""))

        driver.drag(Point(1.0, 2.0), Point(3.0, 4.0), Duration.ofMillis(300))

        val body = json(server.takeRequest().body!!.utf8())
        assertEquals("drag", body["gesture"].asText())
        assertEquals("[[1.0,2.0],[3.0,4.0]]", body["specifiers"]["coordinates"].toString())
    }

    @Test
    fun gestureErrorIsDriverError() {
        server.enqueue(MockResponse(body = """{"error":"no keyboard"}"""))

        val e = runCatching { driver.typeText("x") }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.DriverError, e.errorCode)
    }

    @Test
    fun deadDriverIsUnavailableWithHint() {
        val dead = DeviceAgentDriver(URI("http://127.0.0.1:1/"), OkHttpClient())

        val e = runCatching { dead.tree() }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.DriverUnavailable, e.errorCode)
        assertTrue(e.details["hint"].toString().contains("interactive"))
    }

    @Test
    fun homeHitsHomeRoute() {
        server.enqueue(MockResponse(body = "{}"))

        driver.pressHome()

        assertEquals("/1.0/home", server.takeRequest().url.encodedPath)
    }
}

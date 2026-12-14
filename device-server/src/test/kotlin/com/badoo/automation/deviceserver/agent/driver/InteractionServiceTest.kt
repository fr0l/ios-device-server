package com.badoo.automation.deviceserver.agent.driver

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class InteractionServiceTest {
    private val target = LeaseTarget("ref-host", "UDID-1", URI("http://127.0.0.1:43000/"))
    private val login = el("Button", "Log in", "login", y = 600.0)
    private val email = el("TextField", "Email", "email", y = 100.0)
    private var now = 0L

    private fun service(driver: FakeDriver) =
        InteractionService({ driver }, nanoTime = { now }, sleep = { now += it * 1_000_000 })

    @Test
    fun tapBySelectorTapsHitPointAndDescribesElement() {
        val driver = FakeDriver(screen(login))

        val result = service(driver).tap(target, PointerRequest(identifier = "login"))

        assertEquals(listOf("tap 50.0,610.0 0"), driver.actions)
        assertEquals(50.0, result.x, 0.0)
        assertEquals("Button 'Log in' id=login (0,600 100x20)", result.element)
    }

    @Test
    fun tapByCoordinates() {
        val driver = FakeDriver(screen())

        service(driver).tap(target, PointerRequest(x = 5.0, y = 6.0))

        assertEquals(listOf("tap 5.0,6.0 0"), driver.actions)
    }

    @Test
    fun missingElementListsCandidates() {
        val e = runCatching { service(FakeDriver(screen(login))).tap(target, PointerRequest(label = "Sign up")) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.SelectorNotFound, e.errorCode)
        assertEquals(2, (e.details["candidates"] as List<*>).size)
    }

    @Test
    fun scrollSearchScrollsUntilFound() {
        val driver = FakeDriver(screen(email), screen(email.copy(frame = Frame(0.0, 50.0, 100.0, 20.0))), screen(login))

        service(driver).tap(target, PointerRequest(identifier = "login", scrollSearch = true))

        assertEquals("drag 200.0,400.0->200.0,1.0", driver.actions[0])
        assertTrue(driver.actions.last().startsWith("tap"))
    }

    @Test
    fun scrollSearchStopsWhenListDoesNotMove() {
        val driver = FakeDriver(screen(email))

        val e = runCatching { service(driver).tap(target, PointerRequest(identifier = "login", scrollSearch = true)) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.SelectorNotFound, e.errorCode)
        assertEquals(1, driver.actions.size)
    }

    @Test
    fun typeNeedsFocusAndReturnsOnlyLength() {
        val unfocused = FakeDriver(screen(email))
        val e = runCatching { service(unfocused).type(target, TypeRequest("secret")) }.exceptionOrNull() as AgentException
        assertEquals(AgentErrorCode.InvalidArgument, e.errorCode)

        val focused = FakeDriver(screen(email.copy(focused = true)))
        val result = service(focused).type(target, TypeRequest("secret"))

        assertEquals(TextResult(true, 6), result)
        assertFalse(focused.actions.joinToString().contains("secret"))
    }

    @Test
    fun setValueTapsClearsAndTypes() {
        val driver = FakeDriver(screen(email))

        service(driver).setValue(target, SetValueRequest(identifier = "email", value = "a@example.com"))

        assertEquals(listOf("tap 50.0,110.0 0", "clear", "type 13"), driver.actions)
    }

    @Test
    fun pressKeyMapsReturnAndHome() {
        val driver = FakeDriver(screen())

        service(driver).pressKey(target, KeyRequest("return"))
        service(driver).pressKey(target, KeyRequest("home"))

        assertEquals(listOf("type 1", "home"), driver.actions)
    }

    @Test
    fun unsupportedKeyListsSupported() {
        val e = runCatching { service(FakeDriver(screen())).pressKey(target, KeyRequest("up")) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.UnsupportedKey, e.errorCode)
        assertTrue((e.details["supported"] as List<*>).contains("return"))
    }

    @Test
    fun scrollDownMovesFingerUpFromCentre() {
        val driver = FakeDriver(screen())

        service(driver).scroll(target, ScrollRequest("down", amount = 0.25))

        assertEquals(listOf("drag 200.0,400.0->200.0,200.0"), driver.actions)
    }

    @Test
    fun waitForReturnsWhenElementAppears() {
        val driver = FakeDriver(screen(), screen(), screen(login))

        val result = service(driver).waitFor(target, WaitForRequest(identifier = "login", timeoutS = 5.0))

        assertTrue(result.ok)
        assertEquals(500L, result.waitedMs)
    }

    @Test
    fun waitForGone() {
        val driver = FakeDriver(screen(login), screen())

        assertTrue(service(driver).waitFor(target, WaitForRequest(identifier = "login", gone = true)).ok)
    }

    @Test
    fun waitForTimesOut() {
        val e = runCatching {
            service(FakeDriver(screen())).waitFor(target, WaitForRequest(identifier = "login", timeoutS = 1.0))
        }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.Timeout, e.errorCode)
    }

    @Test
    fun performRunsStepsAndStopsOnError() {
        val driver = FakeDriver(screen(login))
        val request = PerformRequest(
            listOf(
                json("""{"action":"tap","identifier":"login"}"""),
                json("""{"action":"sleep","ms":100}"""),
                json("""{"action":"tap","identifier":"missing"}"""),
                json("""{"action":"press_key","key":"return"}""")
            )
        )

        val result = service(driver).perform(target, request)

        assertFalse(result.ok)
        assertEquals(listOf(true, true, false), result.steps.map { it.ok })
        assertEquals("selector_not_found", result.steps[2].error?.code)
        assertEquals(100L, result.steps[1].ms)
    }

    @Test
    fun performContinuesWhenAsked() {
        val request = PerformRequest(listOf(json("""{"action":"bogus"}"""), json("""{"action":"press_key","key":"home"}""")), stopOnError = false)

        val result = service(FakeDriver(screen())).perform(target, request)

        assertEquals(listOf(false, true), result.steps.map { it.ok })
        assertEquals("invalid_argument", result.steps[0].error?.code)
    }
}

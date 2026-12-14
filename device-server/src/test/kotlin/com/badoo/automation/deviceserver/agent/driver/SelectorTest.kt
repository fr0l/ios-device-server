package com.badoo.automation.deviceserver.agent.driver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectorTest {
    private val root = screen(
        el("Button", "Log in later", "later", y = 10.0),
        el("Button", "Log in", "login", y = 20.0),
        el("StaticText", "log in help", y = 30.0),
        el("Button", "Hidden", "hidden", visible = false)
    )

    @Test
    fun identifierIsExact() {
        assertEquals("login", Selector(identifier = "login").find(root)?.identifier)
        assertNull(Selector(identifier = "log").find(root))
    }

    @Test
    fun exactLabelWinsOverContains() {
        assertEquals("login", Selector(label = "Log in").find(root)?.identifier)
    }

    @Test
    fun containsIsCaseInsensitiveAndIndexed() {
        assertEquals("later", Selector(label = "LOG IN L").find(root)?.identifier)
        assertEquals("log in help", Selector(label = "help").find(root)?.label)
    }

    @Test
    fun typeAndIndex() {
        assertEquals("login", Selector(type = "button", index = 1).find(root)?.identifier)
    }

    @Test
    fun invisibleOnlyWhenAsked() {
        assertNull(Selector(identifier = "hidden").find(root))
        assertEquals("hidden", Selector(identifier = "hidden", visibleOnly = false).find(root)?.identifier)
    }

    @Test
    fun candidatesListLabelledElements() {
        assertEquals(4, Selector(identifier = "x").candidates(root).size)
    }
}

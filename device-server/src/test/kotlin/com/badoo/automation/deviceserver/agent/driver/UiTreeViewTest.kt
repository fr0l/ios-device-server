package com.badoo.automation.deviceserver.agent.driver

import org.junit.Assert.assertEquals
import org.junit.Test

class UiTreeViewTest {
    private val root = screen(
        el("Other", children = listOf(el("Button", "Log in", "login", y = 600.0), el("StaticText", "Hidden", visible = false))),
        el("TextField", "Email", "email", y = 100.0, focused = true)
    )

    @Test
    fun compactSkipsBareGroupsAndInvisible() {
        val text = UiTreeView.compact(UiTreeView.view(root, UiTreeView.Options()))

        assertEquals(
            """
            Application 'MyApp' (0,0 400x800)
              Button 'Log in' id=login (0,600 100x20)
              TextField 'Email' id=email (0,100 100x20) [focused]
            """.trimIndent(),
            text
        )
    }

    @Test
    fun invisibleShownWhenAsked() {
        val text = UiTreeView.compact(UiTreeView.view(root, UiTreeView.Options(visibleOnly = false)))

        assertEquals(true, text.contains("StaticText 'Hidden'"))
    }

    @Test
    fun matchKeepsMatchesAndAncestors() {
        val view = UiTreeView.view(root, UiTreeView.Options(match = "LOG"))

        assertEquals(listOf("Application", "Other", "Button"), view.root!!.flatten().map { it.type }.toList())
    }

    @Test
    fun maxNodesTruncatesAndSaysSo() {
        val view = UiTreeView.view(root, UiTreeView.Options(maxNodes = 2))

        assertEquals(2, view.root!!.flatten().count())
        assertEquals(2, view.truncated)
        assertEquals(true, UiTreeView.compact(view).endsWith("… truncated 2 elements"))
    }

    @Test
    fun maxDepthCutsDeeperLevels() {
        val view = UiTreeView.view(root, UiTreeView.Options(maxDepth = 1))

        assertEquals(listOf("Application", "Other", "TextField"), view.root!!.flatten().map { it.type }.toList())
    }
}

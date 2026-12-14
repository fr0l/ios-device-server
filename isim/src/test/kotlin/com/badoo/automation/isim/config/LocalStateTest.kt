package com.badoo.automation.isim.config

import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocalStateTest {
    private val stateFile = Files.createTempDirectory("isim-state").resolve("state.json")

    @Test
    fun `remembers the last lease per workspace`() {
        LocalState(stateFile, "/work/a").rememberLease("lease-a")
        LocalState(stateFile, "/work/b").rememberLease("lease-b")

        assertEquals("lease-a", LocalState(stateFile, "/work/a").lastLease())
        assertEquals("lease-b", LocalState(stateFile, "/work/b").lastLease())
    }

    @Test
    fun `forgets a released lease only when it is the remembered one`() {
        val state = LocalState(stateFile, "/work/a")
        state.rememberLease("lease-a")

        state.forgetLease("other")
        assertEquals("lease-a", state.lastLease())

        state.forgetLease("lease-a")
        assertNull(state.lastLease())
    }

    @Test
    fun `remembers the last recording per lease`() {
        val state = LocalState(stateFile, "/work/a")
        state.rememberRecording("lease-a", "rec-1")

        assertEquals("rec-1", state.lastRecording("lease-a"))
        assertNull(state.lastRecording("lease-b"))
    }

    @Test
    fun `concurrent writers from separate instances lose no update`() {
        val threads = (1..8).map { n ->
            Thread { repeat(20) { LocalState(stateFile, "/work/$n").rememberLease("lease-$n-$it") } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        (1..8).forEach { n -> assertEquals("lease-$n-19", LocalState(stateFile, "/work/$n").lastLease()) }
    }

    @Test
    fun `workspace is the nearest git root`() {
        val root = Files.createTempDirectory("repo")
        root.resolve(".git").createFile()
        val nested = root.resolve("a/b").createDirectories()

        assertEquals(root.toRealPath().toString(), LocalState.workspaceOf(nested))
    }

    @Test
    fun `workspace falls back to the directory itself`() {
        val dir = Files.createTempDirectory("plain")

        assertEquals(dir.toRealPath().toString(), LocalState.workspaceOf(dir))
    }
}

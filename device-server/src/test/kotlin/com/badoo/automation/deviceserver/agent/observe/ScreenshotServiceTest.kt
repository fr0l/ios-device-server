package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.command.CommandResult
import com.badoo.automation.deviceserver.command.IShellCommand
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration

class ScreenshotServiceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val target = LeaseTarget("ref-host", "UDID-1", URI("http://127.0.0.1:43000/"))
    private val commands = mutableListOf<List<String>>()
    private val shell = mock<IShellCommand> {
        on { exec(any(), any(), any(), any(), anyOrNull(), any()) } doAnswer {
            val cmd = it.getArgument<List<String>>(0)
            commands += cmd
            if (cmd.contains("screenshot")) File(cmd.last()).writeText("img")
            CommandResult("", "", 0, pid = 1)
        }
    }
    private val service by lazy { ScreenshotService(shell, ArtifactStore(tmp.root, Duration.ofDays(3), Clock.systemUTC())) }

    @Test
    fun fullPngUsesSimctlOnly() {
        val shot = service.capture(target, ScreenshotService.Format.Png, scaled = false)

        assertEquals(1, commands.size)
        assertEquals(listOf("/usr/bin/xcrun", "simctl", "io", "UDID-1", "screenshot", "--type=png", shot.file.absolutePath), commands[0])
        assertEquals("image/png", shot.format.contentType)
        assertEquals("img", shot.file.readText())
    }

    @Test
    fun scaledJpegIsResizedWithSips() {
        val shot = service.capture(target, ScreenshotService.Format.Jpeg, scaled = true)

        assertEquals("--type=jpeg", commands[0][5])
        assertEquals(listOf("/usr/bin/sips", "-Z", "1024", shot.file.absolutePath), commands[1])
        assertEquals("jpg", shot.file.extension)
    }

    @Test(expected = RuntimeException::class)
    fun simctlFailureIsAnError() {
        val failing = mock<IShellCommand> {
            on { exec(any(), any(), any(), any(), anyOrNull(), any()) } doAnswer { CommandResult("", "boom", 1, pid = 1) }
        }
        ScreenshotService(failing, ArtifactStore(tmp.root, Duration.ofDays(3), Clock.systemUTC()))
            .capture(target, ScreenshotService.Format.Png, scaled = false)
    }
}

package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.command.CommandResult
import com.badoo.automation.deviceserver.command.IShellCommand
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.net.URI
import java.time.Duration

class LogReaderTest {
    private val target = LeaseTarget("ref-host", "UDID-1", URI("http://127.0.0.1:43000/"))
    private val commands = mutableListOf<List<String>>()
    private val shell = mock<IShellCommand> {
        on { exec(any(), any(), any(), any(), anyOrNull(), any()) } doAnswer {
            commands += it.getArgument<List<String>>(0)
            CommandResult((1..10).joinToString("\n") { n -> "line $n" } + "\n", "", 0, pid = 1)
        }
    }
    private val reader = LogReader(shell)

    @Test
    fun appLogFiltersByProcessAndTails() {
        val text = reader.appLog(target, "MyApp", Duration.ofMinutes(10), tail = 3)

        assertEquals(
            listOf(
                "/usr/bin/xcrun", "simctl", "spawn", "UDID-1", "log", "show", "--style", "compact",
                "--last", "600s", "--predicate", "process == \"MyApp\""
            ),
            commands.single()
        )
        assertEquals("line 8\nline 9\nline 10", text)
    }

    @Test
    fun syslogHasNoPredicate() {
        reader.syslog(target, Duration.ofSeconds(30), tail = 100)

        assertEquals(listOf("--last", "30s"), commands.single().takeLast(2))
    }

    @Test(expected = AgentException::class)
    fun quoteInExecutableIsRejected() {
        reader.appLog(target, "My\"App", Duration.ofMinutes(1), tail = 1)
    }

    @Test
    fun sinceParsesUnits() {
        assertEquals(Duration.ofSeconds(45), parseSince("45s", Duration.ZERO))
        assertEquals(Duration.ofMinutes(10), parseSince("10m", Duration.ZERO))
        assertEquals(Duration.ofHours(2), parseSince("2h", Duration.ZERO))
        assertEquals(Duration.ofDays(1), parseSince("1d", Duration.ZERO))
        assertEquals(Duration.ofMinutes(5), parseSince(null, Duration.ofMinutes(5)))
    }

    @Test(expected = AgentException::class)
    fun sinceRejectsGarbage() {
        parseSince("10 minutes", Duration.ZERO)
    }
}

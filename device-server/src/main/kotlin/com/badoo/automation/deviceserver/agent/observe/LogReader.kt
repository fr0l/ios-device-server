package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.simctl.SimCtlException
import java.time.Duration

/** Tails of the simulator's unified log (`log show`), for one process or the whole simulator. */
class LogReader(private val shell: IShellCommand) {
    fun appLog(target: LeaseTarget, executable: String, since: Duration, tail: Int): String {
        if (!EXECUTABLE.matches(executable)) invalidArgument("Unsupported process name: $executable")
        return show(target, since, tail, listOf("--predicate", "process == \"$executable\""))
    }

    fun syslog(target: LeaseTarget, since: Duration, tail: Int): String = show(target, since, tail, emptyList())

    private fun show(target: LeaseTarget, since: Duration, tail: Int, filter: List<String>): String {
        if (tail !in 1..MAX_TAIL) invalidArgument("tail must be between 1 and $MAX_TAIL")
        val command = listOf(
            "/usr/bin/xcrun", "simctl", "spawn", target.udid, "log", "show", "--style", "compact",
            "--last", "${since.seconds}s"
        ) + filter
        val result = shell.exec(command, timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("log show failed on ${target.udid}: ${result.stdErr.trim()}")
        return result.stdOut.trimEnd().lines().takeLast(tail).joinToString("\n")
    }

    private companion object {
        const val MAX_TAIL = 5000
        val EXECUTABLE = Regex("[^\"\\\\\\n]{1,255}")
        val TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}

private val SINCE = Regex("(\\d{1,6})([smhd])")
private val MAX_SINCE: Duration = Duration.ofDays(7)

/** Parses `45s`, `10m`, `2h`, `1d`; [default] when null. */
fun parseSince(value: String?, default: Duration): Duration {
    if (value == null) return default
    val (amount, unit) = SINCE.matchEntire(value.trim())?.destructured
        ?: invalidArgument("since must look like 30s, 10m, 2h or 1d; got '$value'")
    val duration = when (unit) {
        "s" -> Duration.ofSeconds(amount.toLong())
        "m" -> Duration.ofMinutes(amount.toLong())
        "h" -> Duration.ofHours(amount.toLong())
        else -> Duration.ofDays(amount.toLong())
    }
    if (duration > MAX_SINCE || duration.isZero) invalidArgument("since must be between 1s and 7d")
    return duration
}

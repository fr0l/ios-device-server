package com.badoo.automation.deviceserver.agent

import com.badoo.automation.deviceserver.command.CommandResult
import com.badoo.automation.deviceserver.command.IShellCommand
import org.slf4j.Marker
import java.time.Duration

/** Records commands and answers each with the first rule whose key is one of its arguments. */
class FakeShell : IShellCommand {
    val commands = mutableListOf<List<String>>()
    val environments = mutableListOf<Map<String, String>>()
    private val rules = mutableListOf<Pair<String, (List<String>) -> CommandResult>>()

    fun on(argument: String, stdOut: String = "", exitCode: Int = 0, stdErr: String = "") =
        onCall(argument) { CommandResult(stdOut, stdErr, exitCode, pid = 1) }

    fun onCall(argument: String, answer: (List<String>) -> CommandResult) {
        rules += argument to answer
    }

    /** Like [onCall], but wins over rules added before. */
    fun onCallFirst(argument: String, answer: (List<String>) -> CommandResult) {
        rules.add(0, argument to answer)
    }

    fun commandsWith(argument: String) = commands.filter { it.contains(argument) }

    override fun exec(
        command: List<String>,
        environment: Map<String, String>,
        timeOut: Duration,
        returnFailure: Boolean,
        logMarker: Marker?,
        processBuilder: ProcessBuilder
    ): CommandResult {
        commands += command
        environments += environment
        return rules.firstOrNull { (argument, _) -> command.contains(argument) }?.second?.invoke(command)
            ?: CommandResult("", "", 0, pid = 1)
    }

    override fun startProcess(command: List<String>, environment: Map<String, String>, logMarker: Marker?, processBuilder: ProcessBuilder): Process =
        throw UnsupportedOperationException("not faked")

    override fun escape(value: String): String = value
}

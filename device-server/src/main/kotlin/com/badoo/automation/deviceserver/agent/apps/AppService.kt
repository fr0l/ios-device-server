package com.badoo.automation.deviceserver.agent.apps

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.agent.PlistJson
import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.agent.observe.CrashReport
import com.badoo.automation.deviceserver.agent.observe.CrashReports
import com.badoo.automation.deviceserver.command.IShellCommand
import com.badoo.automation.deviceserver.simctl.SimCtlException
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.JsonNode
import java.io.File
import java.time.Duration

/** Apps on a lease's simulator through simctl: list, install, launch with crash watch, terminate, uninstall. */
class AppService(
    private val shell: IShellCommand,
    private val crashReports: CrashReports,
    private val isAlive: (pid: Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    private val sleep: (millis: Long) -> Unit = Thread::sleep
) {
    data class App(
        @get:JsonProperty("bundle_id") val bundleId: String,
        val name: String?,
        val version: String?,
        val pid: Long?
    )

    data class LaunchRequest(
        /** Required for a launch on its own; an install with launch defaults it to the installed app. */
        @JsonProperty("bundle_id") val bundleId: String? = null,
        val mode: String = MODE_RELAUNCH,
        val env: Map<String, String> = emptyMap(),
        val args: List<String> = emptyList(),
        @JsonProperty("crash_watch_ms") val crashWatchMs: Long = DEFAULT_CRASH_WATCH_MS
    )

    @JsonInclude(JsonInclude.Include.NON_NULL)
    data class LaunchResult(
        @get:JsonProperty("bundle_id") val bundleId: String,
        val pid: Long,
        val running: Boolean,
        @get:JsonProperty("exit_reason") val exitReason: String? = null,
        val crash: CrashReport? = null
    )

    private val plist = PlistJson(shell)

    fun list(target: LeaseTarget): List<App> {
        val pids = runningPids(target)
        return userApps(target).map { App(it.bundleId, it.name, it.version, pids[it.bundleId]) }
    }

    fun executable(target: LeaseTarget, bundleId: String): String =
        userApps(target).firstOrNull { it.bundleId == bundleId }?.executable
            ?: throw AgentException(AgentErrorCode.AppNotInstalled, "App $bundleId is not installed on ${target.ref}")

    fun install(target: LeaseTarget, app: File) {
        val result = shell.exec(simctl("install", target.udid, app.absolutePath), timeOut = INSTALL_TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("simctl install of ${app.name} failed on ${target.udid}: ${result.stdErr.trim()}")
    }

    fun launch(target: LeaseTarget, request: LaunchRequest): LaunchResult {
        val bundleId = request.bundleId ?: invalidArgument("bundle_id is required")
        val terminate = when (request.mode) {
            MODE_RELAUNCH -> listOf("--terminate-running-process")
            MODE_FOREGROUND -> emptyList()
            else -> invalidArgument("mode must be $MODE_RELAUNCH or $MODE_FOREGROUND")
        }
        if (request.crashWatchMs !in 0..MAX_CRASH_WATCH_MS) invalidArgument("crash_watch_ms must be between 0 and $MAX_CRASH_WATCH_MS")
        request.env.keys.firstOrNull { !ENV_NAME.matches(it) }?.let { invalidArgument("Invalid environment variable name: $it") }

        val launchedAt = System.nanoTime()
        val result = shell.exec(
            simctl("launch") + terminate + listOf(target.udid, bundleId) + request.args,
            environment = request.env.mapKeys { "SIMCTL_CHILD_${it.key}" },
            timeOut = LAUNCH_TIMEOUT,
            returnFailure = true
        )
        if (!result.isSuccess) {
            throw AgentException(
                AgentErrorCode.LaunchFailed, "Cannot launch $bundleId on ${target.ref}",
                mapOf("stderr" to result.stdErr.trim())
            )
        }
        val pid = LAUNCH_OUTPUT.find(result.stdOut)?.groupValues?.get(1)?.toLong()
            ?: throw AgentException(AgentErrorCode.LaunchFailed, "simctl launch printed no pid: ${result.stdOut.trim()}")

        if (watchSurvives(pid, request.crashWatchMs)) return LaunchResult(bundleId, pid, running = true)

        val crash = findCrash(target, bundleId, Duration.ofNanos(System.nanoTime() - launchedAt))
        return LaunchResult(bundleId, pid, running = false, exitReason = if (crash != null) "crashed" else "exited", crash = crash)
    }

    fun terminate(target: LeaseTarget, bundleId: String) {
        // Not running is fine: the caller wants it stopped.
        shell.exec(simctl("terminate", target.udid, bundleId), timeOut = SHORT_TIMEOUT, returnFailure = true)
    }

    fun uninstall(target: LeaseTarget, bundleId: String) {
        val result = shell.exec(simctl("uninstall", target.udid, bundleId), timeOut = SHORT_TIMEOUT, returnFailure = true)
        if (!result.isSuccess) {
            throw AgentException(AgentErrorCode.AppNotInstalled, "Cannot uninstall $bundleId: ${result.stdErr.trim()}")
        }
    }

    private fun watchSurvives(pid: Long, watchMs: Long): Boolean {
        var waited = 0L
        while (true) {
            if (!isAlive(pid)) return false
            if (waited >= watchMs) return true
            sleep(POLL_MS)
            waited += POLL_MS
        }
    }

    // The report is written shortly after the process dies.
    private fun findCrash(target: LeaseTarget, bundleId: String, sinceLaunch: Duration): CrashReport? {
        val window = sinceLaunch.plusSeconds(CRASH_REPORT_MARGIN_S)
        repeat(CRASH_REPORT_ATTEMPTS) { attempt ->
            crashReports.list(target, bundleId, process = null, since = window, limit = 1).firstOrNull()?.let { return it }
            if (attempt < CRASH_REPORT_ATTEMPTS - 1) sleep(POLL_MS)
        }
        return null
    }

    private class UserApp(val bundleId: String, val name: String?, val version: String?, val executable: String?)

    private fun userApps(target: LeaseTarget): List<UserApp> {
        val result = shell.exec(simctl("listapps", target.udid), timeOut = SHORT_TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw SimCtlException("simctl listapps failed on ${target.udid}: ${result.stdErr.trim()}")
        return plist.parse(result.stdOut).properties()
            .map { it.value }
            .filter { it.text("ApplicationType") == "User" }
            .mapNotNull { app ->
                app.text("CFBundleIdentifier")?.let { id ->
                    UserApp(id, app.text("CFBundleDisplayName") ?: app.text("CFBundleName"), app.text("CFBundleShortVersionString"), app.text("CFBundleExecutable"))
                }
            }
    }

    private fun runningPids(target: LeaseTarget): Map<String, Long> {
        val result = shell.exec(simctl("spawn", target.udid, "launchctl", "list"), timeOut = SHORT_TIMEOUT, returnFailure = true)
        if (!result.isSuccess) return emptyMap()
        return result.stdOut.lineSequence()
            .mapNotNull { line -> RUNNING_APP.find(line)?.destructured }
            .associate { (pid, bundleId) -> bundleId to pid.toLong() }
    }

    private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isTextual }?.asText()

    private fun simctl(vararg args: String) = listOf("/usr/bin/xcrun", "simctl") + args

    companion object {
        const val MODE_RELAUNCH = "relaunch"
        const val MODE_FOREGROUND = "foreground_if_running"
        private const val DEFAULT_CRASH_WATCH_MS = 2000L
        private const val MAX_CRASH_WATCH_MS = 10_000L
        private const val POLL_MS = 200L
        private const val CRASH_REPORT_ATTEMPTS = 10
        private const val CRASH_REPORT_MARGIN_S = 5L
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val LAUNCH_OUTPUT = Regex(":\\s*(\\d+)\\s*$", RegexOption.MULTILINE)
        private val RUNNING_APP = Regex("^(\\d+)\\s+\\S+\\s+UIKitApplication:([^\\[\\s]+)\\[")
        private val INSTALL_TIMEOUT: Duration = Duration.ofMinutes(3)
        private val LAUNCH_TIMEOUT: Duration = Duration.ofSeconds(60)
        private val SHORT_TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}

package com.badoo.automation.deviceserver.agent.apps

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.FakeShell
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.agent.observe.CrashReports
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class AppServiceTest {
    @get:Rule val tmp = TemporaryFolder()
    private val udid = "AAAAAAAA-BBBB-CCCC-DDDD-000000000001"
    private val target = LeaseTarget("ref-host", udid, URI("http://127.0.0.1:43000/"))
    private val shell = FakeShell().apply {
        on("listapps", "{ \"com.example.app\" = { }; }")
        on(
            "/usr/bin/plutil",
            """{"com.example.app":{"CFBundleIdentifier":"com.example.app","ApplicationType":"User","CFBundleName":"MyApp",
               "CFBundleShortVersionString":"1.2.3","CFBundleExecutable":"MyApp"},
               "com.apple.mobilesafari":{"CFBundleIdentifier":"com.apple.mobilesafari","ApplicationType":"System"}}"""
        )
        on("launchctl", "PID\tStatus\tLabel\n4242\t0\tUIKitApplication:com.example.app[a1b2][rb-legacy]\n-\t0\tcom.apple.other\n")
        on("launch", "com.example.app: 4242\n")
    }
    private val alive = mutableSetOf(4242L)
    private val now = Instant.parse("2026-12-14T10:00:00Z")

    private fun service() = AppService(
        shell, CrashReports(tmp.root, Clock.fixed(now, ZoneOffset.UTC)),
        isAlive = { it in alive }, sleep = {}
    )

    @Test
    fun listShowsUserAppsWithPid() {
        val apps = service().list(target)

        assertEquals(listOf(AppService.App("com.example.app", "MyApp", "1.2.3", 4242L)), apps)
    }

    @Test
    fun relaunchTerminatesRunningProcessAndPassesChildEnvironment() {
        val result = service().launch(
            target, AppService.LaunchRequest("com.example.app", mode = "relaunch", env = mapOf("API_URL" to "https://example.com"), args = listOf("-flag"))
        )

        val command = shell.commandsWith("launch").single()
        assertEquals(listOf("/usr/bin/xcrun", "simctl", "launch", "--terminate-running-process", udid, "com.example.app", "-flag"), command)
        assertEquals(mapOf("SIMCTL_CHILD_API_URL" to "https://example.com"), shell.environments[shell.commands.indexOf(command)])
        assertTrue(result.running)
        assertEquals(4242L, result.pid)
    }

    @Test
    fun foregroundIfRunningDoesNotTerminate() {
        service().launch(target, AppService.LaunchRequest("com.example.app", mode = "foreground_if_running"))

        assertFalse(shell.commandsWith("launch").single().contains("--terminate-running-process"))
    }

    @Test
    fun processDyingDuringWatchIsReportedWithCrash() {
        alive.clear()
        File(tmp.root, "MyApp.ips").apply {
            writeText(
                """{"bundleID":"com.example.app","name":"MyApp"}""" + "\n" +
                    """{"procName":"MyApp","procPath":"/Devices/$udid/MyApp","exception":{"type":"EXC_CRASH","signal":"SIGABRT"},"threads":[]}"""
            )
            setLastModified(now.toEpochMilli())
        }

        val result = service().launch(target, AppService.LaunchRequest("com.example.app"))

        assertFalse(result.running)
        assertEquals("crashed", result.exitReason)
        assertEquals("EXC_CRASH (SIGABRT)", result.crash?.exception)
    }

    @Test
    fun processExitingWithoutCrashReportIsExited() {
        alive.clear()

        val result = service().launch(target, AppService.LaunchRequest("com.example.app"))

        assertEquals("exited", result.exitReason)
        assertNull(result.crash)
    }

    @Test
    fun launchFailureCarriesStderr() {
        val shellFirst = FakeShell().apply { on("launch", exitCode = 1, stdErr = "app not found") }
        val e = runCatching {
            AppService(shellFirst, CrashReports(tmp.root, Clock.systemUTC()), isAlive = { true }, sleep = {})
                .launch(target, AppService.LaunchRequest("com.example.app"))
        }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.LaunchFailed, e.errorCode)
        assertEquals("app not found", e.details["stderr"])
    }

    @Test(expected = AgentException::class)
    fun invalidEnvironmentNameIsRejected() {
        service().launch(target, AppService.LaunchRequest("com.example.app", env = mapOf("BAD-NAME" to "x")))
    }

    @Test(expected = AgentException::class)
    fun unknownModeIsRejected() {
        service().launch(target, AppService.LaunchRequest("com.example.app", mode = "sometimes"))
    }

    @Test
    fun executableComesFromListApps() {
        assertEquals("MyApp", service().executable(target, "com.example.app"))
    }

    @Test
    fun executableOfUnknownAppIsNotInstalled() {
        val e = runCatching { service().executable(target, "com.example.missing") }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.AppNotInstalled, e.errorCode)
    }
}

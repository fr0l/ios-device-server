package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.agent.LeaseTarget
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class CrashReportsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = Instant.parse("2026-12-14T10:00:00Z")
    private val udid = "AAAAAAAA-BBBB-CCCC-DDDD-000000000001"
    private val target = LeaseTarget("ref-host", udid, URI("http://127.0.0.1:43000/"))
    private val reports by lazy { CrashReports(tmp.root, Clock.fixed(now, ZoneOffset.UTC)) }

    private fun ips(name: String, bundleId: String, deviceUdid: String = udid, age: Duration = Duration.ofMinutes(1)): File {
        val header = """{"app_name":"MyApp","timestamp":"2026-12-14 09:59:00.00 +0000","bundleID":"$bundleId","bug_type":"309","name":"MyApp"}"""
        val body = """{"procName":"MyApp","procPath":"/Users/x/Library/Developer/CoreSimulator/Devices/$deviceUdid/data/Containers/Bundle/Application/1/MyApp.app/MyApp",
            "exception":{"type":"EXC_CRASH","signal":"SIGABRT"},
            "termination":{"indicator":"Abort trap: 6"},
            "usedImages":[{"name":"libsystem_kernel.dylib"},{"name":"MyApp"}],
            "threads":[{"frames":[{"imageIndex":1,"symbol":"idle"}]},
                       {"triggered":true,"frames":[{"imageIndex":0,"symbol":"__pthread_kill"},{"imageIndex":1,"imageOffset":4096}]}]}"""
        return File(tmp.root, name).apply {
            writeText(header + "\n" + body)
            setLastModified(now.minus(age).toEpochMilli())
        }
    }

    @Test
    fun parsesIpsOfThisSimulator() {
        ips("MyApp-2026-12-14-095900.ips", "com.example.app")
        ips("Other.ips", "com.example.app", deviceUdid = "AAAAAAAA-BBBB-CCCC-DDDD-000000000002")

        val list = reports.list(target, bundleId = null, process = null, since = Duration.ofHours(1))

        val report = list.single()
        assertEquals("MyApp-2026-12-14-095900.ips", report.file)
        assertEquals("MyApp", report.process)
        assertEquals("com.example.app", report.bundleId)
        assertEquals("EXC_CRASH (SIGABRT)", report.exception)
        assertEquals("Abort trap: 6", report.reason)
        assertEquals(listOf("0 libsystem_kernel.dylib __pthread_kill", "1 MyApp +4096"), report.frames)
    }

    @Test
    fun filtersByBundleIdAndAge() {
        ips("a.ips", "com.example.app")
        ips("b.ips", "com.example.other")
        ips("c.ips", "com.example.app", age = Duration.ofHours(2))

        val list = reports.list(target, bundleId = "com.example.app", process = null, since = Duration.ofHours(1))

        assertEquals(listOf("a.ips"), list.map { it.file })
    }

    @Test
    fun parsesLegacyCrashText() {
        File(tmp.root, "MyApp.crash").apply {
            writeText(
                """
                Process:               MyApp [123]
                Path:                  /Users/x/Library/Developer/CoreSimulator/Devices/$udid/data/MyApp.app/MyApp
                Identifier:            com.example.app
                Date/Time:             2026-12-14 09:59:00.000 +0000
                Exception Type:        EXC_BAD_ACCESS (SIGSEGV)
                Termination Reason:    Namespace SIGNAL, Code 11

                Thread 0 Crashed:
                0   MyApp                         0x0000000100 main + 10
                1   dyld                          0x0000000200 start + 20

                Thread 1:
                0   libsystem_kernel.dylib        0x0000000300 idle
                """.trimIndent()
            )
            setLastModified(now.toEpochMilli())
        }

        val report = reports.list(target, bundleId = null, process = "MyApp", since = Duration.ofHours(1)).single()

        assertEquals("com.example.app", report.bundleId)
        assertEquals("EXC_BAD_ACCESS (SIGSEGV)", report.exception)
        assertEquals("Namespace SIGNAL, Code 11", report.reason)
        assertEquals(2, report.frames.size)
    }
}

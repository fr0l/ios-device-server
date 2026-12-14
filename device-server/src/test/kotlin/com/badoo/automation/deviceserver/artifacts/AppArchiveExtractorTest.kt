package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.FakeShell
import com.badoo.automation.deviceserver.command.CommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class AppArchiveExtractorTest {
    @get:Rule val tmp = TemporaryFolder()
    private var platforms = """["iPhoneSimulator"]"""
    private var archs = "arm64 x86_64"
    private val shell = FakeShell().apply {
        // Stands in for ditto with a plain unzip
        onCall("/usr/bin/ditto") { cmd ->
            ZipFile(cmd[3]).use { zip ->
                zip.entries().asSequence().forEach { e ->
                    val out = File(cmd[4], e.name)
                    if (e.isDirectory) out.mkdirs() else { out.parentFile.mkdirs(); zip.getInputStream(e).use { i -> out.outputStream().use { i.copyTo(it) } } }
                }
            }
            CommandResult("", "", 0, pid = 1)
        }
        onCall("/usr/bin/plutil") {
            CommandResult(
                """{"CFBundleIdentifier":"com.example.app","CFBundleShortVersionString":"7.1","CFBundleVersion":"710",
                   "CFBundleExecutable":"MyApp","CFBundleSupportedPlatforms":$platforms}""", "", 0, pid = 1
            )
        }
        onCall("/usr/bin/lipo") { CommandResult(archs, "", 0, pid = 1) }
    }
    private val extractor = AppArchiveExtractor(shell, maxExpandedBytes = 1_000_000, hostArch = "arm64")

    private fun zip(vararg entries: Pair<String, String>): File = tmp.newFile("a.zip").apply {
        ZipOutputStream(outputStream()).use { out ->
            entries.forEach { (name, body) ->
                out.putNextEntry(ZipEntry(name))
                out.write(body.toByteArray())
                out.closeEntry()
            }
        }
    }

    @Test
    fun extractsTopLevelApp() {
        val into = File(tmp.root, "x")

        val meta = extractor.extract(zip("My.app/Info.plist" to "p", "My.app/MyApp" to "bin"), into)

        assertEquals(AppMetadata("com.example.app", "7.1", "710", "My.app"), meta)
        assertTrue(File(into, "My.app/MyApp").isFile)
        assertEquals(listOf("/usr/bin/ditto", "-x", "-k"), shell.commandsWith("/usr/bin/ditto").single().take(3))
    }

    @Test
    fun extractsIpaPayload() {
        val meta = extractor.extract(zip("Payload/My.app/Info.plist" to "p", "Payload/My.app/MyApp" to "bin"), File(tmp.root, "x"))

        assertEquals("Payload/My.app", meta.appPath)
    }

    @Test
    fun zipSlipEntryIsRejectedBeforeExtraction() {
        val e = runCatching { extractor.extract(zip("../evil.sh" to "x"), File(tmp.root, "x")) }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.NotSimulatorBuild, e.errorCode)
        assertTrue(shell.commandsWith("/usr/bin/ditto").isEmpty())
    }

    @Test
    fun absoluteEntryIsRejected() {
        assertCode(AgentErrorCode.NotSimulatorBuild) { extractor.extract(zip("/etc/x" to "x"), File(tmp.root, "x")) }
    }

    @Test
    fun deviceBuildIsNotSimulatorBuild() {
        platforms = """["iPhoneOS"]"""

        assertCode(AgentErrorCode.NotSimulatorBuild) { extractor.extract(zip("My.app/Info.plist" to "p", "My.app/MyApp" to "b"), File(tmp.root, "x")) }
    }

    @Test
    fun wrongArchitectureIsNotSimulatorBuild() {
        archs = "x86_64"

        assertCode(AgentErrorCode.NotSimulatorBuild) { extractor.extract(zip("My.app/Info.plist" to "p", "My.app/MyApp" to "b"), File(tmp.root, "x")) }
    }

    @Test
    fun twoAppsAreRejected() {
        assertCode(AgentErrorCode.NotSimulatorBuild) {
            extractor.extract(zip("A.app/Info.plist" to "p", "B.app/Info.plist" to "p"), File(tmp.root, "x"))
        }
    }

    @Test
    fun oversizedExpansionIsTooLarge() {
        val small = AppArchiveExtractor(shell, maxExpandedBytes = 3, hostArch = "arm64")

        assertCode(AgentErrorCode.ArtifactTooLarge) { small.extract(zip("My.app/MyApp" to "binary"), File(tmp.root, "x")) }
    }

    private fun assertCode(code: AgentErrorCode, block: () -> Unit) {
        val e = runCatching(block).exceptionOrNull()
        assertTrue("expected $code, got $e", e is AgentException && e.errorCode == code)
    }

    @Test
    fun chainedSymlinksLeavingTheRootAreRejected() {
        shell.onCallFirst("/usr/bin/ditto") { cmd ->
            val into = File(cmd[4]).toPath()
            java.nio.file.Files.createDirectories(into.resolve("My.app/d"))
            java.nio.file.Files.createSymbolicLink(into.resolve("My.app/d/s"), java.nio.file.Path.of(".."))
            java.nio.file.Files.createSymbolicLink(into.resolve("My.app/d/y"), java.nio.file.Path.of("s/../.."))
            CommandResult("", "", 0, pid = 1)
        }

        assertCode(AgentErrorCode.NotSimulatorBuild) { extractor.extract(zip("My.app/Info.plist" to "p"), File(tmp.root, "x")) }
    }

    @Test
    fun realExtractedSizeIsChecked() {
        shell.onCallFirst("/usr/bin/ditto") { cmd ->
            File(cmd[4], "My.app").mkdirs()
            File(cmd[4], "My.app/big").writeBytes(ByteArray(2_000_000))
            CommandResult("", "", 0, pid = 1)
        }

        assertCode(AgentErrorCode.ArtifactTooLarge) { extractor.extract(zip("My.app/Info.plist" to "p"), File(tmp.root, "x")) }
    }
}

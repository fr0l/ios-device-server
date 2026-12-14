package com.badoo.automation.deviceserver.artifacts

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.PlistJson
import com.badoo.automation.deviceserver.command.IShellCommand
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipFile

/** Metadata of a simulator `.app` taken from its Info.plist. */
data class AppMetadata(val bundleId: String, val version: String?, val buildNumber: String?, val appPath: String)

/**
 * Extracts a `.zip` / `.ipa` holding one simulator `.app` and checks it runs on this host's simulators.
 * Entries are validated before `ditto` extracts them, so `..`, absolute paths and escaping symlinks are refused.
 */
class AppArchiveExtractor(
    private val shell: IShellCommand,
    private val maxExpandedBytes: Long,
    private val hostArch: String = hostArchitecture()
) {
    private val plist = PlistJson(shell)

    fun extract(archive: File, into: File): AppMetadata {
        validateEntries(archive)
        into.mkdirs()
        // ditto keeps executable bits and symlinks, which java.util.zip drops
        val result = shell.exec(listOf("/usr/bin/ditto", "-x", "-k", archive.absolutePath, into.absolutePath), timeOut = TIMEOUT, returnFailure = true)
        if (!result.isSuccess) throw notSimulatorBuild("Cannot extract ${archive.name}: ${result.stdErr.trim()}")
        rejectEscapingLinks(into.toPath())
        checkExtractedSize(into.toPath())

        val app = findApp(into)
        val info = plist.read(File(app, "Info.plist"))
        val bundleId = info.path("CFBundleIdentifier").asText("").ifEmpty { throw notSimulatorBuild("${app.name} has no CFBundleIdentifier") }
        val platforms = info.path("CFBundleSupportedPlatforms").map { it.asText() }
        if ("iPhoneSimulator" !in platforms) {
            throw notSimulatorBuild("${app.name} is built for $platforms, not for the iOS simulator")
        }
        checkArchitecture(File(app, info.path("CFBundleExecutable").asText(app.nameWithoutExtension)))
        return AppMetadata(
            bundleId = bundleId,
            version = info.path("CFBundleShortVersionString").textOrNull(),
            buildNumber = info.path("CFBundleVersion").textOrNull(),
            appPath = app.relativeTo(into).path
        )
    }

    private fun validateEntries(archive: File) {
        val entries = try {
            ZipFile(archive).use { zip -> zip.entries().asSequence().map { it.name to it.size }.toList() }
        } catch (e: Exception) {
            throw notSimulatorBuild("${archive.name} is not a zip archive: ${e.message}")
        }
        entries.forEach { (name, _) ->
            val path = try {
                Path.of(name).normalize()
            } catch (e: InvalidPathException) {
                throw notSimulatorBuild("${archive.name} holds an invalid entry name")
            }
            if (name.startsWith("/") || name.contains('\\') || path.startsWith("..") || path.isAbsolute) {
                throw notSimulatorBuild("${archive.name} holds an unsafe entry: $name")
            }
        }
        if (entries.size > MAX_FILES) throw AgentException(AgentErrorCode.ArtifactTooLarge, "${archive.name} holds more than $MAX_FILES entries")
        if (entries.sumOf { it.second.coerceAtLeast(0) } > maxExpandedBytes) {
            throw AgentException(AgentErrorCode.ArtifactTooLarge, "${archive.name} expands to more than $maxExpandedBytes bytes")
        }
    }

    // Follows each link's whole chain, so links through other links cannot leave the root either.
    private fun rejectEscapingLinks(root: Path) {
        val realRoot = root.toRealPath()
        Files.walk(root).use { paths ->
            paths.filter { Files.isSymbolicLink(it) }.forEach { link ->
                val target = try {
                    link.toRealPath()
                } catch (e: IOException) {
                    throw notSimulatorBuild("Archive holds a dangling symlink: ${root.relativize(link)}")
                }
                if (!target.startsWith(realRoot)) {
                    throw notSimulatorBuild("Archive holds a symlink leaving the archive: ${root.relativize(link)}")
                }
            }
        }
    }

    // Declared entry sizes come from the archive author; measure what was really written.
    private fun checkExtractedSize(root: Path) {
        var files = 0
        var bytes = 0L
        Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach {
                files++
                bytes += Files.size(it)
            }
        }
        if (bytes > maxExpandedBytes || files > MAX_FILES) {
            throw AgentException(AgentErrorCode.ArtifactTooLarge, "Archive expands to $files files / $bytes bytes, above the limit")
        }
    }

    private fun findApp(root: File): File {
        val candidates = listOf(root, File(root, "Payload")).flatMap { dir ->
            dir.listFiles { f -> f.isDirectory && f.extension == "app" && !Files.isSymbolicLink(f.toPath()) }?.toList() ?: emptyList()
        }
        return candidates.singleOrNull()
            ?: throw notSimulatorBuild("Archive must hold exactly one .app at its top or in Payload/; found ${candidates.map { it.name }}")
    }

    private fun checkArchitecture(executable: File) {
        if (!Files.isRegularFile(executable.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw notSimulatorBuild("Executable ${executable.name} is missing")
        }
        val result = shell.exec(listOf("/usr/bin/lipo", "-archs", executable.absolutePath), timeOut = TIMEOUT, returnFailure = true)
        val archs = result.stdOut.trim().split(Regex("\\s+"))
        if (!result.isSuccess || hostArch !in archs) {
            throw notSimulatorBuild("${executable.name} is built for ${archs.joinToString()}; this host needs $hostArch")
        }
    }

    private fun com.fasterxml.jackson.databind.JsonNode.textOrNull(): String? = takeIf { it.isTextual }?.asText()

    private fun notSimulatorBuild(message: String) = AgentException(AgentErrorCode.NotSimulatorBuild, message)

    companion object {
        private val TIMEOUT: Duration = Duration.ofMinutes(5)
        private const val MAX_FILES = 200_000

        fun hostArchitecture(): String = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "arm64"
            else -> "x86_64"
        }
    }
}

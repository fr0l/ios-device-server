package com.badoo.automation.deviceserver.agent.observe

import com.badoo.automation.deviceserver.errors.invalidArgument
import com.badoo.automation.deviceserver.data.DeviceRef
import java.io.File
import java.io.FileNotFoundException
import java.time.Clock
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.time.ZoneOffset
import java.util.UUID

/** Per-lease files (screenshots, videos) kept for [ttl], also after the lease ended. */
class ArtifactStore(
    private val root: File,
    private val ttl: Duration,
    private val clock: Clock
) {
    fun newFile(ref: DeviceRef, prefix: String, extension: String): File {
        val stamp = TIMESTAMP.format(clock.instant())
        val name = "$prefix-$stamp-${UUID.randomUUID().toString().take(8)}.$extension"
        return File(refDir(ref).apply { mkdirs() }, requireSafe(name))
    }

    fun file(ref: DeviceRef, name: String): File {
        val file = File(refDir(ref), requireSafe(name))
        if (!file.isFile) throw FileNotFoundException("Artifact $name of $ref not found or expired")
        return file
    }

    fun urlPath(ref: DeviceRef, name: String): String = "/devices/$ref/artifacts/$name"

    fun sweep() {
        val oldest = clock.instant().minus(ttl).toEpochMilli()
        root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            dir.listFiles()?.filter { it.isFile && it.lastModified() < oldest }?.forEach { it.delete() }
            if (dir.list()?.isEmpty() == true) dir.delete()
        }
    }

    private fun refDir(ref: DeviceRef): File = File(root, requireSafe(ref))

    private fun requireSafe(name: String): String {
        if (!SAFE_NAME.matches(name) || name.startsWith(".")) invalidArgument("Invalid artifact or device name: $name")
        return name
    }

    private companion object {
        val SAFE_NAME = Regex("[A-Za-z0-9._-]{1,200}")
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
    }
}

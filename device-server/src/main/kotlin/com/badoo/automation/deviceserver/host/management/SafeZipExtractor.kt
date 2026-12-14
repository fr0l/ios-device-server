package com.badoo.automation.deviceserver.host.management

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipFile

/** The archive tries to write outside its destination, or expands beyond the limits: HTTP 422. */
class UnsafeArchiveException(message: String) : IllegalArgumentException(message)

/**
 * Zip extraction that rejects zip-slip entries (absolute or escaping paths) and zip bombs (too many entries or bytes).
 * Symlinks are never created: entries are written as regular files. On failure the destination is removed.
 */
object SafeZipExtractor {
    private const val DEFAULT_MAX_ENTRIES = 200_000

    fun extract(zipFile: File, destination: File, maxExtractedBytes: Long, maxEntries: Int = DEFAULT_MAX_ENTRIES) {
        val root = destination.toPath().toAbsolutePath().normalize()
        try {
            destination.mkdirs()
            var written = 0L
            ZipFile(zipFile).use { zip ->
                zip.entries().asSequence().forEachIndexed { index, entry ->
                    if (index >= maxEntries) throw UnsafeArchiveException("Archive has more than $maxEntries entries")

                    val target = root.resolve(entry.name).normalize()
                    if (entry.name.startsWith("/") || '\u0000' in entry.name || !target.startsWith(root)) {
                        throw UnsafeArchiveException("Archive entry \"${entry.name}\" points outside the destination")
                    }

                    val file = target.toFile()
                    if (entry.isDirectory) {
                        file.mkdirs()
                    } else {
                        file.parentFile.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            file.outputStream().use { output ->
                                written += copyLimited(input, output, maxExtractedBytes - written)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            destination.deleteRecursively()
            throw e
        }
    }

    private fun copyLimited(input: InputStream, output: OutputStream, remaining: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return copied
            copied += read
            if (copied > remaining) throw UnsafeArchiveException("Archive expands beyond the artifacts.max_extracted_bytes limit")
            output.write(buffer, 0, read)
        }
    }
}

package com.badoo.automation.deviceserver.host.management

import java.io.File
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
                if (zip.size() > maxEntries) throw UnsafeArchiveException("Archive has more than $maxEntries entries")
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
                        if (!file.parentFile.isDirectory && !file.parentFile.mkdirs()) {
                            throw UnsafeArchiveException("Archive entry \"${entry.name}\" needs a directory where a file is")
                        }
                        zip.getInputStream(entry).use { input ->
                            file.outputStream().use { output ->
                                written += copyAtMost(input, output, maxExtractedBytes - written) {
                                    UnsafeArchiveException("Archive expands beyond the artifacts.max_extracted_bytes limit")
                                }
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
}

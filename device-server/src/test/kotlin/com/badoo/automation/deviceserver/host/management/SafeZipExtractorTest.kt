package com.badoo.automation.deviceserver.host.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertFailsWith

class SafeZipExtractorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun zip(vararg entries: Pair<String, String>): File {
        val file = tmp.newFile("archive.zip")
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, content) ->
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun extractsFilesAndCreatesParents() {
        val destination = File(tmp.root, "out")

        SafeZipExtractor.extract(zip("App.app/" to "", "App.app/Info.plist" to "plist", "App.app/a/b/c" to "x"), destination, 1_000)

        assertEquals("plist", File(destination, "App.app/Info.plist").readText())
        assertEquals("x", File(destination, "App.app/a/b/c").readText())
    }

    @Test
    fun rejectsEntriesEscapingTheDestination() {
        listOf("../evil", "App.app/../../evil", "/tmp/evil").forEach { name ->
            val destination = File(tmp.root, "out-${name.hashCode()}")
            val archive = zip(name to "boom")

            assertFailsWith<UnsafeArchiveException>(name) { SafeZipExtractor.extract(archive, destination, 1_000) }
            assertFalse(File(tmp.root, "evil").exists())
            assertFalse(destination.exists())
            archive.delete()
        }
    }

    @Test
    fun rejectsOversizedExpansion() {
        val destination = File(tmp.root, "out")

        assertFailsWith<UnsafeArchiveException> {
            SafeZipExtractor.extract(zip("a" to "1234567890", "b" to "1234567890"), destination, 15)
        }
        assertFalse(destination.exists())
    }

    @Test
    fun rejectsFileWhereDirectoryIsNeeded() {
        val destination = File(tmp.root, "out")

        assertFailsWith<UnsafeArchiveException> {
            SafeZipExtractor.extract(zip("a" to "file", "a/b" to "x"), destination, 1_000)
        }
    }

    @Test
    fun rejectsTooManyEntries() {
        val destination = File(tmp.root, "out")

        assertFailsWith<UnsafeArchiveException> {
            SafeZipExtractor.extract(zip("a" to "", "b" to "", "c" to ""), destination, 1_000, maxEntries = 2)
        }
    }
}

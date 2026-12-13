package org.grakovne.sideload.kindle.common

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ZipArchiveServiceTest {

    @TempDir
    lateinit var tempDir: File

    private val sut = ZipArchiveService()

    private fun buildZip(target: File, entries: Map<String, String>) {
        ZipOutputStream(FileOutputStream(target)).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test
    fun `unpacks the archive into the target folder preserving the entry structure`() {
        val target = File(tempDir, "target").apply { mkdirs() }
        val zipFile = File(tempDir, "archive.zip")
        buildZip(
            zipFile,
            mapOf(
                "configuration.toml" to "key = value",
                "covers/default_cover.jpeg" to "jpeg-bytes"
            )
        )

        assertDoesNotThrow { sut.unpack(zipFile, target) }

        assertEquals("key = value", File(target, "configuration.toml").readText())
        assertEquals("jpeg-bytes", File(target, "covers/default_cover.jpeg").readText())
    }

    @Test
    fun `drops symlink entries instead of materialising them`() {
        val target = File(tempDir, "target").apply { mkdirs() }
        val zipFile = File(tempDir, "books.zip").apply { writeBytes(Base64.getDecoder().decode(SYMLINK_ARCHIVE)) }

        sut.unpack(zipFile, target)

        assertTrue(File(target, "good.fb2").exists())
        assertFalse(File(target, "leak").exists())
    }

    @Test
    fun `throws on a corrupt archive`() {
        val corrupt = File(tempDir, "corrupt.zip").apply { writeBytes("this is not a zip".toByteArray()) }
        val target = File(tempDir, "corrupt-target").apply { mkdirs() }

        assertFailsWith<net.lingala.zip4j.exception.ZipException> {
            sut.unpack(corrupt, target)
        }
    }

    // a zip made with `zip -y`: a plain good.fb2 entry and a "leak" entry stored as a unix symbolic link
    private val SYMLINK_ARCHIVE = "UEsDBBQAAAAIADBcjV3ez2wTYgAAAHwAAAAIABwAZ29vZC5mYjJVVAkAA4yCHmuMgh5rdXgLAAEE6AMAAAToAwAAs3HLTC7JzM9zys/PVqjIzckrtlXKKCkpsNLXLy8v10svykwqLU4t0isq1QfK6qdBVCcBVesb6Rko2XEp2CTlp1Ta2RSngmXsbArsSlKLS2z0C+xs9OGC+mBFXDb6SNbZAQBQSwMECgAAAAAAMFyNXf8RScQIAAAACAAAAAQAHABsZWFrVVQJAAOMgh5rjIIea3V4CwABBOgDAAAE6AMAAGdvb2QuZmIyUEsBAh4DFAAAAAgAMFyNXd7PbBNiAAAAfAAAAAgAGAAAAAAAAQAAAKSBAAAAAGdvb2QuZmIyVVQFAAOMgh5rdXgLAAEE6AMAAAToAwAAUEsBAh4DCgAAAAAAMFyNXf8RScQIAAAACAAAAAQAGAAAAAAAAAAAAP+hpAAAAGxlYWtVVAUAA4yCHmt1eAsAAQToAwAABOgDAABQSwUGAAAAAAIAAgCYAAAA6gAAAAAA"
}

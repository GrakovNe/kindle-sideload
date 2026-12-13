package org.grakovne.sideload.kindle.converter.preprocessing

import org.grakovne.sideload.kindle.common.ZipArchiveService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConvertationFilePreprocessingServiceTest {

    @TempDir
    lateinit var tempDir: File

    private val zipArchiveService = ZipArchiveService()

    @Test
    fun `applies the rules to a plain file in order`() {
        val file = File(tempDir, "book.fb2").apply { writeText("body") }
        val applied = mutableListOf<String>()
        val sut = service(
            recordingRule("first", applied) { it.appendText("-1") },
            recordingRule("second", applied) { it.appendText("-2") }
        )

        sut.preprocess(file)

        assertEquals(listOf("first", "second"), applied)
        assertEquals("body-1-2", file.readText())
    }

    @Test
    fun `keeps going with the other rules when one fails`() {
        val file = File(tempDir, "book.fb2").apply { writeText("body") }
        val sut = service(
            rule(applicable = true) { throw IllegalStateException("broken rule") },
            recordingRule("second", mutableListOf()) { it.appendText("-fixed") }
        )

        sut.preprocess(file)

        assertEquals("body-fixed", file.readText())
    }

    @Test
    fun `leaves the file untouched when no rule is applicable`() {
        val file = File(tempDir, "book.fb2").apply { writeText("body") }
        val sut = service(rule(applicable = false) { error("must not run") })

        sut.preprocess(file)

        assertEquals("body", file.readText())
    }

    @Test
    fun `adds the xml declaration to a plain fb2 file that lacks it`() {
        val file = File(tempDir, "book.fb2").apply { writeText(fb2Body()) }
        val sut = service(XmlDeclarationRule())

        sut.preprocess(file)

        assertTrue(file.readText().startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
    }

    @Test
    fun `leaves a file with the declaration preceded by whitespace untouched`() {
        val content = "\n  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + fb2Body()
        val file = File(tempDir, "book.fb2").apply { writeText(content) }
        val sut = service(XmlDeclarationRule())

        sut.preprocess(file)

        assertEquals(content, file.readText())
    }

    @Test
    fun `fixes an fb2 file inside the archive`() {
        val archive = archive("books.zip", "inner.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        val inner = readArchiveEntry(archive, "inner.fb2")
        assertTrue(inner.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
        assertTrue(inner.contains("<FictionBook"))
    }

    @Test
    fun `leaves the archive untouched when nothing inside is applicable`() {
        val archive = archive("books.zip", "readme.txt" to "not a book")
        val before = archive.readBytes()
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertContentEquals(before, archive.readBytes())
    }

    @Test
    fun `passes a corrupt archive through without failing`() {
        val archive = File(tempDir, "books.zip").apply { writeText("definitely not a zip") }
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertEquals("definitely not a zip", archive.readText())
    }

    @Test
    fun `passes an archive with escaping entry names through untouched`() {
        val archive = File(tempDir, "books.zip")
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("../evil.fb2"))
            zip.write(fb2Body().toByteArray())
            zip.closeEntry()
        }
        val before = archive.readBytes()
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertContentEquals(before, archive.readBytes())
    }

    @Test
    fun `passes an archive with absolute entry names through untouched`() {
        val archive = File(tempDir, "books.zip")
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("/abs.fb2"))
            zip.write(fb2Body().toByteArray())
            zip.closeEntry()
        }
        val before = archive.readBytes()
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertContentEquals(before, archive.readBytes())
    }

    @Test
    fun `passes an archive with backslash traversal entry names through untouched`() {
        val archive = File(tempDir, "books.zip")
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("..\\evil.fb2"))
            zip.write(fb2Body().toByteArray())
            zip.closeEntry()
        }
        val before = archive.readBytes()
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertContentEquals(before, archive.readBytes())
    }

    @Test
    fun `passes an archive with mid-path traversal entry names through untouched`() {
        val archive = File(tempDir, "books.zip")
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("covers/../evil.fb2"))
            zip.write(fb2Body().toByteArray())
            zip.closeEntry()
        }
        val before = archive.readBytes()
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertContentEquals(before, archive.readBytes())
    }

    @Test
    fun `fixes only the applicable file inside a nested archive and keeps the layout`() {
        val archive = archive("books.zip", "covers/inner.fb2" to fb2Body(), "readme.txt" to "not a book")
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertTrue(readArchiveEntry(archive, "covers/inner.fb2").startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
        assertEquals("not a book", readArchiveEntry(archive, "readme.txt"))
    }

    @Test
    fun `keeps the archive byte-identical on the second run`() {
        val archive = archive("books.zip", "inner.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)
        val afterFirstRun = archive.readBytes()

        sut.preprocess(archive)

        assertContentEquals(afterFirstRun, archive.readBytes())
    }

    @Test
    fun `does not let an archive symlink entry reach outside the extraction folder`() {
        val archive = File(tempDir, "books.zip").apply { writeBytes(symlinkArchiveBytes) }
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        // the symlink entry is dropped on extraction, the plain file inside the same archive is still fixed
        assertTrue(readArchiveEntry(archive, "good.fb2").startsWith("<?xml"))
        assertFalse(entryNames(archive).contains("leak"))
    }

    @Test
    fun `does not overwrite an archive entry matching the rule temporary file name`() {
        val archive = archive("books.zip", "a.fb2" to fb2Body(), "a.fb2.preprocessing" to "keep me")
        val sut = service(XmlDeclarationRule())

        sut.preprocess(archive)

        assertTrue(readArchiveEntry(archive, "a.fb2").startsWith("<?xml"))
        assertEquals("keep me", readArchiveEntry(archive, "a.fb2.preprocessing"))
    }

    private fun service(vararg rules: ConvertationFilePreprocessingRule) =
        ConvertationFilePreprocessingService(rules.toList(), zipArchiveService)

    private fun rule(applicable: Boolean, action: (File) -> Unit) = object : ConvertationFilePreprocessingRule {
        override fun isApplicable(file: File) = applicable
        override fun apply(file: File) = action(file)
    }

    private fun recordingRule(name: String, applied: MutableList<String>, action: (File) -> Unit) =
        rule(applicable = true) { file ->
            applied.add(name)
            action(file)
        }

    private fun archive(name: String, vararg entries: Pair<String, String>): File {
        val file = File(tempDir, name)

        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            entries.forEach { (entryName, content) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }

        return file
    }

    private fun readArchiveEntry(archive: File, entryName: String): String = ZipFile(archive).use { zip ->
        zip.getInputStream(zip.getEntry(entryName)).readBytes().toString(Charsets.UTF_8)
    }

    private fun entryNames(archive: File): List<String> = ZipFile(archive).use { zip ->
        zip.entries().asSequence().map { it.name }.toList()
    }

    private fun fb2Body() = """<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
 <body><section><p>Текст</p></section></body>
</FictionBook>"""

    // a zip made with `zip -y`: a plain good.fb2 entry and a "leak" entry stored as a unix symbolic link to good.fb2
    private val symlinkArchiveBytes = Base64.getDecoder().decode(
        "UEsDBBQAAAAIADBcjV3ez2wTYgAAAHwAAAAIABwAZ29vZC5mYjJVVAkAA4yCHmuMgh5rdXgLAAEE6AMAAAToAwAAs3HLTC7JzM9zys/PVqjIzckrtlXKKCkpsNLXLy8v10svykwqLU4t0isq1QfK6qdBVCcBVesb6Rko2XEp2CTlp1Ta2RSngmXsbArsSlKLS2z0C+xs9OGC+mBFXDb6SNbZAQBQSwMECgAAAAAAMFyNXf8RScQIAAAACAAAAAQAHABsZWFrVVQJAAOMgh5rjIIea3V4CwABBOgDAAAE6AMAAGdvb2QuZmIyUEsBAh4DFAAAAAgAMFyNXd7PbBNiAAAAfAAAAAgAGAAAAAAAAQAAAKSBAAAAAGdvb2QuZmIyVVQFAAOMgh5rdXgLAAEE6AMAAAToAwAAUEsBAh4DCgAAAAAAMFyNXf8RScQIAAAACAAAAAQAGAAAAAAAAAAAAP+hpAAAAGxlYWtVVAUAA4yCHmt1eAsAAQToAwAABOgDAABQSwUGAAAAAAIAAgCYAAAA6gAAAAAA"
    )
}

package org.grakovne.sideload.kindle.converter.preprocessing

import org.grakovne.sideload.kindle.common.ZipArchiveService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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

    private fun fb2Body() = """<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
 <body><section><p>Текст</p></section></body>
</FictionBook>"""
}

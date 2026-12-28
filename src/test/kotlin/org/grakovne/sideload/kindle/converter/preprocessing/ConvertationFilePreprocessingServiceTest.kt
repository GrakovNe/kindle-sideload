package org.grakovne.sideload.kindle.converter.preprocessing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConvertationFilePreprocessingServiceTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `applies the rules to a plain file in order and returns it`() {
        val file = File(tempDir, "book.fb2").apply { writeText("body") }
        val applied = mutableListOf<String>()
        val sut = service(
            recordingRule("first", applied) { it.appendText("-1") },
            recordingRule("second", applied) { it.appendText("-2") }
        )

        val result = sut.preprocess(file)

        assertSame(file, result)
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

        val book = sut.preprocess(file)

        assertTrue(book.readText().startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
    }

    @Test
    fun `leaves a file with the declaration preceded by whitespace untouched`() {
        val content = "\n  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + fb2Body()
        val file = File(tempDir, "book.fb2").apply { writeText(content) }
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(file)

        assertEquals(content, book.readText())
    }

    @Test
    fun `extracts the single fb2 from the archive and fixes it`() {
        val archive = archive("books.zip", "inner.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("inner.fb2", book.name)
        assertEquals(tempDir.absolutePath, book.parentFile.absolutePath)
        assertTrue(book.readText().startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
    }

    @Test
    fun `extracts nested and traversal entry names by basename into the book folder`() {
        val archive = archive("books.zip", "covers/../inner.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("inner.fb2", book.name)
        assertEquals(tempDir.absolutePath, book.parentFile.absolutePath)
        assertFalse(File(tempDir, "covers").exists())
    }

    @Test
    fun `extracts the single fb2 with control characters stripped from the entry name`() {
        val archive = archive("books.zip", "x\ny.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("x_y.fb2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `extracts the single fb2 with C1 control characters stripped from the entry name`() {
        val archive = archive("books.zip", "x\u0085y.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("x_y.fb2", book.name)
    }

    @Test
    fun `extracts the single fb2 keeping a Cyrillic entry name intact`() {
        val archive = archive("books.zip", "Толстой_Анна_Каренина.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("Толстой_Анна_Каренина.fb2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `extracts a single fb2 entry regardless of the entry name case`() {
        val archive = archive("books.zip", "BOOK.FB2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("BOOK.FB2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `unwraps a zip archive even when it carries an fb2 file name`() {
        val archive = archive("books.fb2", "inner.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("inner.fb2", book.name)
        assertEquals(tempDir.absolutePath, book.parentFile.absolutePath)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `fails when the archive with an fb2 file name contains anything but a single fb2`() {
        val archive = archive("books.fb2", "a.fb2" to fb2Body(), "b.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(archive) }
    }

    @Test
    fun `unwraps an archive whose entry carries the archive's own name`() {
        // a renamed book.fb2.zip keeps the inner name, so the target path is the archive itself
        val archive = archive("book.fb2", "book.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("book.fb2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `unwraps an archive whose entry path sanitises onto the archive's own name`() {
        val archive = archive("book.fb2", "sub/../book.fb2" to fb2Body())
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("book.fb2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `ignores directory entries when looking for the single fb2`() {
        val archive = File(tempDir, "books.fb2")
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("covers/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("inner.fb2"))
            zip.write(fb2Body().toByteArray())
            zip.closeEntry()
        }
        val sut = service(XmlDeclarationRule())

        val book = sut.preprocess(archive)

        assertEquals("inner.fb2", book.name)
        assertTrue(book.readText().startsWith("<?xml"))
    }

    @Test
    fun `leaves degenerate files shorter than the zip magic untouched`() {
        val empty = File(tempDir, "empty.fb2").apply { createNewFile() }
        val short = File(tempDir, "short.fb2").apply { writeBytes(byteArrayOf(0x50, 0x4B)) }
        val sut = service()

        assertSame(empty, sut.preprocess(empty))
        assertSame(short, sut.preprocess(short))
    }

    @Test
    fun `fails when a file with the zip magic under an fb2 name is not a readable archive`() {
        val broken = File(tempDir, "trunc.fb2").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x01, 0x02)) }
        val sut = service(XmlDeclarationRule())

        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(broken) }
    }

    @Test
    fun `leaves a real epub untouched for the bypass converter`() {
        // an epub is a zip starting with the same magic; it must reach EpubBypassConverterService as is
        val epub = archive(
            "book.epub",
            "mimetype" to "application/epub+zip",
            "META-INF/container.xml" to "<container/>",
            "OEBPS/content.xhtml" to "<html/>"
        )
        val sut = service(XmlDeclarationRule())

        assertSame(epub, sut.preprocess(epub))
    }

    @Test
    fun `fails when the archive contains anything but a single fb2`() {
        val sut = service(XmlDeclarationRule())

        val empty = archive("empty.zip")
        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(empty) }

        val noBooks = archive("no-books.zip", "readme.txt" to "not a book")
        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(noBooks) }

        val severalBooks = archive("several-books.zip", "a.fb2" to fb2Body(), "b.fb2" to fb2Body())
        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(severalBooks) }

        val bookWithExtras = archive("book-with-extras.zip", "a.fb2" to fb2Body(), "cover.jpg" to "jpeg-bytes")
        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(bookWithExtras) }
    }

    @Test
    fun `fails when the archive is corrupted`() {
        val archive = File(tempDir, "books.zip").apply { writeText("definitely not a zip") }
        val sut = service(XmlDeclarationRule())

        assertFailsWith<ConvertationFileUnpackException> { sut.preprocess(archive) }
    }

    private fun service(vararg rules: ConvertationFilePreprocessingRule) =
        ConvertationFilePreprocessingService(rules.toList())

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

    private fun fb2Body() = """<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
 <body><section><p>Текст</p></section></body>
</FictionBook>"""
}

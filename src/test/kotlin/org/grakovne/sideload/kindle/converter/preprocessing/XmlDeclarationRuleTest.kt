package org.grakovne.sideload.kindle.converter.preprocessing

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XmlDeclarationRuleTest {

    @TempDir
    lateinit var tempDir: File

    private val sut = XmlDeclarationRule()

    @Test
    fun `is applicable to an fb2 file without the xml declaration`() {
        val file = file("book.fb2", fb2Body().toByteArray())

        assertTrue(sut.isApplicable(file))
    }

    @Test
    fun `is not applicable to an fb2 file with the xml declaration`() {
        val file = file("book.fb2", ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + fb2Body()).toByteArray())

        assertFalse(sut.isApplicable(file))
    }

    @Test
    fun `is not applicable to a file with another extension`() {
        val file = file("book.txt", fb2Body().toByteArray())

        assertFalse(sut.isApplicable(file))
    }

    @Test
    fun `is not applicable when the xml declaration is preceded by whitespace`() {
        val file = file("book.fb2", ("\n  <?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + fb2Body()).toByteArray())

        assertFalse(sut.isApplicable(file))
    }

    @Test
    fun `is not applicable to a file with a bom and the xml declaration`() {
        val file = File(tempDir, "book.fb2")
        file.writeBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + fb2Body()).toByteArray()
        )

        assertFalse(sut.isApplicable(file))
    }

    @Test
    fun `is not applicable to a file that is not valid UTF-8`() {
        val file = file("book.fb2", fb2Body().toByteArray() + byteArrayOf(0xFF.toByte(), 0x80.toByte()))

        assertFalse(sut.isApplicable(file))
    }

    @Test
    fun `is applicable to a multi-byte character split across chunk boundaries`() {
        val content = "a".repeat(8191) + "я" + "a".repeat(10)

        assertTrue(sut.isApplicable(file("book.fb2", content.toByteArray())))
    }

    @Test
    fun `is not applicable when a multi-byte sequence is truncated at the end of the file`() {
        val content = "a".repeat(8191).toByteArray() + byteArrayOf(0xC3.toByte())

        assertFalse(sut.isApplicable(file("book.fb2", content)))
    }

    @Test
    fun `is not applicable when a continuation byte is invalid across a chunk boundary`() {
        val content = "a".repeat(8191).toByteArray() + byteArrayOf(0xC3.toByte(), 0x28)

        assertFalse(sut.isApplicable(file("book.fb2", content)))
    }

    @Test
    fun `apply prepends the declaration and keeps the original content`() {
        val file = file("book.fb2", fb2Body().toByteArray())
        val original = file.readText()

        sut.apply(file)

        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n$original", file.readText())
    }

    @Test
    fun `apply keeps the utf-8 bom in front of the declaration`() {
        val file = File(tempDir, "book.fb2")
        file.writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + fb2Body().toByteArray())

        sut.apply(file)

        assertTrue(file.readText().startsWith("\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"))
    }

    private fun file(name: String, content: ByteArray): File = File(tempDir, name).apply { writeBytes(content) }

    private fun fb2Body() = """<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
 <description><title-info><book-title>Книга</book-title></title-info></description>
 <body><section><p>Текст</p></section></body>
</FictionBook>"""
}

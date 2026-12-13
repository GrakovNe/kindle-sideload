package org.grakovne.sideload.kindle.converter.preprocessing

import org.springframework.stereotype.Component
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Component
class XmlDeclarationRule : ConvertationFilePreprocessingRule {

    override fun isApplicable(file: File): Boolean =
        file.extension.equals(FB2_EXTENSION, ignoreCase = true) &&
            !hasXmlDeclaration(file) &&
            isUTF8(file.readBytes())

    override fun apply(file: File) {
        val content = file.readBytes()
        val updated = if (content.startsWith(UTF8_BOM)) {
            UTF8_BOM + DECLARATION + content.copyOfRange(UTF8_BOM.size, content.size)
        } else {
            DECLARATION + content
        }

        val temporary = Files.createTempFile(file.parentFile.toPath(), file.name, ".$TEMPORARY_SUFFIX").toFile()
        temporary.writeBytes(updated)
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun hasXmlDeclaration(file: File): Boolean {
        val head = file.inputStream().use { it.readNBytes(HEADER_SIZE) }
        val withoutBom = if (head.startsWith(UTF8_BOM)) head.copyOfRange(UTF8_BOM.size, head.size) else head

        return withoutBom.toString(Charsets.UTF_8).trimStart().startsWith(DECLARATION_MARKER)
    }

    private fun isUTF8(bytes: ByteArray): Boolean = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
    }.isSuccess

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    companion object {
        private const val FB2_EXTENSION = "fb2"
        private const val HEADER_SIZE = 512
        private const val DECLARATION_MARKER = "<?xml"
        private const val TEMPORARY_SUFFIX = "preprocessing"

        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n".toByteArray()
    }
}

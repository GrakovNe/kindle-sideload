package org.grakovne.sideload.kindle.converter.preprocessing

import org.springframework.stereotype.Component
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

@Component
class XmlDeclarationRule : ConvertationFilePreprocessingRule {

    override fun isApplicable(file: File): Boolean =
        file.extension.equals(FB2_EXTENSION, ignoreCase = true) &&
            !hasXmlDeclaration(file) &&
            isUTF8(file)

    override fun apply(file: File) {
        val hasBom = file.inputStream().use { it.readNBytes(UTF8_BOM.size) }.contentEquals(UTF8_BOM)
        // File API, not NIO Files: NIO paths reject names the platform locale cannot encode, skipping the rule
        val temporary = File.createTempFile(TEMPORARY_PREFIX, ".$TEMPORARY_SUFFIX", file.parentFile)

        try {
            temporary.outputStream().buffered().use { output ->
                if (hasBom) {
                    output.write(UTF8_BOM)
                }

                output.write(DECLARATION)

                file.inputStream().buffered().use { input ->
                    if (hasBom) {
                        input.skipNBytes(UTF8_BOM.size.toLong())
                    }

                    input.copyTo(output)
                }
            }

            if (!temporary.renameTo(file)) {
                throw IOException("unable to put the prepared file in place of ${file.name}")
            }
        } finally {
            temporary.delete()
        }
    }

    private fun hasXmlDeclaration(file: File): Boolean {
        val head = file.inputStream().use { it.readNBytes(HEADER_SIZE) }
        val withoutBom = if (head.startsWith(UTF8_BOM)) head.copyOfRange(UTF8_BOM.size, head.size) else head

        return withoutBom.toString(Charsets.UTF_8).trimStart().startsWith(DECLARATION_MARKER)
    }

    // streams the file through a reader so a big book never lands in the heap whole
    private fun isUTF8(file: File): Boolean = runCatching {
        val chars = CharArray(CHUNK_SIZE)

        file.inputStream().buffered().use { stream ->
            val reader = InputStreamReader(
                stream,
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
            )

            while (reader.read(chars) != -1) {
                // the decoded text is not needed, only the validation
            }
        }
    }.isSuccess

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    companion object {
        private const val FB2_EXTENSION = "fb2"
        private const val HEADER_SIZE = 512
        private const val CHUNK_SIZE = 8192
        private const val DECLARATION_MARKER = "<?xml"
        private const val TEMPORARY_PREFIX = "fb2"
        private const val TEMPORARY_SUFFIX = "preprocessing"

        private val UTF8_BOM = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        private val DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n".toByteArray()
    }
}

package org.grakovne.sideload.kindle.converter.preprocessing

import mu.KotlinLogging
import org.springframework.stereotype.Service
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

// Normalizes the downloaded book to the single FB2 file the converter consumes and applies the rules
// to it: unpacking is a hard requirement of the input, rule failures are logged and skipped
@Service
class ConvertationFilePreprocessingService(
    private val rules: List<ConvertationFilePreprocessingRule>
) {

    fun preprocess(file: File): File {
        val source = if (file.isZipArchive()) unpackSingleBook(file) else file

        applyRules(source)

        return source
    }

    // an fb2 zip is a compression wrapper around one file: anything else is the sender's problem
    private fun unpackSingleBook(file: File): File = try {
        ZipFile(file).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val entry = entries.singleOrNull()

            if (entry == null || !entry.name.isFb2Name()) {
                throw ConvertationFileUnpackException("The archive must contain a single fb2 file")
            }

            val book = File(file.parentFile, entry.name.basename())
            // the entry may carry the archive's own name: writing straight to the target would truncate the archive being read
            val staged = File.createTempFile("${book.name}.", ".unpacking", file.parentFile)
            try {
                zip.getInputStream(entry).use { input ->
                    staged.outputStream().buffered().use { output -> input.copyTo(output) }
                }
                Files.move(staged.toPath(), book.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                staged.delete()
            }

            book
        }
    } catch (exception: IOException) {
        throw ConvertationFileUnpackException("The archive is corrupted or unreadable", exception)
    }

    private fun applyRules(file: File) {
        var failures = 0

        rules.forEach { rule ->
            if (applyRule(rule, file, failures == 0) == RuleOutcome.FAILED) {
                failures++
            }
        }

        if (failures > 0) {
            logger.warn("A preprocessing rule failed $failures time(s) on ${file.name}, the file goes to the converter as is")
        }
    }

    // only the first failure is a WARN: per-file warnings would flood the admin log channel, the rest stay in the DEBUG log
    private fun applyRule(rule: ConvertationFilePreprocessingRule, file: File, logFailure: Boolean): RuleOutcome = try {
        if (rule.isApplicable(file)) {
            rule.apply(file)
            logger.info { "Preprocessing rule ${rule.javaClass.simpleName} applied to ${file.name}" }
            RuleOutcome.APPLIED
        } else {
            RuleOutcome.SKIPPED
        }
    } catch (exception: Exception) {
        if (logFailure) {
            logger.warn("Preprocessing rule ${rule.javaClass.simpleName} failed on ${file.name}, the rule is skipped", exception)
        } else {
            logger.debug("Preprocessing rule ${rule.javaClass.simpleName} failed on ${file.name}, the rule is skipped", exception)
        }

        RuleOutcome.FAILED
    }

    private enum class RuleOutcome { APPLIED, SKIPPED, FAILED }

    // a zip wrapped in an fb2 name must still be unpacked; the sniff is fb2-only so real epubs pass through
    private fun File.isZipArchive() =
        extension.equals("zip", ignoreCase = true) ||
            (extension.equals("fb2", ignoreCase = true) && startsWithZipMagic())

    private fun File.startsWithZipMagic() = runCatching {
        val magic = ByteArray(4)
        inputStream().use { input ->
            input.readNBytes(magic, 0, 4) == 4 && magic.contentEquals(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        }
    }.getOrDefault(false)

    private fun String.isFb2Name() = File(this).extension.equals("fb2", ignoreCase = true)

    // control characters would otherwise reach the admin-channel log lines unsanitised
    private fun String.basename() = substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\p{Cc}]"), "_")

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}

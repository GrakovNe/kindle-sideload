package org.grakovne.sideload.kindle.converter.preprocessing

import mu.KotlinLogging
import org.grakovne.sideload.kindle.common.ZipArchiveService
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipFile

// Applies the rules to a downloaded book in sequence; a broken rule is logged and skipped, never fails the book.
@Service
class ConvertationFilePreprocessingService(
    private val rules: List<ConvertationFilePreprocessingRule>,
    private val zipArchiveService: ZipArchiveService
) {

    fun preprocess(file: File) {
        runCatching {
            when {
                file.isZipArchive() -> preprocessArchive(file)
                else -> preprocessFiles(listOf(file))
            }
        }.onFailure {
            logger.warn("Preprocessing of ${file.name} failed, the book goes to the converter as is", it)
        }
    }

    private fun preprocessArchive(file: File) {
        if (hasUnsafeEntryNames(file)) {
            logger.warn("Archive ${file.name} carries entry names escaping the extraction folder, it goes to the converter as is")
            return
        }

        val workDir = Files.createTempDirectory("preprocessing").toFile()

        try {
            zipArchiveService.unpack(file, workDir)

            if (preprocessFiles(workDir.walkTopDown().filter { it.isFile }.toList())) {
                repack(workDir, file)
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    // the archives come from the bot users: an entry like ../../x.fb2 must not escape the extraction folder
    private fun hasUnsafeEntryNames(file: File): Boolean = ZipFile(file).use { zip ->
        zip.entries().asSequence().any { isUnsafeEntryName(it.name) }
    }

    private fun isUnsafeEntryName(name: String): Boolean =
        name.split("/", "\\").any { it == ".." } || name.startsWith("/") || name.startsWith("\\")

    private fun preprocessFiles(files: List<File>): Boolean {
        var changed = false
        var failures = 0

        files.forEach { file ->
            rules.forEach { rule ->
                val outcome = applyRule(rule, file, failures == 0)
                when (outcome) {
                    RuleOutcome.APPLIED -> changed = true
                    RuleOutcome.FAILED -> failures++
                    RuleOutcome.SKIPPED -> Unit
                }
            }
        }

        if (failures > 0) {
            logger.warn("A preprocessing rule failed $failures time(s), the files go to the converter as is")
        }

        return changed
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

    private fun repack(content: File, archive: File) {
        val packed = File(archive.parentFile, "${archive.name}.${UUID.randomUUID()}.tmp")

        try {
            zipArchiveService.pack(content, packed)
            Files.move(packed.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            packed.delete()
        }
    }

    private fun File.isZipArchive() = extension.equals("zip", ignoreCase = true)

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}

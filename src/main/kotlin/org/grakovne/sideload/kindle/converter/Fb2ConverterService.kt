package org.grakovne.sideload.kindle.converter

import arrow.core.Either
import mu.KotlinLogging
import org.grakovne.sideload.kindle.common.CliRunner
import org.grakovne.sideload.kindle.converter.binary.configuration.ConverterBinaryProperties
import org.grakovne.sideload.kindle.converter.binary.provider.ConverterBinaryProvider
import org.grakovne.sideload.kindle.converter.validation.ConvertationFileValidationService
import org.grakovne.sideload.kindle.environment.UserEnvironmentService
import org.grakovne.sideload.kindle.environment.configuration.EnvironmentProperties
import org.grakovne.sideload.kindle.user.preferences.domain.UserPreferences
import org.grakovne.sideload.kindle.user.preferences.service.UserPreferencesService
import org.springframework.stereotype.Service
import org.springframework.util.FileCopyUtils
import java.io.File

@Service
class Fb2ConverterService(
    private val cliRunner: CliRunner,
    private val userEnvironmentService: UserEnvironmentService,
    private val binaryProvider: ConverterBinaryProvider,
    private val binaryProperties: ConverterBinaryProperties,
    private val environmentProperties: EnvironmentProperties,
    private val userPreferencesService: UserPreferencesService,
    private val validationService: ConvertationFileValidationService
) {

    fun convertAndCollect(
        userId: String,
        book: File
    ): Either<ConvertationError, ConversionResult> {
        logger.info { "Processing the convertation of ${book.name} for user id: $userId" }

        val environment = userEnvironmentService
            .also { logger.debug { "Deploying temporary environment for $userId" } }
            .deployEnvironment(userId)
            .fold(
                ifLeft = { error ->
                    return Either
                        .Left(UnableDeployEnvironment)
                        .also { logger.error { "Unable to deploy environment for $userId. See details: $error" } }
                },
                ifRight = { it }
            )

        val inputFile = deployContent(environment, book)

        validationService
            .validate(inputFile)
            .fold(
                ifLeft = { return Either.Left(FileNotSupported) },
                ifRight = {}
            )

        val environmentFiles = environment.snapshotDirectory()
        val userPreferences = userPreferencesService.fetchPreferences(userId)
        val result = convertBook(inputFile, environment, userPreferences, useConfiguration = true)
            .fold(
                ifRight = { Either.Right(it) },
                ifLeft = { error ->
                    fallbackToDefaultConfiguration(userId, environment, environmentFiles, inputFile, userPreferences, error)
                }
            )
        val outputFiles = dropVerboseFile(userPreferences, environment.snapshotDirectory() - environmentFiles.toSet())

        return result
            .onRight { logger.info { "The convertation of ${book.name} for user id: $userId finished successfully. Output files are: ${outputFiles.map { it.name }}" } }
            .map { ConversionResult(it, environment.name, outputFiles) }
            .mapLeft { output ->
                logger.error { "The convertation of ${book.name} for user id: $userId failed: ${summarizeConverterOutput(output)}" }
                logger.debug { "The convertation of ${book.name} for user id: $userId failed with the converter output: $output" }

                UnableConvertFile(
                    details = output,
                    environmentId = environment.name
                )
            }
    }

    private fun dropVerboseFile(
        userPreferences: UserPreferences,
        outputFiles: List<File>
    ) = if (userPreferences.debugMode.not()) {
        outputFiles.filter { environmentProperties.outputFileExtensions.contains(it.extension) }
    } else {
        outputFiles
    }

    private fun File.fetchConfigurationFileName(): String? = this
        .listFiles()
        ?.find { file -> binaryProperties.configurationExtensions.any { file.extension == it } }
        ?.name

    private fun fallbackToDefaultConfiguration(
        userId: String,
        environment: File,
        environmentFiles: List<File>,
        inputFile: File,
        userPreferences: UserPreferences,
        error: String
    ): Either<String, String> {
        if (environment.fetchConfigurationFileName() == null) {
            return Either.Left(error)
        }

        logger.warn { "The conversion with the user configuration failed for user id: $userId. Retrying with the default configuration: ${summarizeConverterOutput(error)}" }
        logger.debug { "The converter output of the failed conversion for user id: $userId: $error" }

        environment
            .snapshotDirectory()
            .filterNot { environmentFiles.contains(it) }
            .forEach { it.deleteRecursively() }

        return convertBook(inputFile, environment, userPreferences, useConfiguration = false)
            .fold(
                ifRight = { converted ->
                    logger.warn { "The conversion for user id: $userId succeeded with the default configuration" }
                    Either.Right(converted)
                },
                ifLeft = { Either.Left(error) }
            )
    }

    private fun buildShellCommand(
        inputFile: File,
        environment: File,
        userPreferences: UserPreferences,
        useConfiguration: Boolean
    ): String {
        val path = binaryProvider.provideBinaryConverter().absolutePath
        val configurationKey = if (useConfiguration) {
            environment.fetchConfigurationFileName()?.let { "-c ${shellQuote(it)}" } ?: ""
        } else {
            ""
        }

        return "$path $configurationKey convert --to ${userPreferences.outputFormat.converterFormat} ${binaryProperties.converterParameters} ${shellQuote(inputFile.name)}"
            .also { logger.debug { "Shell command build: $it" } }
    }

    private fun File.snapshotDirectory() = this.listFiles()?.toList() ?: emptyList()

    private fun deployContent(
        environment: File,
        input: File
    ) = environment
        .also { logger.debug { "Deploying the environment content from ${it.path} to the environment ${environment.path}" } }
        .also {
            it
                .toPath()
                .resolve(binaryProperties.converterFileName)
                .toFile()
                .setExecutable(true)
        }
        .let {
            // File API, not NIO: the book name is a zip entry name NIO paths reject under a non-UTF-8 locale
            val inputFile = File(it, input.name)

            FileCopyUtils.copy(
                input,
                inputFile
            )

            inputFile
        }

    private fun convertBook(
        inputFile: File,
        environment: File,
        configuration: UserPreferences,
        useConfiguration: Boolean
    ) = environment
        .let {
            val runCommand = buildShellCommand(inputFile, environment, configuration, useConfiguration)
            logger.debug { "Running $runCommand on ${binaryProperties.shell} with args ${binaryProperties.shellArgs}" }

            cliRunner.runCli(
                binaryProperties.shell,
                binaryProperties.shellArgs,
                runCommand,
                it
            )
        }

    companion object {
        private val logger = KotlinLogging.logger { }

        // sender-controlled file names reach a `bash -c` string, so they must be single-quote escaped
        internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        // the superusers receive the log lines as they are: one readable reason instead of the whole converter output
        internal fun summarizeConverterOutput(output: String): String {
            val reason = output.lineSequence()
                .lastOrNull { it.contains("ERROR") }
                ?: output.lineSequence().lastOrNull { it.isNotBlank() }
                ?: "the converter produced no output"

            return reason.replace('\t', ' ').take(MAX_SUMMARIZED_OUTPUT_LENGTH)
        }

        private const val MAX_SUMMARIZED_OUTPUT_LENGTH = 400
    }
}

data class ConversionResult(
    val log: String,
    val environmentId: String,
    val output: List<File>
)

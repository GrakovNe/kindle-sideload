package org.grakovne.sideload.kindle.converter

import arrow.core.Either
import org.grakovne.sideload.kindle.common.CliRunner
import org.grakovne.sideload.kindle.common.validation.ValidationError
import org.grakovne.sideload.kindle.converter.binary.configuration.ConverterBinaryProperties
import org.grakovne.sideload.kindle.converter.binary.provider.ConverterBinaryProvider
import org.grakovne.sideload.kindle.converter.validation.ConvertationFileValidationError
import org.grakovne.sideload.kindle.converter.validation.ConvertationFileValidationService
import org.grakovne.sideload.kindle.environment.UnableDeployError
import org.grakovne.sideload.kindle.environment.UserEnvironmentService
import org.grakovne.sideload.kindle.environment.configuration.EnvironmentProperties
import org.grakovne.sideload.kindle.user.common.OutputFormat
import org.grakovne.sideload.kindle.user.preferences.domain.UserPreferences
import org.grakovne.sideload.kindle.user.preferences.service.UserPreferencesService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Fb2ConverterServiceTest {

    @TempDir
    lateinit var tempDir: File

    private val cliRunner: CliRunner = mock()
    private val userEnvironmentService: UserEnvironmentService = mock()
    private val binaryProvider: ConverterBinaryProvider = mock()
    private val userPreferencesService: UserPreferencesService = mock()
    private val validationService: ConvertationFileValidationService = mock()

    private val binaryProperties = ConverterBinaryProperties().apply {
        shell = "/bin/bash"
        shellArgs = "-c"
        converterFileName = "fbc"
        configurationExtensions = listOf("toml")
        converterParameters = "--verbose"
    }

    private val environmentProperties = EnvironmentProperties().apply {
        outputFileExtensions = listOf("epub", "azw8")
    }

    private val preferences = UserPreferences(
        id = UUID.randomUUID(),
        userId = "user-1",
        outputFormat = OutputFormat.AZW3,
        email = null,
        debugMode = false,
        automaticStk = false
    )

    private val sut = Fb2ConverterService(
        cliRunner = cliRunner,
        userEnvironmentService = userEnvironmentService,
        binaryProvider = binaryProvider,
        binaryProperties = binaryProperties,
        environmentProperties = environmentProperties,
        userPreferencesService = userPreferencesService,
        validationService = validationService
    )

    private lateinit var environment: File

    @BeforeEach
    fun setUp() {
        environment = File(tempDir, "fb2-env").apply { mkdirs() }
        // a converter binary that the production code marks executable
        File(environment, "fbc").apply { writeText("fake converter binary") }
        whenever(userEnvironmentService.deployEnvironment("user-1")).thenReturn(Either.Right(environment))
        whenever(userPreferencesService.fetchPreferences("user-1")).thenReturn(preferences)
        whenever(binaryProvider.provideBinaryConverter()).thenReturn(File(environment, "fbc"))
    }

    @Test
    fun `produces the output file reported by the converter`() {
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "book.azw8").writeText("converted azw3")
                Either.Right("conversion log")
            }

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertTrue(result.isRight())
        val conversion = result.getOrNull()
        assertEquals("conversion log", conversion?.log)
        assertEquals("fb2-env", conversion?.environmentId)
        assertEquals(listOf("book.azw8"), conversion?.output?.map { it.name })
    }

    @Test
    fun `drops verbose files when debug mode is off`() {
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "book.azw8").writeText("azw3")
                File(environment, "book.azw8.tmp").writeText("verbose temp")
                Either.Right("log")
            }

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertEquals(listOf("book.azw8"), result.getOrNull()?.output?.map { it.name })
    }

    @Test
    fun `keeps verbose files when debug mode is on`() {
        whenever(userPreferencesService.fetchPreferences("user-1"))
            .thenReturn(preferences.copy(debugMode = true))
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "book.azw8").writeText("azw3")
                File(environment, "book.azw8.tmp").writeText("verbose temp")
                Either.Right("log")
            }

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertEquals(setOf("book.azw8", "book.azw8.tmp"), result.getOrNull()?.output?.map { it.name }?.toSet())
    }

    @Test
    fun `reports file not supported when validation fails`() {
        whenever(validationService.validate(any<File>())).thenReturn(
            Either.Left(
                ValidationError(
                    ConvertationFileValidationError.FILE_IS_NOT_SUPPORTED_TYPE
                )
            )
        )

        val result = sut.convertAndCollect("user-1", book("book.pdf"))

        assertTrue(result.isLeft())
        assertEquals(FileNotSupported, result.fold(ifLeft = { it }, ifRight = { throw AssertionError() }))
    }

    @Test
    fun `reports an unable to deploy error when the environment deployment fails`() {
        whenever(userEnvironmentService.deployEnvironment("user-1"))
            .thenReturn(Either.Left(UnableDeployError))

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertTrue(result.isLeft())
        assertEquals(UnableDeployEnvironment, result.fold(ifLeft = { it }, ifRight = { throw AssertionError() }))
    }

    @Test
    fun `reports the converter output when the cli fails`() {
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenReturn(Either.Left("conversion exploded"))

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertTrue(result.isLeft())
        val error = result.fold(ifLeft = { it }, ifRight = { throw AssertionError() })
        assertEquals(UnableConvertFile("conversion exploded", "fb2-env"), error)
    }

    @Test
    fun `appends the configuration flag when the environment has a config file`() {
        File(environment, "configuration.toml").writeText("key = value")
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "book.azw8").writeText("azw3")
                Either.Right("log")
            }

        sut.convertAndCollect("user-1", book("book.fb2"))

        verify(cliRunner).runCli(
            "/bin/bash",
            "-c",
            "${File(environment, "fbc").absolutePath} -c 'configuration.toml' convert --to azw8 --verbose 'book.fb2'",
            environment
        )
    }

    @Test
    fun `omits the configuration flag when the environment has no config file`() {
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "book.azw8").writeText("azw3")
                Either.Right("log")
            }

        sut.convertAndCollect("user-1", book("book.fb2"))

        verify(cliRunner).runCli(
            "/bin/bash",
            "-c",
            "${File(environment, "fbc").absolutePath}  convert --to azw8 --verbose 'book.fb2'",
            environment
        )
    }

    @Test
    fun `quotes the book file name so shell metacharacters are not interpreted`() {
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenReturn(Either.Right("log"))

        sut.convertAndCollect("user-1", book("x; touch pwned #.fb2"))

        val commands = argumentCaptor<String>()
        verify(cliRunner).runCli(eq("/bin/bash"), eq("-c"), commands.capture(), eq(environment))
        assertTrue(commands.firstValue.contains("'x; touch pwned #.fb2'"))
    }

    @Test
    fun `shell quote wraps the value in single quotes and escapes an embedded single quote`() {
        assertEquals("'book.fb2'", Fb2ConverterService.shellQuote("book.fb2"))
        assertEquals("'The Hobbit.fb2'", Fb2ConverterService.shellQuote("The Hobbit.fb2"))
        assertEquals("'x; id #.fb2'", Fb2ConverterService.shellQuote("x; id #.fb2"))
        assertEquals("'it'\\''s.fb2'", Fb2ConverterService.shellQuote("it's.fb2"))
    }

    @Test
    fun `falls back to the default configuration when the user configuration fails`() {
        File(environment, "configuration.toml").writeText("key = value")
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenAnswer {
                File(environment, "partial.azw8").writeText("partial output")
                Either.Left("user configuration exploded")
            }
            .thenAnswer {
                File(environment, "book.azw8").writeText("azw3")
                Either.Right("default log")
            }

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertTrue(result.isRight())
        assertEquals("default log", result.getOrNull()?.log)
        assertEquals(listOf("book.azw8"), result.getOrNull()?.output?.map { it.name })
        assertFalse(File(environment, "partial.azw8").exists())

        val commands = argumentCaptor<String>()
        verify(cliRunner, times(2)).runCli(eq("/bin/bash"), eq("-c"), commands.capture(), eq(environment))
        assertTrue(commands.allValues[0].contains("-c 'configuration.toml'"))
        assertFalse(commands.allValues[1].contains("-c 'configuration.toml'"))
    }

    @Test
    fun `reports the original error when the fallback conversion fails too`() {
        File(environment, "configuration.toml").writeText("key = value")
        whenever(validationService.validate(any<File>())).thenReturn(Either.Right(Unit))
        whenever(cliRunner.runCli(any<String>(), any<String>(), any<String>(), any<File>()))
            .thenReturn(Either.Left("user configuration exploded"))
            .thenReturn(Either.Left("default configuration exploded"))

        val result = sut.convertAndCollect("user-1", book("book.fb2"))

        assertTrue(result.isLeft())
        val error = result.fold(ifLeft = { it }, ifRight = { throw AssertionError() })
        assertEquals(UnableConvertFile("user configuration exploded", "fb2-env"), error)
        verify(cliRunner, times(2)).runCli(any<String>(), any<String>(), any<String>(), any<File>())
    }

    @Test
    fun `summarizes the converter output to the last error line`() {
        val output = "start\nERROR first problem\nmore info\nERROR the real reason\n"

        assertEquals("ERROR the real reason", Fb2ConverterService.summarizeConverterOutput(output))
    }

    @Test
    fun `falls back to the last non-blank line when the converter output has no error`() {
        val output = "start\n\nfinished with a warning\n   \n"

        assertEquals("finished with a warning", Fb2ConverterService.summarizeConverterOutput(output))
    }

    @Test
    fun `truncates the summarized reason to the admin-channel safe length`() {
        val output = "ERROR ${"x".repeat(500)}"

        assertEquals(400, Fb2ConverterService.summarizeConverterOutput(output).length)
    }

    @Test
    fun `replaces tabs with spaces in the summarized reason`() {
        assertEquals("ERROR a b", Fb2ConverterService.summarizeConverterOutput("ERROR\ta\tb"))
    }

    @Test
    fun `reports the missing output when the converter produced nothing readable`() {
        assertEquals("the converter produced no output", Fb2ConverterService.summarizeConverterOutput("  \n \n"))
    }

    private fun book(name: String) = File(tempDir, name).apply { writeText("source content") }
}

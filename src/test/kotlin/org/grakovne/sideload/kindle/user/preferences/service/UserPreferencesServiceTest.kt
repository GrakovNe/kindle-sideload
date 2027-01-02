package org.grakovne.sideload.kindle.user.preferences.service

import arrow.core.Either
import org.grakovne.sideload.kindle.TestDatabase
import org.grakovne.sideload.kindle.common.validation.ValidationError
import org.grakovne.sideload.kindle.user.common.OutputFormat
import org.grakovne.sideload.kindle.user.configuration.domain.EmailNotValidError
import org.grakovne.sideload.kindle.user.preferences.repository.UserPreferencesDao
import org.grakovne.sideload.kindle.user.preferences.service.validation.UpdateEmailValidationError
import org.grakovne.sideload.kindle.user.preferences.service.validation.UpdateEmailValidationService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals

class UserPreferencesServiceTest : TestDatabase() {

    @Autowired
    lateinit var dao: UserPreferencesDao

    private val validationService: UpdateEmailValidationService = mock()
    private lateinit var sut: UserPreferencesService

    @BeforeEach
    fun setUp() {
        whenever(validationService.validate(any())).thenReturn(Either.Right(Unit))
        sut = UserPreferencesService(validationService, dao)
    }

    @Test
    fun `creates a user with the default preferences when absent`() {
        val preferences = sut.fetchPreferences("user-1")

        assertEquals("user-1", preferences.userId)
        assertEquals(OutputFormat.EPUB, preferences.outputFormat)
        assertEquals(false, preferences.debugMode)
        assertEquals(false, preferences.automaticStk)
        assertEquals(null, preferences.email)
    }

    @Test
    fun `returns the stored preferences when present`() {
        val stored = sut.fetchPreferences("user-1")
        dao.save(stored.copy(outputFormat = OutputFormat.AZW3))

        val preferences = sut.fetchPreferences("user-1")

        assertEquals(OutputFormat.AZW3, preferences.outputFormat)
        assertEquals(1L, dao.count().toLong())
    }

    @Test
    fun `updates the email when the value is valid`() {
        sut.updateEmail("user-1", "user@example.com")

        assertEquals("user@example.com", sut.fetchPreferences("user-1").email)
    }

    @Test
    fun `reports an invalid email and keeps the previous value`() {
        whenever(validationService.validate(any())).thenReturn(
            Either.Left(
                ValidationError(
                    UpdateEmailValidationError.NOT_VALID_EMAIL
                )
            )
        )

        val result = sut.updateEmail("user-1", "not-an-email")

        assertEquals(Either.Left(EmailNotValidError(UpdateEmailValidationError.NOT_VALID_EMAIL)), result)
        assertEquals(null, sut.fetchPreferences("user-1").email)
    }

    @Test
    fun `reports a non-kindle e-mail and keeps the previous value`() {
        whenever(validationService.validate(any())).thenReturn(
            Either.Left(
                ValidationError(
                    UpdateEmailValidationError.NOT_KINDLE_EMAIL
                )
            )
        )

        val result = sut.updateEmail("user-1", "user@gmail.com")

        assertEquals(Either.Left(EmailNotValidError(UpdateEmailValidationError.NOT_KINDLE_EMAIL)), result)
        assertEquals(null, sut.fetchPreferences("user-1").email)
    }

    @Test
    fun `updates the output format`() {
        sut.updateOutputFormat("user-1", OutputFormat.KEPUB)

        assertEquals(OutputFormat.KEPUB, sut.fetchPreferences("user-1").outputFormat)
    }

    @Test
    fun `updates the debug mode`() {
        sut.updateDebugMode("user-1", true)

        assertEquals(true, sut.fetchPreferences("user-1").debugMode)
    }

    @Test
    fun `updates the automatic stk flag`() {
        sut.updateAutomaticStk("user-1", true)

        assertEquals(true, sut.fetchPreferences("user-1").automaticStk)
    }
}

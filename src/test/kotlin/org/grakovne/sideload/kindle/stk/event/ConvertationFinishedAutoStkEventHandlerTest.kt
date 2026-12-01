package org.grakovne.sideload.kindle.stk.event

import arrow.core.Either
import kotlinx.coroutines.runBlocking
import org.grakovne.sideload.kindle.common.navigation.domain.Message
import org.grakovne.sideload.kindle.events.core.EventProcessingResult
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedEvent
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedStatus
import org.grakovne.sideload.kindle.stk.email.task.domain.DailyLimitExhausted
import org.grakovne.sideload.kindle.stk.email.task.domain.InternalError
import org.grakovne.sideload.kindle.stk.email.task.service.TransferEmailTaskService
import org.grakovne.sideload.kindle.telegram.handlers.screens.settings.MainScreenButton
import org.grakovne.sideload.kindle.telegram.navigation.StkLimitExhaustedMessage
import org.grakovne.sideload.kindle.telegram.sender.MessageWithNavigationSender
import org.grakovne.sideload.kindle.user.common.OutputFormat
import org.grakovne.sideload.kindle.user.preferences.domain.UserPreferences
import org.grakovne.sideload.kindle.user.preferences.service.UserPreferencesService
import org.grakovne.sideload.kindle.user.reference.domain.Type
import org.grakovne.sideload.kindle.user.reference.domain.User
import org.grakovne.sideload.kindle.user.reference.service.UserService
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConvertationFinishedAutoStkEventHandlerTest {

    private val userPreferencesService = mock<UserPreferencesService>()
    private val transferEmailTaskService = mock<TransferEmailTaskService>()
    private val messageSender = mock<MessageWithNavigationSender>()
    private val userService = mock<UserService>()

    private val user = User("user-1", "en", Type.FREE_USER, null)

    private lateinit var sut: ConvertationFinishedAutoStkEventHandler

    @BeforeEach
    fun setUp() {
        sut = ConvertationFinishedAutoStkEventHandler(
            userPreferencesService,
            transferEmailTaskService,
            messageSender,
            userService
        )
    }

    @Test
    fun `queues the stk task and the limit notice in the chat the book came from`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))
        whenever(transferEmailTaskService.submitTask(eq("user-1"), eq("env-1"), eq("-100777")))
            .thenReturn(Either.Left(DailyLimitExhausted(limit = 50, resetAt = Instant.parse("2026-12-01T00:00:00Z"))))
        whenever(userService.fetchUser("user-1")).thenReturn(user)

        sut.handleEvent(
            event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1", chatId = "-100777")
        )

        verify(transferEmailTaskService).submitTask("user-1", environmentId = "env-1", chatId = "-100777")
        verify(messageSender).sendResponse(
            chatId = eq("-100777"),
            user = eq(user),
            message = any(),
            navigation = eq(listOf(listOf(MainScreenButton)))
        )
    }

    @Test
    fun `skips the event when the conversion failed`() = runBlocking<Unit> {
        val result = sut.handleEvent(
            event(status = ConvertationFinishedStatus.FAILED, environmentId = "env-1")
        )

        assertEquals(Either.Right(EventProcessingResult.SKIPPED), result)
        verify(userPreferencesService, never()).fetchPreferences(any())
    }

    @Test
    fun `submits the stk task when auto stk is enabled and the environment is known`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))
        whenever(transferEmailTaskService.submitTask(any(), anyOrNull(), anyOrNull()))
            .thenReturn(Either.Right(Unit))

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1"))

        assertEquals(Either.Right(EventProcessingResult.PROCESSED), result)
        val userCaptor = argumentCaptor<String>()
        val envCaptor = argumentCaptor<String>()
        verify(transferEmailTaskService).submitTask(userCaptor.capture(), envCaptor.capture(), anyOrNull())
        assertEquals("user-1", userCaptor.firstValue)
        assertEquals("env-1", envCaptor.firstValue)
    }

    @Test
    fun `skips the event when auto stk is enabled but the environment id is missing`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = null))

        assertEquals(Either.Right(EventProcessingResult.SKIPPED), result)
        verify(transferEmailTaskService, never()).submitTask(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `skips the event when auto stk is disabled`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = false))

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1"))

        assertEquals(Either.Right(EventProcessingResult.SKIPPED), result)
        verify(transferEmailTaskService, never()).submitTask(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `reports the internal error when the stk task cannot be submitted`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))
        whenever(transferEmailTaskService.submitTask(eq("user-1"), eq("env-1"), anyOrNull()))
            .thenReturn(Either.Left(InternalError))

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1"))

        assertTrue(result.isLeft())
        assertEquals(InternalError, result.swap().getOrNull())
        verify(messageSender, never()).sendResponse(any<String>(), any(), any(), any())
    }

    @Test
    fun `tells the user about the daily limit when the auto stk task is rejected by it`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))
        whenever(transferEmailTaskService.submitTask(eq("user-1"), eq("env-1"), anyOrNull()))
            .thenReturn(Either.Left(DailyLimitExhausted(limit = 50, resetAt = Instant.parse("2026-12-01T00:00:00Z"))))
        whenever(userService.fetchUser("user-1")).thenReturn(user)

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1"))

        assertEquals(
            Either.Left(DailyLimitExhausted(limit = 50, resetAt = Instant.parse("2026-12-01T00:00:00Z"))),
            result,
            "the limit reason must survive the handler"
        )

        val messageCaptor = argumentCaptor<Message>()
        verify(messageSender).sendResponse(
            chatId = eq("user-1"),
            user = eq(user),
            message = messageCaptor.capture(),
            navigation = eq(listOf(listOf(MainScreenButton)))
        )
        assertEquals(StkLimitExhaustedMessage(limit = 50, resetAt = "00:00 UTC"), messageCaptor.firstValue)
    }

    @Test
    fun `keeps reporting the limit when the user cannot be reached`() = runBlocking<Unit> {
        whenever(userPreferencesService.fetchPreferences(eq("user-1")))
            .thenReturn(preferences(automaticStk = true))
        whenever(transferEmailTaskService.submitTask(eq("user-1"), eq("env-1"), anyOrNull()))
            .thenReturn(Either.Left(DailyLimitExhausted(limit = 50, resetAt = Instant.parse("2026-12-01T00:00:00Z"))))
        whenever(userService.fetchUser("user-1")).thenThrow(NoSuchElementException("User user-1 not found"))

        val result = sut.handleEvent(event(status = ConvertationFinishedStatus.SUCCESS, environmentId = "env-1"))

        assertTrue(result.isLeft())
        assertTrue(result.swap().getOrNull() is DailyLimitExhausted)
    }

    private fun event(
        status: ConvertationFinishedStatus,
        environmentId: String?,
        chatId: String? = null,
    ) = ConvertationFinishedEvent(
        userId = "user-1",
        status = status,
        log = "log",
        output = emptyList(),
        environmentId = environmentId,
        chatId = chatId,
    )

    private fun preferences(automaticStk: Boolean) = UserPreferences(
        id = UUID.randomUUID(),
        userId = "user-1",
        outputFormat = OutputFormat.EPUB,
        email = null,
        debugMode = false,
        automaticStk = automaticStk
    )
}

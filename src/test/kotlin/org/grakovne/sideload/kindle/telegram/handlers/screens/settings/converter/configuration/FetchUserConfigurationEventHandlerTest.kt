package org.grakovne.sideload.kindle.telegram.handlers.screens.settings.converter.configuration

import arrow.core.Either
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.request.SendDocument
import kotlinx.coroutines.runBlocking
import org.grakovne.sideload.kindle.common.navigation.ButtonService
import org.grakovne.sideload.kindle.events.core.EventProcessingResult
import org.grakovne.sideload.kindle.telegram.domain.ButtonPressedEvent
import org.grakovne.sideload.kindle.telegram.handlers.screens.settings.MainScreenButton
import org.grakovne.sideload.kindle.telegram.sender.MessageWithNavigationSender
import org.grakovne.sideload.kindle.telegram.state.service.UserActivityStateService
import org.grakovne.sideload.kindle.user.configuration.UserConverterConfigurationService
import org.grakovne.sideload.kindle.user.configuration.domain.ConfigurationNotFoundError
import org.grakovne.sideload.kindle.user.reference.domain.Type
import org.grakovne.sideload.kindle.user.reference.domain.User
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.grakovne.sideload.kindle.common.navigation.domain.Message as DomainMessage

class FetchUserConfigurationEventHandlerTest {

    private val bot: TelegramBot = mock()
    private val userConverterConfigurationService: UserConverterConfigurationService = mock()
    private val messageSender: MessageWithNavigationSender = mock()
    private val buttonService: ButtonService = mock()
    private val stateService: UserActivityStateService = mock()

    private val handler = FetchUserConfigurationEventHandler(
        bot,
        userConverterConfigurationService,
        messageSender,
        buttonService,
        stateService
    )

    private val user = User("user-1", "en", Type.FREE_USER, null)
    private val update: Update = mock()
    private val callbackQuery: CallbackQuery = mock()
    private val event = ButtonPressedEvent(update, user)

    private fun pressFetchUserButton() {
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.data()).thenReturn("FetchUserConfigurationButton")
        whenever(buttonService.instance("FetchUserConfigurationButton")).thenReturn(FetchUserConfigurationButton)
    }

    private fun capturedMessage(): DomainMessage {
        val messageCaptor = argumentCaptor<DomainMessage>()
        verify(messageSender).sendResponse(any<Update>(), eq(user), messageCaptor.capture(), any())
        return messageCaptor.firstValue
    }

    @Test
    fun `sends the user configuration document when it exists`() {
        whenever(userConverterConfigurationService.fetchConverterConfiguration("user-1"))
            .thenReturn(Either.Right(File("configuration.zip")))
        pressFetchUserButton()

        val result = runBlocking { handler.handleEvent(event) }

        assertEquals(Either.Right(EventProcessingResult.PROCESSED), result)
        verify(bot).execute(any<SendDocument>())
        assertTrue(capturedMessage() is ConverterUserConfigurationMessage)
    }

    @Test
    fun `replies without a document when the user has no configuration`() {
        whenever(userConverterConfigurationService.fetchConverterConfiguration("user-1"))
            .thenReturn(Either.Left(ConfigurationNotFoundError))
        pressFetchUserButton()

        val result = runBlocking { handler.handleEvent(event) }

        assertEquals(Either.Right(EventProcessingResult.PROCESSED), result)
        verify(bot, never()).execute(any<SendDocument>())
        assertTrue(capturedMessage() is ConverterUserConfigurationMessage)
    }

    @Test
    fun `skips the event when the pressed button is not the fetch-user one`() {
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.data()).thenReturn("MainScreenButton")
        whenever(buttonService.instance("MainScreenButton")).thenReturn(MainScreenButton)

        val result = runBlocking { handler.handleEvent(event) }

        assertEquals(Either.Right(EventProcessingResult.SKIPPED), result)
        verify(messageSender, never()).sendResponse(any<Update>(), any(), any(), any())
    }
}

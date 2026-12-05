package org.grakovne.sideload.kindle.telegram.handlers.screens.metrics

import arrow.core.Either
import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Update
import kotlinx.coroutines.runBlocking
import org.grakovne.sideload.kindle.common.navigation.ButtonService
import org.grakovne.sideload.kindle.events.core.EventProcessingResult
import org.grakovne.sideload.kindle.metrics.domain.ActivityMetrics
import org.grakovne.sideload.kindle.metrics.domain.PeriodicMetrics
import org.grakovne.sideload.kindle.metrics.service.ActivityMetricService
import org.grakovne.sideload.kindle.telegram.domain.ButtonPressedEvent
import org.grakovne.sideload.kindle.telegram.handlers.screens.main.RequestMetricsButton
import org.grakovne.sideload.kindle.telegram.handlers.screens.settings.MainScreenButton
import org.grakovne.sideload.kindle.telegram.sender.MessageWithNavigationSender
import org.grakovne.sideload.kindle.telegram.state.service.UserActivityStateService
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
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.grakovne.sideload.kindle.common.navigation.domain.Message as DomainMessage

class ActivityMetricsRequestedHandlerTest {

    private val messageSender: MessageWithNavigationSender = mock()
    private val activityMetricService: ActivityMetricService = mock()
    private val buttonService: ButtonService = mock()
    private val stateService: UserActivityStateService = mock()

    private val handler = ActivityMetricsRequestedHandler(
        messageSender,
        activityMetricService,
        buttonService,
        stateService
    )

    private val user = User("user-1", "en", Type.SUPER_USER, null)
    private val update: Update = mock()
    private val callbackQuery: CallbackQuery = mock()
    private val event = ButtonPressedEvent(update, user)

    @Test
    fun `shows the aggregated activity metrics to the user`() {
        whenever(activityMetricService.aggregateMetrics()).thenReturn(
            ActivityMetrics(
                fileConvertations = PeriodicMetrics(today = 1, weekly = 2, yearly = 3),
                users = PeriodicMetrics(today = 4, weekly = 5, yearly = 6)
            )
        )
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.data()).thenReturn("RequestMetricsButton")
        whenever(buttonService.instance("RequestMetricsButton")).thenReturn(RequestMetricsButton)

        val result = runBlocking { handler.handleEvent(event) }

        assertEquals(Either.Right(EventProcessingResult.PROCESSED), result)
        verify(stateService).setCurrentState(eq("user-1"), eq("RequestMetricsButton"))

        val messageCaptor = argumentCaptor<DomainMessage>()
        verify(messageSender).sendResponse(any<Update>(), eq(user), messageCaptor.capture(), any())

        val message = messageCaptor.firstValue as ActivityMetricsMessage
        assertEquals(1, message.fileConvertationsToday)
        assertEquals(2, message.fileConvertationsWeekly)
        assertEquals(3, message.fileConvertationsYearly)
        assertEquals(4, message.usersToday)
        assertEquals(5, message.usersWeekly)
        assertEquals(6, message.usersYearly)
    }

    @Test
    fun `skips the event when the pressed button is not the metrics one`() {
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.data()).thenReturn("MainScreenButton")
        whenever(buttonService.instance("MainScreenButton")).thenReturn(MainScreenButton)

        val result = runBlocking { handler.handleEvent(event) }

        assertEquals(Either.Right(EventProcessingResult.SKIPPED), result)
        verify(activityMetricService, never()).aggregateMetrics()
        verify(messageSender, never()).sendResponse(any<Update>(), any(), any(), any())
    }
}

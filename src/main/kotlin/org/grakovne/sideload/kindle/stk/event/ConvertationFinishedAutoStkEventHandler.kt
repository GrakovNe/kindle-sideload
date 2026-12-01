package org.grakovne.sideload.kindle.stk.event

import arrow.core.Either
import mu.KotlinLogging
import org.grakovne.sideload.kindle.converter.ConvertationFinished
import org.grakovne.sideload.kindle.events.core.EventHandler
import org.grakovne.sideload.kindle.events.core.EventProcessingError
import org.grakovne.sideload.kindle.events.core.EventProcessingResult
import org.grakovne.sideload.kindle.events.core.EventType
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedEvent
import org.grakovne.sideload.kindle.events.internal.ConvertationFinishedStatus
import org.grakovne.sideload.kindle.stk.email.task.domain.DailyLimitExhausted
import org.grakovne.sideload.kindle.stk.email.task.service.TransferEmailTaskService
import org.grakovne.sideload.kindle.telegram.handlers.screens.settings.MainScreenButton
import org.grakovne.sideload.kindle.telegram.navigation.toStkLimitExhaustedMessage
import org.grakovne.sideload.kindle.telegram.sender.MessageWithNavigationSender
import org.grakovne.sideload.kindle.user.preferences.service.UserPreferencesService
import org.grakovne.sideload.kindle.user.reference.service.UserService
import org.springframework.stereotype.Service

@Service
class ConvertationFinishedAutoStkEventHandler(
    private val userPreferencesService: UserPreferencesService,
    private val transferEmailTaskService: TransferEmailTaskService,
    private val messageSender: MessageWithNavigationSender,
    private val userService: UserService
) : EventHandler<ConvertationFinishedEvent, EventProcessingError>() {

    override fun acceptableEvents(): List<EventType> = listOf(ConvertationFinished)

    override suspend fun onEvent(event: ConvertationFinishedEvent): Either<EventProcessingError, EventProcessingResult> {
        if (event.status == ConvertationFinishedStatus.FAILED) {
            logger.trace { "Got ConvertationFinishedEvent with failed status, nothing to STK" }
            return Either.Right(EventProcessingResult.SKIPPED)
        }

        return when (userPreferencesService.fetchPreferences(event.userId).automaticStk) {
            true -> {
                val environmentId = event.environmentId ?: return Either
                    .Right(EventProcessingResult.SKIPPED)
                    .also { logger.error { "Got ConvertationFinishedEvent but Auto STK is enabled, but environment id is null" } }

                transferEmailTaskService
                    .submitTask(event.userId, environmentId = environmentId, chatId = event.destinationChatId)
                    .mapLeft { error ->
                        if (error is DailyLimitExhausted) {
                            notifyLimitExhausted(event.destinationChatId, event.userId, error)
                        }

                        error
                    }
                    .map { EventProcessingResult.PROCESSED }
            }

            false -> {
                logger.trace { "Got ConvertationFinishedEvent but Auto STK is disabled" }
                Either.Right(EventProcessingResult.SKIPPED)
            }
        }
    }

    // A notification failure must not mask the reason the task was rejected, and fetchUser throws
    // for a user that no longer exists, so nothing here is allowed to escape into the event bus.
    private fun notifyLimitExhausted(chatId: String, userId: String, error: DailyLimitExhausted) {
        runCatching {
            val user = userService.fetchUser(userId)

            messageSender.sendResponse(
                chatId = chatId,
                user = user,
                message = error.toStkLimitExhaustedMessage(),
                navigation = listOf(
                    listOf(MainScreenButton),
                )
            )
        }.onFailure {
            logger.warn(it) { "Unable to tell user $userId about the exhausted daily stk limit" }
        }
    }

    companion object {
        private val logger = KotlinLogging.logger {}
    }
}

package org.grakovne.sideload.kindle.telegram.configuration

import arrow.core.Either
import arrow.core.raise.either
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.UpdatesListener
import com.pengrad.telegrambot.model.Update
import jakarta.annotation.PostConstruct
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import org.grakovne.sideload.kindle.common.ifTrue
import org.grakovne.sideload.kindle.events.core.EventProcessingResult
import org.grakovne.sideload.kindle.events.core.EventSender
import org.grakovne.sideload.kindle.telegram.ConfigurationProperties
import org.grakovne.sideload.kindle.telegram.domain.ButtonPressedEvent
import org.grakovne.sideload.kindle.telegram.fetchAuthor
import org.grakovne.sideload.kindle.telegram.fetchLanguage
import org.grakovne.sideload.kindle.telegram.fetchUniqueIdentifier
import org.grakovne.sideload.kindle.telegram.fetchUserId
import org.grakovne.sideload.kindle.telegram.handlers.UnprocessedIncomingEventService
import org.grakovne.sideload.kindle.telegram.isBotAuthored
import org.grakovne.sideload.kindle.telegram.message.reference.domain.MessageStatus
import org.grakovne.sideload.kindle.telegram.message.reference.service.MessageReferenceService
import org.grakovne.sideload.kindle.telegram.sender.ResponseSender
import org.grakovne.sideload.kindle.user.message.report.service.UserMessageReportService
import org.grakovne.sideload.kindle.user.reference.service.UserService
import org.springframework.stereotype.Service

@Service
class MessageListenersConfiguration(
    private val bot: TelegramBot,
    private val eventSender: EventSender,
    private val userService: UserService,
    private val userMessageReportService: UserMessageReportService,
    private val unprocessedIncomingEventService: UnprocessedIncomingEventService,
    private val messageReferenceService: MessageReferenceService,
    private val configurationProperties: ConfigurationProperties,
    private val responseSender: ResponseSender
) {

    @PostConstruct
    fun onCreate() = bot
        .setUpdatesListener { updates ->
            runBlocking { onMessageBatch(updates) }
            UpdatesListener.CONFIRMED_UPDATES_ALL
        }

    private suspend fun onMessageBatch(batch: List<Update>) {
        batch
            .forEach { update ->
                if (null == update.message() && null == update.callbackQuery()) {
                    logger.debug { "Skipping update ${update.updateId()} with neither message nor callback query payload" }
                    return@forEach
                }

                if (update.isBotAuthored()) {
                    logger.debug { "Skipping update ${update.updateId()} authored by a bot" }
                    return@forEach
                }

                if (null == update.fetchAuthor()) {
                    logger.debug { "Skipping update ${update.updateId()} with no human author" }
                    return@forEach
                }

                update
                    .also { logger.trace { "Received update $it. Processing" } }
                    .let { onMessage(it) }
            }
    }

    private suspend fun onMessage(update: Update) = try {
        update.callbackQuery()?.id()?.let { responseSender.answerCallbackQuery(it) }

        if (configurationProperties.deduplicateMessages) {
            messageReferenceService
                .fetchMessage(update.fetchUniqueIdentifier())
                ?.let {
                    if (it.status == MessageStatus.PROCESSED) {
                        logger.debug { "Got same message twice, message id: ${it.id}, skipping" }
                        return Either.Right(listOf(EventProcessingResult.SKIPPED))
                    }
                }
        }

        val user = userService.fetchOrCreateUser(
            userId = update.fetchUserId(),
            language = update.fetchLanguage()
        )

        logger.debug { "Processing incoming message ${update.updateId()} for user ${user.id}" }

        val incomingMessageEvent = ButtonPressedEvent(update, user)

        either { eventSender.sendEvent(incomingMessageEvent).bindAll() }
            .onRight {
                it
                    .processedByNothing()
                    .ifTrue {
                        runBlocking { unprocessedIncomingEventService.handle(incomingMessageEvent) }
                            .also {
                                logger.info {
                                    val text = incomingMessageEvent.update.message()?.text()
                                        ?: incomingMessageEvent.update.callbackQuery()?.data()
                                    "Unable to find acceptable listener for message: $text. Sending default one response instead"
                                }
                            }
                    }
            }
            .also {
                userMessageReportService
                    .createReportEntry(user.id, update.message()?.text() ?: update.callbackQuery()?.data())
                    .also { logger.debug { "Raw user message has been logged: ${it.text}" } }
            }
            .also { messageReferenceService.markAsProcessed(update.fetchUniqueIdentifier()) }
    } catch (ex: Exception) {
        logger.error { "Unable process incoming message. See Details: $ex" }
    }

    private fun List<EventProcessingResult>.processedByNothing() =
        this.all { result -> result == EventProcessingResult.SKIPPED }

    companion object {
        private val logger = KotlinLogging.logger { }
    }
}

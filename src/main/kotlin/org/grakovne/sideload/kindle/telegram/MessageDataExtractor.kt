package org.grakovne.sideload.kindle.telegram

import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.model.User
import mu.KotlinLogging
import java.util.UUID

/**
 * The chat the answer to this update belongs in, or null when the update carries none.
 *
 * Not the same thing as [fetchUserId]: in a group chat the answer goes to the group, while the human
 * it is about is its sender. The two coincide only in a private chat.
 *
 * Nullable because a callback query's originating message is optional — it is absent once the message
 * is too old — so callers must have a fallback rather than assume a chat exists.
 */
fun Update.fetchChatId(): String? {
    if (null != this.message()?.chat()?.id()) {
        return this.message().chat().id().toString()
    }

    if (null != this.callbackQuery()?.message()?.chat()?.id()) {
        return this.callbackQuery().message().chat().id().toString()
    }

    return null
}

/**
 * The chat to answer in, falling back to the sender's private chat when the update does not carry one.
 */
fun Update.fetchReplyChatId(): String = fetchChatId() ?: fetchUserId()

/**
 * The human behind the update, or null when the update has none — a channel post is authored by the
 * channel itself, so it carries no sender.
 */
fun Update.fetchAuthor(): User? = message()?.from() ?: callbackQuery()?.from()

/**
 * The human behind the update — the account identity: preferences, shelf, quotas.
 *
 * Deliberately the sender and not [fetchChatId]: a shared chat holds several humans, and keying
 * their books and daily limits off the group would merge them into a single account.
 */
fun Update.fetchUserId(): String = fetchAuthor()?.id()?.toString()
    ?: throw IllegalArgumentException("Unable to extract user identifier from $this")

/**
 * Telegram message ids are unique per chat, not globally, so a group chat and a private chat can
 * both produce message `42`. Deduplicating on the message id alone silently drops the second one.
 */
fun Update.fetchUniqueIdentifier(): String {
    val chatId = this.fetchChatId()
    if (null != this.message() && null != chatId) {
        return "$chatId:${this.message().messageId()}"
    }

    if (null != this.callbackQuery()?.id()) {
        return this.callbackQuery().id()
    }

    logger.error { "Unable to extract unique message identifier from $this" }
    return UUID.randomUUID().toString()
}

fun Update.fetchLanguage(): String {
    if (null != this.message()) {
        return this.message().from()?.languageCode() ?: "en"
    }

    if (null != this.callbackQuery()) {
        return this.callbackQuery().from().languageCode() ?: "en"
    }

    return "en"
}

private val logger = KotlinLogging.logger { }

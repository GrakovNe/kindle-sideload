package org.grakovne.sideload.kindle.telegram

import com.pengrad.telegrambot.model.Update

/**
 * Whether the account talking to us in this update is a bot.
 *
 * Telegram does not deliver one bot's messages to another bot, so a second bot in the chat is
 * invisible to us by construction. Anything that still reaches us with a bot author came from a path
 * the API does not document consistently, and reacting to it is how two admin bots end up answering
 * each other forever — the caller drops such an update instead.
 *
 * Keyed on the sender of *this* update, never on [com.pengrad.telegrambot.model.Message.forwardOrigin]:
 * when a human forwards a bot's file, the update belongs to the human, and that is precisely the
 * flow a second bot's output reaches us through.
 */
fun Update.isBotAuthored(): Boolean =
    message()?.from()?.isBot() == true ||
        callbackQuery()?.from()?.isBot() == true

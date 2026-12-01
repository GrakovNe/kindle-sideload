package org.grakovne.sideload.kindle.telegram

import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.model.User
import com.pengrad.telegrambot.model.message.origin.MessageOriginUser
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IncomingMessageAuthorTest {

    private val update = mock<Update>()
    private val message = mock<Message>()
    private val callbackQuery = mock<CallbackQuery>()

    private fun messageFrom(isBot: Boolean) {
        val sender = mock<User>()
        whenever(sender.isBot()).thenReturn(isBot)
        whenever(message.from()).thenReturn(sender)
        whenever(update.message()).thenReturn(message)
        whenever(update.callbackQuery()).thenReturn(null)
    }

    private fun callbackFrom(isBot: Boolean) {
        val sender = mock<User>()
        whenever(sender.isBot()).thenReturn(isBot)
        whenever(callbackQuery.from()).thenReturn(sender)
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
    }

    @Test
    fun `treats a human message as not bot authored`() {
        messageFrom(isBot = false)

        assertFalse(update.isBotAuthored())
    }

    @Test
    fun `treats a bot message as bot authored`() {
        messageFrom(isBot = true)

        assertTrue(update.isBotAuthored())
    }

    @Test
    fun `treats a bot callback query as bot authored`() {
        callbackFrom(isBot = true)

        assertTrue(update.isBotAuthored())
    }

    @Test
    fun `does not treat a message without a sender as bot authored`() {
        whenever(update.message()).thenReturn(message)
        whenever(update.callbackQuery()).thenReturn(null)
        whenever(message.from()).thenReturn(null)

        assertFalse(update.isBotAuthored())
    }

    @Test
    fun `keeps a human forwarded bot file processable`() {
        val botAuthor = mock<User>()
        whenever(botAuthor.isBot()).thenReturn(true)
        val origin = mock<MessageOriginUser>()
        whenever(origin.senderUser()).thenReturn(botAuthor)

        val humanAuthor = mock<User>()
        whenever(humanAuthor.isBot()).thenReturn(false)

        whenever(message.from()).thenReturn(humanAuthor)
        whenever(message.forwardOrigin()).thenReturn(origin)
        whenever(update.message()).thenReturn(message)
        whenever(update.callbackQuery()).thenReturn(null)

        assertFalse(
            update.isBotAuthored(),
            "a human forwarding another bot's file is the only way that bot's books reach us"
        )
    }
}

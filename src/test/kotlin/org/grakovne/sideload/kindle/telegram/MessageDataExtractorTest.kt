package org.grakovne.sideload.kindle.telegram

import com.pengrad.telegrambot.model.CallbackQuery
import com.pengrad.telegrambot.model.Chat
import com.pengrad.telegrambot.model.Message
import com.pengrad.telegrambot.model.Update
import com.pengrad.telegrambot.model.User
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MessageDataExtractorTest {

    private val update = mock<Update>()
    private val message = mock<Message>()
    private val callbackQuery = mock<CallbackQuery>()
    private val callbackMessage = mock<Message>()
    private val chat = mock<Chat>()
    private val from = mock<User>()
    private val callbackFrom = mock<User>()

    private fun stubMessage(id: Long, messageId: Int = 1) {
        whenever(from.id()).thenReturn(id)
        whenever(message.from()).thenReturn(from)
        whenever(message.messageId()).thenReturn(messageId)
        whenever(message.chat()).thenReturn(chat)
    }

    private fun stubCallbackQuery() {
        whenever(callbackFrom.id()).thenReturn(44L)
        whenever(callbackQuery.from()).thenReturn(callbackFrom)
        whenever(callbackMessage.chat()).thenReturn(chat)
        whenever(callbackQuery.message()).thenReturn(callbackMessage)
    }

    @Test
    fun `fetches the unique identifier from the chat and the message id`() {
        stubMessage(id = 11, messageId = 42)
        whenever(update.message()).thenReturn(message)
        whenever(chat.id()).thenReturn(-100777L)

        assertEquals("-100777:42", update.fetchUniqueIdentifier())
    }

    @Test
    fun `separates same message ids coming from different chats`() {
        stubMessage(id = 11, messageId = 42)
        whenever(update.message()).thenReturn(message)
        whenever(chat.id()).thenReturn(-1001L)
        val fromGroup = update.fetchUniqueIdentifier()

        whenever(chat.id()).thenReturn(-2002L)
        val fromAnotherGroup = update.fetchUniqueIdentifier()

        assertTrue(fromGroup != fromAnotherGroup, "message id alone is not unique across chats")
    }

    @Test
    fun `fetches the unique identifier from the callback query id`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.id()).thenReturn("callback-7")

        assertEquals("callback-7", update.fetchUniqueIdentifier())
    }

    @Test
    fun `falls back to a random uuid when the callback query has no id`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackQuery.id()).thenReturn(null)

        val id = update.fetchUniqueIdentifier()

        assertTrue(id.matches(Regex("[0-9a-f-]{36}")), "expected a uuid, got $id")
    }

    @Test
    fun `falls back to a random uuid when there is no message and no callback`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(null)

        val id = update.fetchUniqueIdentifier()

        assertTrue(id.matches(Regex("[0-9a-f-]{36}")), "expected a uuid, got $id")
    }

    @Test
    fun `fetches the chat id from the message chat`() {
        stubMessage(id = 11)
        whenever(update.message()).thenReturn(message)
        whenever(chat.id()).thenReturn(-10045L)

        assertEquals("-10045", update.fetchChatId())
    }

    @Test
    fun `fetches the chat id from the callback query message chat`() {
        stubCallbackQuery()
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(chat.id()).thenReturn(-10099L)

        assertEquals("-10099", update.fetchChatId())
    }

    @Test
    fun `returns no chat id when the update carries none`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(null)

        assertEquals(null, update.fetchChatId())
    }

    @Test
    fun `falls back to the sender private chat when the callback has no originating message`() {
        val sender = mock<User>()
        whenever(sender.id()).thenReturn(44L)
        whenever(callbackQuery.from()).thenReturn(sender)

        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)

        assertEquals("44", update.fetchReplyChatId())
    }

    @Test
    fun `falls back to a random identifier for a message with no chat`() {
        val orphan = mock<Message>()
        whenever(orphan.messageId()).thenReturn(42)
        whenever(update.message()).thenReturn(orphan)
        whenever(update.callbackQuery()).thenReturn(null)

        val id = update.fetchUniqueIdentifier()

        assertTrue(id.matches(Regex("[0-9a-f-]{36}")), "must stay total, got $id")
    }

    @Test
    fun `fetches the user id from the message sender, not the chat`() {
        stubMessage(id = 22)
        whenever(update.message()).thenReturn(message)
        whenever(chat.id()).thenReturn(-10045L)

        assertEquals("22", update.fetchUserId())
    }

    @Test
    fun `fetches the user id from the callback query sender`() {
        stubCallbackQuery()
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)

        assertEquals("44", update.fetchUserId())
    }

    @Test
    fun `keeps the sender and the chat distinct in a group chat`() {
        stubMessage(id = 777)
        whenever(update.message()).thenReturn(message)
        whenever(chat.id()).thenReturn(-10045L)

        assertEquals("777", update.fetchUserId())
        assertEquals("-10045", update.fetchChatId())
    }

    @Test
    fun `throws when the user id cannot be extracted`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(null)

        assertFailsWith<IllegalArgumentException> { update.fetchUserId() }
    }

    @Test
    fun `fetches the language from the message sender`() {
        stubMessage(id = 11)
        whenever(update.message()).thenReturn(message)
        whenever(from.languageCode()).thenReturn("ru")

        assertEquals("ru", update.fetchLanguage())
    }

    @Test
    fun `defaults to english when the message sender has no language`() {
        stubMessage(id = 11)
        whenever(update.message()).thenReturn(message)
        whenever(from.languageCode()).thenReturn(null)

        assertEquals("en", update.fetchLanguage())
    }

    @Test
    fun `fetches the language from the callback query sender`() {
        stubCallbackQuery()
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(callbackQuery)
        whenever(callbackFrom.languageCode()).thenReturn("ru")

        assertEquals("ru", update.fetchLanguage())
    }

    @Test
    fun `defaults to english when there is no message and no callback`() {
        whenever(update.message()).thenReturn(null)
        whenever(update.callbackQuery()).thenReturn(null)

        assertEquals("en", update.fetchLanguage())
    }
}

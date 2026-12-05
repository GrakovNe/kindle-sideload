package org.grakovne.sideload.kindle.stk.email.delivery.imap

import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.Store
import jakarta.mail.UIDFolder
import org.grakovne.sideload.kindle.stk.email.delivery.configuration.DeliveryMonitorProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class ImapMailboxReaderTest {

    private val properties = DeliveryMonitorProperties()
    private val store: Store = mock()

    // The production code opens the folder through its Folder side and casts it to UIDFolder;
    // the mock has to implement both sides of that cast.
    private val folder: Folder = mock(arrayOf(UIDFolder::class))
    private val uidFolder: UIDFolder get() = folder as UIDFolder
    private val reader = object : ImapMailboxReader(properties) {
        override fun connect(): Store = store
    }

    // Where the scan starts

    @Test
    fun `continues above the stored position`() {
        val baseline = ScanBaseline(uidValidity = 7L, lastProcessedUid = 100L)

        assertEquals(100L, ImapMailboxReader.startUid(baseline, uidValidity = 7L, uidNext = 150L, backfillHistory = false))
    }

    @Test
    fun `discards a baseline from another uid epoch`() {
        val baseline = ScanBaseline(uidValidity = 7L, lastProcessedUid = 100L)

        // recreated folder: start over at the newest message, not at the stale uid
        assertEquals(149L, ImapMailboxReader.startUid(baseline, uidValidity = 8L, uidNext = 150L, backfillHistory = false))
    }

    @Test
    fun `first scan starts past the newest message`() {
        assertEquals(149L, ImapMailboxReader.startUid(null, uidValidity = 7L, uidNext = 150L, backfillHistory = false))
    }

    @Test
    fun `backfill starts at the first message`() {
        assertEquals(0L, ImapMailboxReader.startUid(null, uidValidity = 7L, uidNext = 150L, backfillHistory = true))
    }

    @Test
    fun `backfill of an empty mailbox starts at zero`() {
        assertEquals(0L, ImapMailboxReader.startUid(null, uidValidity = 7L, uidNext = 1L, backfillHistory = false))
    }

    // How each message failure is treated

    @Test
    fun `handles every readable message and reports the highest uid`() {
        val handled = mutableListOf<Long>()

        val last = ImapMailboxReader.drain(
            read = listOf(11L to message(11), 12L to message(12)).asSequence(),
            lastProcessed = 10L,
            handler = { handled += it.uid },
        )

        assertEquals(listOf(11L, 12L), handled)
        assertEquals(12L, last)
    }

    @Test
    fun `skips an undecodable message and still moves past it`() {
        val handled = mutableListOf<Long>()

        val last = ImapMailboxReader.drain(
            read = listOf(11L to null, 12L to message(12)).asSequence(),
            lastProcessed = 10L,
            handler = { handled += it.uid },
        )

        // the poison message must not block the later bounce, nor the baseline
        assertEquals(listOf(12L), handled)
        assertEquals(12L, last)
    }

    @Test
    fun `a poison message at the head does not stall the scan`() {
        val handled = mutableListOf<Long>()

        val last = ImapMailboxReader.drain(
            read = listOf(11L to null, 12L to message(12), 13L to message(13)).asSequence(),
            lastProcessed = 10L,
            handler = { handled += it.uid },
        )

        assertEquals(listOf(12L, 13L), handled)
        assertEquals(13L, last)
    }

    @Test
    fun `a handler failure propagates so the baseline is not advanced`() {
        assertThrows(RuntimeException::class.java) {
            ImapMailboxReader.drain(
                read = listOf(11L to message(11), 12L to message(12)).asSequence(),
                lastProcessed = 10L,
                handler = { throw RuntimeException("database exploded") },
            )
        }
    }

    @Test
    fun `stops reading messages after a handler failure`() {
        var readCount = 0
        assertThrows(RuntimeException::class.java) {
            ImapMailboxReader.drain(
                read = sequence {
                    readCount++
                    yield(11L to message(11))
                    readCount++
                    yield(12L to message(12))
                },
                lastProcessed = 10L,
                handler = { throw RuntimeException("database exploded") },
            )
        }

        assertEquals(1, readCount)
    }

    @Test
    fun `ignores messages at or below the stored position`() {
        val handled = mutableListOf<Long>()

        val last = ImapMailboxReader.drain(
            read = listOf(10L to message(10), 11L to message(11)).asSequence(),
            lastProcessed = 10L,
            handler = { handled += it.uid },
        )

        assertEquals(listOf(11L), handled)
        assertEquals(11L, last)
    }

    @Test
    fun `reports the stored position when there is nothing new`() {
        val last = ImapMailboxReader.drain(read = emptySequence(), lastProcessed = 42L, handler = { })

        assertEquals(42L, last)
    }

    private fun message(uid: Long) = RawEmailMessage(
        folder = "INBOX",
        uid = uid,
        subject = "Undelivered Mail Returned to Sender",
        body = "Status: 5.7.1",
    )

    // The scan over a mocked IMAP connection

    @Test
    fun `scans the messages above the baseline and reports the new position`() {
        val first = imapMessage(uid = 101L, subject = "First bounce", body = "Status: 5.1.0")
        val second = imapMessage(uid = 102L, subject = "Second bounce", body = "Status: 5.7.1")
        stubFolder(uidValidity = 7L, uidNext = 150L, from = 101L, messages = arrayOf(first, second))
        whenever(uidFolder.getUID(first)).thenReturn(101L)
        whenever(uidFolder.getUID(second)).thenReturn(102L)

        val handled = mutableListOf<RawEmailMessage>()
        val result = reader.scan(ScanBaseline(uidValidity = 7L, lastProcessedUid = 100L)) { handled += it }

        assertEquals(ScanResult(folder = "INBOX", uidValidity = 7L, lastHandledUid = 102L), result)
        assertEquals(listOf(101L, 102L), handled.map { it.uid })
        assertEquals("First bounce", handled.first().subject)
        assertEquals("Status: 5.1.0", handled.first().body)
        verify(folder).open(Folder.READ_ONLY)
        verify(folder).close(false)
        verify(store).close()
    }

    @Test
    fun `reports the stored position when there is nothing above the baseline`() {
        stubFolder(uidValidity = 7L, uidNext = 150L, from = 150L, messages = emptyArray())

        val handled = mutableListOf<RawEmailMessage>()
        val result = reader.scan(ScanBaseline(uidValidity = 7L, lastProcessedUid = 149L)) { handled += it }

        assertEquals(ScanResult(folder = "INBOX", uidValidity = 7L, lastHandledUid = 149L), result)
        assertTrue(handled.isEmpty())
    }

    @Test
    fun `skips a message it cannot decode and still advances past it`() {
        val broken: Message = mock()
        val brokenFolder: Folder = mock()
        whenever(brokenFolder.fullName).thenReturn("INBOX")
        whenever(broken.folder).thenReturn(brokenFolder)
        whenever(broken.subject).thenThrow(MessagingException("unreadable message"))
        stubFolder(uidValidity = 7L, uidNext = 150L, from = 101L, messages = arrayOf(broken))
        whenever(uidFolder.getUID(broken)).thenReturn(101L)

        val handled = mutableListOf<RawEmailMessage>()
        val result = reader.scan(ScanBaseline(uidValidity = 7L, lastProcessedUid = 100L)) { handled += it }

        assertTrue(handled.isEmpty())
        assertEquals(101L, result.lastHandledUid)
    }

    @Test
    fun `a handler failure stops the scan but still closes the folder and the store`() {
        val first = imapMessage(uid = 101L, subject = "First bounce", body = "Status: 5.1.0")
        val second = imapMessage(uid = 102L, subject = "Second bounce", body = "Status: 5.7.1")
        stubFolder(uidValidity = 7L, uidNext = 150L, from = 101L, messages = arrayOf(first, second))
        whenever(uidFolder.getUID(first)).thenReturn(101L)
        whenever(uidFolder.getUID(second)).thenReturn(102L)

        assertThrows(RuntimeException::class.java) {
            reader.scan(ScanBaseline(uidValidity = 7L, lastProcessedUid = 100L)) {
                throw RuntimeException("database exploded")
            }
        }

        verify(folder).close(false)
        verify(store).close()
        verify(uidFolder, never()).getUID(second)
    }

    private fun stubFolder(uidValidity: Long, uidNext: Long, from: Long, messages: Array<Message>) {
        whenever(uidFolder.uidValidity).thenReturn(uidValidity)
        whenever(uidFolder.uidNext).thenReturn(uidNext)
        whenever(folder.fullName).thenReturn("INBOX")
        whenever(store.getFolder("INBOX")).thenReturn(folder)
        whenever(uidFolder.getMessagesByUID(from, UIDFolder.MAXUID)).thenReturn(messages)
    }

    private fun imapMessage(uid: Long, subject: String, body: String): Message {
        val message: Message = mock()
        val messageFolder: Folder = mock()
        whenever(messageFolder.fullName).thenReturn("INBOX")
        whenever(message.folder).thenReturn(messageFolder)
        whenever(message.subject).thenReturn(subject)
        whenever(message.isMimeType("text/plain")).thenReturn(true)
        whenever(message.content).thenReturn(body)
        return message
    }
}

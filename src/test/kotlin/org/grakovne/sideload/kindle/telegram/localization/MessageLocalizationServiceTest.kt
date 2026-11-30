package org.grakovne.sideload.kindle.telegram.localization

import org.grakovne.sideload.kindle.common.navigation.domain.Message
import org.grakovne.sideload.kindle.telegram.domain.FileUploadFailedReason
import org.grakovne.sideload.kindle.telegram.handlers.screens.main.MainScreenRequestedMessage
import org.grakovne.sideload.kindle.telegram.localization.adverisement.AdvertisingService
import org.grakovne.sideload.kindle.telegram.navigation.FileConvertarionSuccessAutomaticStkMessage
import org.grakovne.sideload.kindle.telegram.navigation.FileConvertarionSuccessMessage
import org.grakovne.sideload.kindle.telegram.navigation.FileUploadFailedMessage
import org.grakovne.sideload.kindle.telegram.navigation.StkLimitExhaustedMessage
import org.grakovne.sideload.kindle.telegram.navigation.UserConfigurationRequestedMessage
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MessageLocalizationServiceTest {

    private val advertisingService: AdvertisingService = mock()
    private val sut = MessageLocalizationService(
        kotlinMapper(),
        EnumLocalizationService(kotlinMapper()),
        advertisingService
    )

    @BeforeEach
    fun setUp() {
        // All of the fixtures below use the default (disabled) advertising template,
        // so the real service would append nothing; mirror that instead of Mockito's null.
        whenever(advertisingService.provideContent(any(), any())).thenReturn("")
    }

    @Test
    fun `localizes the parameterless message from the english resource`() {
        val result = sut.localize(UserConfigurationRequestedMessage, "en")

        assertTrue(result.isRight())
        val prepared = result.getOrNull()!!
        assertEquals(
            "Upload a ZIP archive with extended configuration files\n\n" +
                "If you're unsure about the configuration or where to find an example, " +
                "a detailed description can be found in the advanced settings",
            prepared.text
        )
        assertTrue(prepared.enablePreview)
    }

    @Test
    fun `localizes the parameterless message from the russian resource`() {
        val result = sut.localize(UserConfigurationRequestedMessage, "ru")

        assertTrue(result.isRight())
        assertEquals(
            "Загрузите ZIP архив с файлами расширенной конфигурации\n\n" +
                "Если ты не знаешь, что такое конфигурация и где взять пример, " +
                "найти подробное описание можно в расширенных настройках",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `substitutes the enum value into the template`() {
        val result = sut.localize(FileUploadFailedMessage(FileUploadFailedReason.FILE_IS_TOO_LARGE), "en")

        assertTrue(result.isRight())
        assertEquals("Sorry, but your file must be below 20MB", result.getOrNull()!!.text)
    }

    @Test
    fun `substitutes the message field into the template`() {
        val result = sut.localize(FileConvertarionSuccessMessage(bookShelfUrl = "https://shelf.example.com/abcde"), "ru")

        assertTrue(result.isRight())
        assertEquals(
            "Конвертация прошла успешно\n\n" +
                "Файлы можно отправить их на настроенный E-Mail в течение 24 часов\n\n" +
                "Чтобы скачать файлы напрямую, в браузере Kindle перейдите по адресу " +
                "<a href=\"https://shelf.example.com/abcde\">https://shelf.example.com/abcde</a>",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `keeps the shelf link when the user language is unknown`() {
        // a null language resolves to locale/messages.json (no language suffix), not to the
        // classpath default, so that file must carry the ${bookShelfUrl} placeholder too
        val result = sut.localize(FileConvertarionSuccessMessage(bookShelfUrl = "https://shelf.example.com/abcde"), null)

        assertTrue(result.isRight())
        assertTrue(
            result.getOrNull()!!.text.contains("https://shelf.example.com/abcde"),
            "The shelf link was dropped for a user without a language: ${result.getOrNull()!!.text}"
        )
    }

    @Test
    fun `substitutes the shelf link into the english template`() {
        val result = sut.localize(FileConvertarionSuccessMessage(bookShelfUrl = "https://shelf.example.com/abcde"), "en")

        assertTrue(result.isRight())
        assertEquals(
            "Conversion was successful\n\n" +
                "Files can be sent to the configured E-Mail within 24 hours\n\n" +
                "To download files directly, go to the following address in the Kindle browser: " +
                "<a href=\"https://shelf.example.com/abcde\">https://shelf.example.com/abcde</a>",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `substitutes the shelf link into the automatic stk russian template`() {
        val result = sut.localize(
            FileConvertarionSuccessAutomaticStkMessage(result = "log", bookShelfUrl = "https://shelf.example.com/abcde"),
            "ru"
        )

        assertTrue(result.isRight())
        assertEquals(
            "Конвертация прошла успешно\n\n" +
                "Через несколько секунд отправим файл на указанный в настройках E-Mail\n\n" +
                "Чтобы скачать файлы напрямую, в браузере Kindle перейдите по адресу " +
                "<a href=\"https://shelf.example.com/abcde\">https://shelf.example.com/abcde</a>",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `substitutes the shelf link into the automatic stk english template`() {
        val result = sut.localize(
            FileConvertarionSuccessAutomaticStkMessage(result = "log", bookShelfUrl = "https://shelf.example.com/abcde"),
            "en"
        )

        assertTrue(result.isRight())
        assertTrue(
            result.getOrNull()!!.text.contains("<a href=\"https://shelf.example.com/abcde\">https://shelf.example.com/abcde</a>"),
            "The shelf link was dropped from the english automatic sending message: ${result.getOrNull()!!.text}"
        )
    }

    @Test
    fun `keeps the automatic stk shelf link when the user language is unknown`() {
        val result = sut.localize(
            FileConvertarionSuccessAutomaticStkMessage(result = "log", bookShelfUrl = "https://shelf.example.com/abcde"),
            null
        )

        assertTrue(result.isRight())
        assertTrue(
            result.getOrNull()!!.text.contains("https://shelf.example.com/abcde"),
            "The shelf link was dropped for a user without a language: ${result.getOrNull()!!.text}"
        )
    }

    @Test
    fun `substitutes the allowance and the reset time into the russian limit template`() {
        val result = sut.localize(StkLimitExhaustedMessage(limit = 50, resetAt = "00:00 UTC"), "ru")

        assertTrue(result.isRight())
        assertEquals(
            "Сегодня уже отправлено 50 книг — это дневной лимит. Отправка снова станет доступна 00:00 UTC.",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `substitutes the allowance and the reset time into the english limit template`() {
        val result = sut.localize(StkLimitExhaustedMessage(limit = 50, resetAt = "00:00 UTC"), "en")

        assertTrue(result.isRight())
        assertEquals(
            "You've sent 50 books today, which is the daily limit. Sending will be available again 00:00 UTC.",
            result.getOrNull()!!.text
        )
    }

    @Test
    fun `keeps the limit message for a user without a language`() {
        val result = sut.localize(StkLimitExhaustedMessage(limit = 50, resetAt = "00:00 UTC"), null)

        assertTrue(result.isRight())
        assertTrue(
            result.getOrNull()!!.text.contains("00:00 UTC"),
            "The reset time was dropped for a user without a language: ${result.getOrNull()!!.text}"
        )
    }

    @Test
    fun `localizes the message with fields from the english resource`() {
        val result = sut.localize(MainScreenRequestedMessage, "en")

        assertTrue(result.isRight())
        assertTrue(result.getOrNull()!!.text.isNotBlank())
    }

    @Test
    fun `reports the template error when there is no template for the message`() {
        val result = sut.localize(UnlocalizedTestMessage(), "en")

        assertTrue(result.isLeft())
        assertEquals(LocalizationError.TEMPLATE_NOT_FOUND, result.swap().getOrNull())
    }

    private class UnlocalizedTestMessage : Message
}

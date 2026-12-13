package org.grakovne.sideload.kindle.converter.validation

import arrow.core.Either
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ConvertationFileValidationRulesTest {

    private val rule = ConvertationFileValidationRules().`shall be a supported type`()

    @Test
    fun `accepts the supported file types`() {
        assertEquals(Either.Right(Unit), rule.apply(File("book.fb2")))
        assertEquals(Either.Right(Unit), rule.apply(File("configuration.zip")))
    }

    @Test
    fun `accepts the supported file types regardless of case`() {
        assertEquals(Either.Right(Unit), rule.apply(File("BOOK.FB2")))
        assertEquals(Either.Right(Unit), rule.apply(File("CONFIGURATION.ZIP")))
    }

    @Test
    fun `rejects an unsupported file type`() {
        val result = rule.apply(File("book.epub"))

        assertTrue(result.isLeft())
        assertEquals(
            ConvertationFileValidationError.FILE_IS_NOT_SUPPORTED_TYPE,
            result.fold(ifLeft = { it.code }, ifRight = { error("expected a rejected file") })
        )
    }
}

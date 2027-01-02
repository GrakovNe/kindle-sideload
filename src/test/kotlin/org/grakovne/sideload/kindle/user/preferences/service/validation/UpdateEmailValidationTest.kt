package org.grakovne.sideload.kindle.user.preferences.service.validation

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateEmailValidationTest {

    private val rules = UpdateEmailValidationRules()
    private val sut = UpdateEmailValidationService(
        listOf(rules.`shall be valid email`(), rules.`shall be a kindle e-mail`())
    )

    @Test
    fun `accepts a kindle e-mail address`() {
        val result = sut.validate("user@kindle.com")

        assertTrue(result.isRight())
    }

    @Test
    fun `accepts a free kindle sub-domain address`() {
        val result = sut.validate("user@free.kindle.com")

        assertTrue(result.isRight())
    }

    @Test
    fun `accepts a kindle address in upper case`() {
        val result = sut.validate("USER@KINDLE.COM")

        assertTrue(result.isRight())
    }

    @Test
    fun `rejects a well-formed non-kindle e-mail`() {
        val result = sut.validate("user@gmail.com")

        assertTrue(result.isLeft())
        assertEquals(UpdateEmailValidationError.NOT_KINDLE_EMAIL, result.swap().getOrNull()!!.code)
    }

    @Test
    fun `rejects a misspelled kindle domain`() {
        val result = sut.validate("user@kindl.com")

        assertTrue(result.isLeft())
        assertEquals(UpdateEmailValidationError.NOT_KINDLE_EMAIL, result.swap().getOrNull()!!.code)
    }

    @Test
    fun `rejects a value without an at sign`() {
        val result = sut.validate("user-example-com")

        assertTrue(result.isLeft())
        assertEquals(UpdateEmailValidationError.NOT_VALID_EMAIL, result.swap().getOrNull()!!.code)
    }

    @Test
    fun `rejects a value without a domain`() {
        val result = sut.validate("user@")

        assertTrue(result.isLeft())
        assertEquals(UpdateEmailValidationError.NOT_VALID_EMAIL, result.swap().getOrNull()!!.code)
    }

    @Test
    fun `rejects an empty value`() {
        val result = sut.validate("")

        assertTrue(result.isLeft())
        assertEquals(UpdateEmailValidationError.NOT_VALID_EMAIL, result.swap().getOrNull()!!.code)
    }
}

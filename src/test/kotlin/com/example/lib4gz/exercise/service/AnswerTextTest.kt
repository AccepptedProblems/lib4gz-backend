package com.example.lib4gz.exercise.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnswerTextTest {

    @Test
    fun `null, empty and white space are blank, a letter is not`() {
        for (text in listOf(null, "", " ", "\t", "\n", "\u00A0")) assertTrue(AnswerText.isBlank(text))
        assertFalse(AnswerText.isBlank("a"))
    }

    /** SQL trims [AnswerText.WHITE_SPACE] while Kotlin asks `isWhitespace`: they must name the same characters. */
    @Test
    fun `the SQL white space is exactly what Kotlin takes for white space, each character once`() {
        val kotlin = (Char.MIN_VALUE..Char.MAX_VALUE).filter { it.isWhitespace() }

        assertEquals(kotlin, AnswerText.WHITE_SPACE.toList().sorted())
    }
}

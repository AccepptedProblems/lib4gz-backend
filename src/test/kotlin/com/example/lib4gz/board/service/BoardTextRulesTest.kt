package com.example.lib4gz.board.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.courses.service.EnrollmentService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class BoardTextRulesTest {

    private val enrollment = mock(EnrollmentService::class.java).also {
        `when`(it.isEnrolledInCourse(anyString(), anyString())).thenAnswer { call -> !call.getArgument<String>(1).startsWith("usr_out") }
    }
    private val rules = BoardTextRules(enrollment)

    private fun refusal(text: String) =
        assertThrows(BadRequestException::class.java) { rules.checkComment(text, "crs_1") }.message

    private fun tags(n: Int) = (1..n).joinToString(" ") { "<@usr_$it>" }

    @Test
    fun `a length counts as the web app counts it`() {
        rules.checkComment("a".repeat(600), "crs_1")
        rules.checkNote("a".repeat(2000), "crs_1")
        assertEquals("A comment is at most 600 characters.", refusal("a".repeat(601)))
        assertEquals(
            "A note is at most 2,000 characters.",
            assertThrows(BadRequestException::class.java) { rules.checkNote("a".repeat(2001), "crs_1") }.message
        )
        rules.checkComment("😀".repeat(300), "crs_1")
        refusal("😀".repeat(300) + "a")
        // Spaces around it count: the text is stored as typed.
        refusal("a".repeat(600) + " ")
    }

    @Test
    fun `a text with nothing to see is blank`() {
        listOf("", " ", "\n\t ", "\u00a0", "\ufeff", "\u200b\u200d", "\u0000").forEach { assertEquals("Write something first.", refusal(it)) }
        rules.checkComment("👩‍👩‍👧", "crs_1")
    }

    @Test
    fun `a NUL and half an emoji are refused`() {
        listOf("a\u0000", "\ud83d", "a\ud83d b", "\ude00a", "\ude00\ud83d", "😀\ud83d").forEach {
            assertEquals("This text holds a character that cannot be saved. Remove it and try again.", refusal(it))
        }
    }

    @Test
    fun `every person tagged must be in the course, ten at most`() {
        rules.checkComment(tags(10) + " <@usr_1>", "crs_1")
        assertEquals("You can tag at most 10 people in one text.", refusal(tags(11)))
        listOf("<@usr_1> <@usr_out>", "`<@usr_out>`", "<@usr_out__proto__>", "<@usr_<@usr_out>").forEach {
            assertEquals("Someone you tagged is not in this course. Remove that tag and try again.", refusal(it))
        }
        // No tags to the web app either.
        listOf("<@usr_>", "<@usr_out", "<@usr_out x>", "<@usr_out\u00a0x>", "@usr_out", "<@out>").forEach { rules.checkComment(it, "crs_1") }
    }

    @Test
    fun `an edit asks about new tags only, and still caps them all`() {
        rules.checkComment("<@usr_out> <@usr_1> new", "crs_1", old = "<@usr_out>")
        rules.checkNote("<@usr_out> new", "crs_1", old = "<@usr_out>")
        assertThrows(BadRequestException::class.java) { rules.checkComment("<@usr_out> <@usr_out2>", "crs_1", old = "<@usr_out>") }
        assertThrows(BadRequestException::class.java) { rules.checkComment(tags(10) + " <@usr_out>", "crs_1", old = "<@usr_out>") }
    }

    @Test
    fun `an excerpt is the first 80 characters and cuts no tag or emoji in half`() {
        assertEquals("a".repeat(80), BoardText.excerpt("a".repeat(80)))
        assertEquals("a".repeat(80), BoardText.excerpt("a".repeat(81)))
        assertEquals("a".repeat(79), BoardText.excerpt("a".repeat(79) + "😀"))
        assertEquals("a".repeat(78) + "😀", BoardText.excerpt("a".repeat(78) + "😀b"))
        assertEquals("a".repeat(70), BoardText.excerpt("a".repeat(70) + "<@usr_12345>"))
        assertEquals("a".repeat(79), BoardText.excerpt("a".repeat(79) + "<@usr_1>"))
        assertEquals("a".repeat(72) + "<@usr_1>", BoardText.excerpt("a".repeat(72) + "<@usr_1>b"))
        assertEquals("a".repeat(80), BoardText.excerpt("a".repeat(80) + "<@usr_1>"))
    }
}

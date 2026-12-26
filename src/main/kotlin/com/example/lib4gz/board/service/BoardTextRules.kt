package com.example.lib4gz.board.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.courses.service.EnrollmentService
import org.springframework.stereotype.Component

/** What a text of the board holds beside its words. The text stays markdown as typed: nothing here changes it. */
object BoardText {

    /** `<@usr_…>`, matched as the web app matches it. The id is opaque. */
    private val MENTION = Regex("(?U)<@(usr_[^\\s<>]+)>")

    private const val EXCERPT_LENGTH = 80

    /** Whom the text tags, each once, in the order of the text. */
    fun mentionedIds(text: String): Set<String> = MENTION.findAll(text).map { it.groupValues[1] }.toSet()

    /** The first 80 characters, less at the end what would be half a tag or half a surrogate pair. */
    fun excerpt(text: String): String {
        if (text.length <= EXCERPT_LENGTH) return text
        val cutTag = MENTION.findAll(text).firstOrNull { it.range.first < EXCERPT_LENGTH && it.range.last >= EXCERPT_LENGTH }
        val end = when {
            cutTag != null -> cutTag.range.first
            text[EXCERPT_LENGTH - 1].isHighSurrogate() -> EXCERPT_LENGTH - 1
            else -> EXCERPT_LENGTH
        }
        return text.substring(0, end)
    }
}

/**
 * What the text of a note or a comment must be. A length counts UTF-16 units of the text as sent, as
 * `length` does in the web app, so an emoji counts two or more.
 */
@Component
class BoardTextRules(private val enrollmentService: EnrollmentService) {

    // [old] is the text an edit replaces. Whom it tags may stay tagged after they leave the course.

    fun checkNote(text: String, courseId: String, old: String = "") = check(text, courseId, old, NOTE_LENGTH, NOTE_TOO_LONG)

    fun checkComment(text: String, courseId: String, old: String = "") =
        check(text, courseId, old, COMMENT_LENGTH, COMMENT_TOO_LONG)

    private fun check(text: String, courseId: String, old: String, max: Int, tooLong: String) {
        if (text.length > max) throw BadRequestException(tooLong)
        if (text.none(::isVisible)) throw BadRequestException(BLANK)
        if (text.contains('\u0000') || hasLoneSurrogate(text)) throw BadRequestException(BROKEN)
        val tagged = BoardText.mentionedIds(text)
        if (tagged.size > MAX_MENTIONS) throw BadRequestException(TOO_MANY_MENTIONS)
        if (!(tagged - BoardText.mentionedIds(old)).all { enrollmentService.isEnrolledInCourse(courseId, it) }) throw BadRequestException(NOT_A_MEMBER)
    }

    private fun isVisible(c: Char) =
        !c.isWhitespace() && c.category != CharCategory.CONTROL && c.category != CharCategory.FORMAT

    /** Half an emoji. Postgres cannot store it, so it would be saved as another character. */
    private fun hasLoneSurrogate(text: String): Boolean = text.indices.any { i ->
        when {
            text[i].isHighSurrogate() -> text.getOrNull(i + 1)?.isLowSurrogate() != true
            text[i].isLowSurrogate() -> text.getOrNull(i - 1)?.isHighSurrogate() != true
            else -> false
        }
    }

    companion object {
        const val NOTE_LENGTH = 2000
        const val COMMENT_LENGTH = 600
        const val MAX_MENTIONS = 10

        const val BLANK = "Write something first."
        const val NOTE_TOO_LONG = "A note is at most 2,000 characters."
        const val COMMENT_TOO_LONG = "A comment is at most 600 characters."
        const val BROKEN = "This text holds a character that cannot be saved. Remove it and try again."
        const val TOO_MANY_MENTIONS = "You can tag at most $MAX_MENTIONS people in one text."
        const val NOT_A_MEMBER = "Someone you tagged is not in this course. Remove that tag and try again."
    }
}

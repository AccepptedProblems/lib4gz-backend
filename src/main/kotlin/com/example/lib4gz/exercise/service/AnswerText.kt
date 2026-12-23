package com.example.lib4gz.exercise.service

/**
 * Whether an answer's text is blank: null, empty, or nothing but white space. Decided here for Kotlin
 * and for SQL, and the two agree on every character.
 */
object AnswerText {

    /**
     * Every character Kotlin's `isWhitespace` accepts, the no-break spaces included. Named one by one:
     * what Postgres itself takes for white space depends on the database's locale.
     */
    const val WHITE_SPACE = "\u0009\u000A\u000B\u000C\u000D\u001C\u001D\u001E\u001F\u0020\u00A0\u1680" +
        "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000"

    /** For native SQL that names `student_answers` as `sa`: true when the answer's text is blank, never null. */
    const val BLANK_SQL = "(btrim(coalesce(sa.answer, ''), '$WHITE_SPACE') = '')"

    fun isBlank(text: String?): Boolean = text.isNullOrBlank()
}

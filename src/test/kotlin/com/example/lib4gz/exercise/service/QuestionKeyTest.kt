package com.example.lib4gz.exercise.service

import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.Question
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Which options of a question's `meta` are its key. */
class QuestionKeyTest {

    private fun question(meta: Map<String, Any>) =
        Question(id = "qst_1", exerciseId = "exc_1", content = "Q", orderIndex = 0, meta = meta)

    private fun withOptions(vararg options: Any) = question(mapOf("options" to options.toList()))

    private fun option(text: Any, isCorrect: Any) = mapOf("text" to text, "isCorrect" to isCorrect)

    private val good = option("Paris", true)

    @Test
    fun `one right option gives its text trimmed`() {
        val question = withOptions(option("Berlin", false), option("  Paris ", true))

        assertEquals(setOf("Paris"), QuestionKey.rightTexts(question))
    }

    @Test
    fun `no option marked right gives no key`() {
        val allFalse = withOptions(option("Berlin", false), option("Paris", false))
        val unmarked = withOptions(mapOf("text" to "Berlin"), mapOf("text" to "Paris"))

        assertEquals(emptySet<String>(), QuestionKey.rightTexts(allFalse))
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(unmarked))
    }

    @Test
    fun `two right options give both`() {
        val question = withOptions(option("Paris", true), option("Berlin", false), option("Lyon", true))

        assertEquals(setOf("Paris", "Lyon"), QuestionKey.rightTexts(question))
    }

    @Test
    fun `meta without a list of options gives no key`() {
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(question(mapOf("hint" to "a capital"))))
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(question(mapOf("options" to "Paris"))))
    }

    @Test
    fun `options that are plain strings give no key`() {
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(withOptions("A", "B")))
    }

    @Test
    fun `a right option without a text empties the whole key`() {
        val noText = withOptions(good, mapOf("isCorrect" to true))
        val numberText = withOptions(good, option(7, true))

        assertEquals(emptySet<String>(), QuestionKey.rightTexts(noText))
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(numberText))
    }

    @Test
    fun `a right option with a blank text is no key and leaves the others`() {
        assertEquals(setOf("Paris"), QuestionKey.rightTexts(withOptions(good, option(" \u00A0", true))))
        assertEquals(emptySet<String>(), QuestionKey.rightTexts(withOptions(option("", true), option("Berlin", false))))
    }

    @Test
    fun `a wrong option without a text leaves the key`() {
        assertEquals(setOf("Paris"), QuestionKey.rightTexts(withOptions(good, mapOf("isCorrect" to false))))
    }

    @Test
    fun `an answer is right when its trimmed text is one of the key's`() {
        val key = setOf("Paris", "Lyon")

        assertEquals(AnswerMark.RIGHT, QuestionKey.markOf(" Lyon\u00A0", key))
        assertEquals(AnswerMark.WRONG, QuestionKey.markOf("paris", key))
    }

    @Test
    fun `a mark that is not true or false empties the whole key`() {
        val question = withOptions(good, option("Berlin", "true"))

        assertEquals(emptySet<String>(), QuestionKey.rightTexts(question))
    }

    @Test
    fun `a null meta gives no key`() {
        val question = question(emptyMap())
        Question::class.java.getDeclaredField("meta").apply { isAccessible = true }.set(question, null)

        assertEquals(emptySet<String>(), QuestionKey.rightTexts(question))
    }
}

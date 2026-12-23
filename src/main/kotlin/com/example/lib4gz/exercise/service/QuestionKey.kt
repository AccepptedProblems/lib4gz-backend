package com.example.lib4gz.exercise.service

import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.repo.StudentAnswerRepo

/** The right choice of a multiple-choice question, as the exercise editor saves it in `meta.options`. */
object QuestionKey {

    /**
     * The trimmed text of every option marked right. Empty means the question has no key. One
     * malformed option empties the whole set: half a key would mark a right answer wrong. A right
     * option whose text is blank is left out: no answer can match it.
     */
    fun rightTexts(question: Question): Set<String> {
        val options = metaOf(question)?.get("options") as? List<*> ?: return emptySet()
        val texts = mutableSetOf<String>()
        for (option in options) {
            if (option !is Map<*, *>) return emptySet()
            when (option["isCorrect"]) {
                true -> texts += (option["text"] as? String ?: return emptySet()).trim()
                false, null -> Unit
                else -> return emptySet()
            }
        }
        return texts.filterTo(mutableSetOf()) { it.isNotEmpty() }
    }

    /** Right when the trimmed [text] equals one of [rightTexts]. [IS_RIGHT_SQL] is the same rule. */
    fun markOf(text: String, rightTexts: Set<String>): AnswerMark =
        if (text.trim() in rightTexts) AnswerMark.RIGHT else AnswerMark.WRONG

    /** [markOf] for native SQL that names `student_answers` as `sa` and binds `:rightTexts`, never empty. */
    const val IS_RIGHT_SQL = "(btrim(sa.answer, '${AnswerText.WHITE_SPACE}') IN (:rightTexts))"

    /** The column allows null, and Hibernate sets it past the property's type. */
    private fun metaOf(question: Question): Map<String, Any>? = question.meta
}

/**
 * Makes the question's marks follow its new key; an empty [rightTexts] is no key. One statement, no answer
 * read. The caller holds the exercise's row for writing.
 */
internal fun StudentAnswerRepo.followKey(question: Question, rightTexts: Set<String>) {
    val now = System.currentTimeMillis()
    if (rightTexts.isEmpty()) clearKeyMarks(question.exerciseId, question.id, now)
    else markByKey(question.exerciseId, question.id, rightTexts, now)
}

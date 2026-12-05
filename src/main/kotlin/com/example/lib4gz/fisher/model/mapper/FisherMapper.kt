package com.example.lib4gz.fisher.model.mapper

import com.example.lib4gz.fisher.model.entity.FisherQuestion
import com.example.lib4gz.fisher.model.entity.FisherQuestionKind
import com.example.lib4gz.fisher.model.entity.FisherQuiz
import com.example.lib4gz.fisher.model.payload.FisherQuestionResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizSummary
import org.springframework.stereotype.Component

/** Every shape here carries keys: hand them to a teacher of the course only. */
@Component
class FisherMapper {

    fun toResponse(question: FisherQuestion) = FisherQuestionResponse(
        id = question.id,
        kind = wire(question.kind),
        text = question.content,
        options = question.options,
        correctIndex = question.correctIndex,
        accepted = question.accepted,
        seconds = question.seconds,
        orderIndex = question.orderIndex
    )

    fun toResponse(quiz: FisherQuiz, questions: List<FisherQuestion>) = FisherQuizResponse(
        id = quiz.id,
        courseId = quiz.courseId,
        title = quiz.title,
        questions = questions.map { toResponse(it) },
        createdAt = quiz.createdAt,
        updatedAt = quiz.updatedAt
    )

    fun toSummary(quiz: FisherQuiz, questionCount: Int) = FisherQuizSummary(
        id = quiz.id,
        title = quiz.title,
        questionCount = questionCount,
        updatedAt = quiz.updatedAt
    )

    companion object {
        /** The REST spelling of a kind. */
        fun wire(kind: FisherQuestionKind): String = kind.name.lowercase()

        /** The kind a REST spelling names, or null for anything else. */
        fun kindOf(wire: String?): FisherQuestionKind? = FisherQuestionKind.entries.firstOrNull { wire(it) == wire }
    }
}

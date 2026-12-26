package com.example.lib4gz.exercise.model.mapper

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.entity.*
import com.example.lib4gz.exercise.model.payload.*
import com.example.lib4gz.exercise.repo.AttachmentRow
import com.example.lib4gz.exercise.service.AttachmentLimits
import org.springframework.stereotype.Component

/**
 * Maps Exercise entity to ExerciseResponse.
 *
 * Single Responsibility: pure entity→DTO mapping. Counts and submission state are
 * supplied by the caller (service) — the mapper never performs I/O. New denormalized
 * fields are optional, so existing call sites compile unchanged.
 */
@Component
class ExerciseMapper {

    fun toResponse(
        exercise: Exercise,
        questionCount: Int? = null,
        mySubmissionStatus: SubmissionStatus? = null,
        mySubmissionId: String? = null,
        questions: List<QuestionResponse>? = null,
        mySubmission: SubmissionResponse? = null
    ): ExerciseResponse {
        return ExerciseResponse(
            id = exercise.id,
            lessonId = exercise.lesson.id,
            title = exercise.title,
            type = exercise.type,
            settings = exercise.settings,
            orderIndex = exercise.orderIndex,
            questionCount = questionCount,
            createdAt = exercise.createdAt,
            updatedAt = exercise.updatedAt,
            mySubmissionStatus = mySubmissionStatus,
            mySubmissionId = mySubmissionId,
            questions = questions,
            mySubmission = mySubmission
        )
    }
}

@Component
class QuestionMapper {

    /**
     * [forTeacher] is true only for a teacher of the course that owns the question. Anyone else gets
     * each option's text and nothing else.
     */
    fun toResponse(question: Question, forTeacher: Boolean): QuestionResponse {
        return QuestionResponse(
            id = question.id,
            exerciseId = question.exerciseId,
            content = question.content,
            orderIndex = question.orderIndex,
            meta = if (forTeacher) question.meta else withoutKey(question.meta),
            visibility = question.visibility,
            createdAt = question.createdAt,
            updatedAt = question.updatedAt
        )
    }

    /** A copy: [meta] is the entity's own map, and changing it would be written to the database. */
    private fun withoutKey(meta: Map<String, Any>): Map<String, Any> {
        val options = meta["options"] as? List<*> ?: return meta
        return meta + ("options" to options.map { if (it is Map<*, *>) it.filterKeys { key -> key == "text" } else it })
    }
}

@Component
class SubmissionMapper {

    fun toResponse(
        submission: Submission,
        answers: List<StudentAnswer>? = null,
        questions: Map<String, Question>? = null,
        attachments: List<AttachmentResponse>? = null
    ): SubmissionResponse {
        return SubmissionResponse(
            id = submission.id,
            exerciseId = submission.exercise.id,
            user = UserSummary(
                id = submission.user.id,
                name = submission.user.name,
                email = submission.user.email,
                avatarUrl = submission.user.avatarUrl
            ),
            status = submission.status,
            answers = answers?.map { toAnswerResponse(it, questions?.get(it.question.id)) },
            createdAt = submission.createdAt,
            updatedAt = submission.updatedAt,
            submittedAt = submission.submittedAt,
            approvedAt = submission.approvedAt,
            attachments = attachments
        )
    }

    fun toAnswerResponse(answer: StudentAnswer, question: Question?): StudentAnswerResponse {
        return StudentAnswerResponse(
            id = answer.id,
            questionId = answer.question.id,
            questionContent = question?.content ?: "",
            answer = answer.answer,
            teacherComment = answer.teacherComment,
            createdAt = answer.createdAt,
            updatedAt = answer.updatedAt,
            mark = answer.mark,
            markSource = answer.markSource,
            answeredAt = answer.answeredAt
        )
    }
}

/**
 * Maps a READY attachment to what a person receives: its fields and a view link that works for
 * `AttachmentLimits.VIEW_LINK_TTL`. Signing makes no network call.
 */
@Component
class AttachmentMapper(private val storage: ObjectStorage) {

    /** One READY attachment. Storage must be on: `presignView` throws 503 when it is off. */
    fun toResponse(attachment: SubmissionAttachment): AttachmentResponse {
        require(attachment.status == AttachmentStatus.READY) { "Only a READY attachment is ever sent" }
        return signed(
            attachment.id, attachment.kind, attachment.contentType, attachment.sizeBytes,
            attachment.objectKey, attachment.createdAt
        )
    }

    /** The READY ones only, oldest first. Empty when storage is off. */
    fun toResponses(rows: List<AttachmentRow>): List<AttachmentResponse> {
        if (!storage.enabled) return emptyList()
        return rows.filter { it.status == AttachmentStatus.READY }
            .sortedWith(compareBy({ it.createdAt }, { it.id }))
            .map { signed(it.id, it.kind, it.contentType, it.sizeBytes, it.objectKey, it.createdAt) }
    }

    /** The fields of any stored picture, the board's too, with a fresh view link. Storage must be on. */
    fun signed(
        id: String,
        kind: AttachmentKind,
        contentType: String,
        sizeBytes: Long,
        objectKey: String,
        createdAt: Long
    ): AttachmentResponse {
        // Taken before signing, so the link never runs out before the time the page is told.
        val expiresAt = System.currentTimeMillis() + AttachmentLimits.VIEW_LINK_TTL.toMillis()
        return AttachmentResponse(
            id = id,
            kind = kind,
            contentType = contentType,
            sizeBytes = sizeBytes,
            url = storage.presignView(objectKey, AttachmentLimits.VIEW_LINK_TTL),
            urlExpiresAt = expiresAt,
            createdAt = createdAt
        )
    }
}

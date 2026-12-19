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

    fun toResponse(question: Question): QuestionResponse {
        return QuestionResponse(
            id = question.id,
            exerciseId = question.exerciseId,
            content = question.content,
            orderIndex = question.orderIndex,
            meta = question.meta,
            visibility = question.visibility,
            createdAt = question.createdAt,
            updatedAt = question.updatedAt
        )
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
            answers = answers?.map { answer ->
                val question = questions?.get(answer.question.id)
                StudentAnswerResponse(
                    id = answer.id,
                    questionId = answer.question.id,
                    questionContent = question?.content ?: "",
                    answer = answer.answer,
                    teacherComment = answer.teacherComment,
                    createdAt = answer.createdAt,
                    updatedAt = answer.updatedAt
                )
            },
            createdAt = submission.createdAt,
            updatedAt = submission.updatedAt,
            submittedAt = submission.submittedAt,
            approvedAt = submission.approvedAt,
            attachments = attachments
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

    private fun signed(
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

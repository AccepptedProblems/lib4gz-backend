package com.example.lib4gz.exercise.model.payload

import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.entity.SubmissionStatus

// Requests
data class CreateSubmissionRequest(
    val answers: List<AnswerRequest> = emptyList()
)

data class UpdateSubmissionRequest(
    val answers: List<AnswerRequest>
)

data class AnswerRequest(
    val questionId: String,
    val answer: String?
)

/**
 * [mark] is `RIGHT`, `WRONG`, or null to clear the mark. A String, since Jackson reads a number as an
 * enum's position. [answeredAt] is the answer's as the teacher's screen shows it, and is required: read
 * as 0 when missing, it would match every answer handed in before marks existed.
 */
data class MarkRequest(val mark: String? = null, val answeredAt: Long? = null)

// Responses
data class SubmissionResponse(
    val id: String,
    val exerciseId: String,
    val user: UserSummary,
    val status: SubmissionStatus,
    val answers: List<StudentAnswerResponse>? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val submittedAt: Long?,
    val approvedAt: Long?,
    /** READY photos only, oldest first. Set wherever [answers] is set; empty when storage is off. */
    val attachments: List<AttachmentResponse>? = null
)

data class StudentAnswerResponse(
    val id: String,
    val questionId: String,
    val questionContent: String,
    val answer: String?,
    val teacherComment: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val mark: AnswerMark?,
    val markSource: MarkSource?,
    /** When the text or photos last changed, epoch ms. */
    val answeredAt: Long
)

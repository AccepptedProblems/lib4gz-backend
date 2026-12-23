package com.example.lib4gz.exercise.model.payload

import com.example.lib4gz.courses.model.payload.UserSummary

/** Blank or missing content removes the review. */
data class SaveLessonReviewRequest(
    val content: String? = null
)

data class LessonReviewResponse(
    val lessonId: String,
    /** The student the review is for. */
    val userId: String,
    val content: String,
    val writtenBy: UserSummary,
    val updatedAt: Long
)

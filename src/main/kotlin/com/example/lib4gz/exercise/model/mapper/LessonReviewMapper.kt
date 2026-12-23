package com.example.lib4gz.exercise.model.mapper

import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.entity.LessonReview
import com.example.lib4gz.exercise.model.payload.LessonReviewResponse
import org.springframework.stereotype.Component

@Component
class LessonReviewMapper {

    fun toResponse(review: LessonReview): LessonReviewResponse {
        return LessonReviewResponse(
            lessonId = review.lessonId,
            userId = review.user.id,
            content = review.content,
            writtenBy = UserSummary(
                id = review.writtenBy.id,
                name = review.writtenBy.name,
                email = review.writtenBy.email,
                avatarUrl = review.writtenBy.avatarUrl
            ),
            updatedAt = review.updatedAt
        )
    }
}

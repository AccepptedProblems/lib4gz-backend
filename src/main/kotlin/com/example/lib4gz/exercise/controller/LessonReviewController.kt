package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.exercise.model.payload.LessonReviewResponse
import com.example.lib4gz.exercise.model.payload.SaveLessonReviewRequest
import com.example.lib4gz.exercise.service.LessonReviewService
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import reactor.core.publisher.Mono

@RestController
@RequestMapping("/v1")
class LessonReviewController(
    private val lessonReviewService: LessonReviewService
) {

    @PutMapping("/lessons/{lessonId}/reviews/{userId}")
    fun saveReview(
        @PathVariable lessonId: String,
        @PathVariable userId: String,
        @RequestBody request: SaveLessonReviewRequest,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<ResponseEntity<LessonReviewResponse>> {
        return respond(
            lessonReviewService.saveReview(
                lessonId = lessonId,
                studentId = userId,
                teacherId = callerId,
                content = request.content
            )
        )
    }

    @GetMapping("/lessons/{lessonId}/reviews/me")
    fun getMyReview(
        @PathVariable lessonId: String,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<ResponseEntity<LessonReviewResponse>> {
        return respond(lessonReviewService.getMyReview(lessonId = lessonId, userId = callerId))
    }

    /** No review answers 204: an empty Mono alone would not. */
    private fun respond(review: Mono<LessonReviewResponse>): Mono<ResponseEntity<LessonReviewResponse>> {
        return review.map { ResponseEntity.ok(it) }.defaultIfEmpty(ResponseEntity.noContent().build())
    }
}

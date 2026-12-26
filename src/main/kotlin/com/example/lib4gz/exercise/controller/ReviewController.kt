package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.exercise.model.payload.ReviewAllResponse
import com.example.lib4gz.exercise.model.payload.ReviewAnswerRow
import com.example.lib4gz.exercise.model.payload.ReviewLessonsResponse
import com.example.lib4gz.exercise.model.payload.ReviewQuestionsResponse
import com.example.lib4gz.exercise.model.payload.ReviewStudentRow
import com.example.lib4gz.exercise.model.payload.StudentReviewResponse
import com.example.lib4gz.exercise.service.ReviewAllService
import com.example.lib4gz.exercise.service.ReviewReadService
import org.springframework.web.bind.annotation.*
import reactor.core.publisher.Mono

/** A teacher's reviewing screens. Nothing here is for a student. */
@RestController
@RequestMapping("/v1")
class ReviewController(
    private val reviewReadService: ReviewReadService,
    private val reviewAllService: ReviewAllService
) {

    @GetMapping("/courses/{courseId}/review/lessons")
    fun getLessons(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<ReviewLessonsResponse> {
        return reviewReadService.getLessons(courseId = courseId, callerId = callerId)
    }

    /** `list` is `toReview` or `reviewed`. The service refuses anything else, after it knows who asks. */
    @GetMapping("/lessons/{lessonId}/review/students")
    fun pageStudents(
        @PathVariable lessonId: String,
        @RequestParam(required = false) list: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<CursorPage<ReviewStudentRow>> {
        return reviewReadService.pageStudents(
            lessonId = lessonId, callerId = callerId, list = list, limit = limit, cursor = cursor
        )
    }

    @PostMapping("/lessons/{lessonId}/review/mark-all-reviewed")
    fun markAllReviewed(
        @PathVariable lessonId: String,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<ReviewAllResponse> {
        return reviewAllService.markAllReviewed(lessonId = lessonId, teacherId = callerId)
    }

    @GetMapping("/lessons/{lessonId}/review/students/{userId}")
    fun getStudent(
        @PathVariable lessonId: String,
        @PathVariable userId: String,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<StudentReviewResponse> {
        return reviewReadService.getStudent(lessonId = lessonId, studentId = userId, callerId = callerId)
    }

    @GetMapping("/lessons/{lessonId}/review/questions")
    fun getQuestions(
        @PathVariable lessonId: String,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<ReviewQuestionsResponse> {
        return reviewReadService.getQuestions(lessonId = lessonId, callerId = callerId)
    }

    @GetMapping("/questions/{questionId}/review/answers")
    fun pageAnswers(
        @PathVariable questionId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) callerId: String
    ): Mono<CursorPage<ReviewAnswerRow>> {
        return reviewReadService.pageAnswers(questionId = questionId, callerId = callerId, limit = limit, cursor = cursor)
    }
}

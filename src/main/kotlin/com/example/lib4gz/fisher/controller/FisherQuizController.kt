package com.example.lib4gz.fisher.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.fisher.model.payload.FisherCopyRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionDraft
import com.example.lib4gz.fisher.model.payload.FisherQuestionOrderRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizSummary
import com.example.lib4gz.fisher.model.payload.FisherQuizTitleRequest
import com.example.lib4gz.fisher.service.FisherQuizService
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/** A course's Tangerine Fisher quizzes. Every call is for a teacher of the course. */
@RestController
@RequestMapping("/v1/courses/{courseId}/games/tangerine-fisher")
class FisherQuizController(
    private val fisherQuizService: FisherQuizService
) {

    @GetMapping("/quizzes")
    fun listQuizzes(
        @PathVariable courseId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Flux<FisherQuizSummary> {
        return fisherQuizService.listQuizzes(courseId, userId)
    }

    /**
     * The same list a page at a time, latest change first. Chosen over the handler above whenever
     * the request names `limit`, even empty or not a number (then 20).
     */
    @GetMapping("/quizzes", params = ["limit"])
    fun pageQuizzes(
        @PathVariable courseId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<FisherQuizSummary>> {
        return fisherQuizService.pageQuizzes(courseId, userId, limit, cursor)
    }

    @PostMapping("/quizzes")
    @ResponseStatus(HttpStatus.CREATED)
    fun createQuiz(
        @PathVariable courseId: String,
        @RequestBody request: FisherQuizTitleRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuizResponse> {
        return fisherQuizService.createQuiz(courseId, userId, request)
    }

    @GetMapping("/quizzes/{quizId}")
    fun getQuiz(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuizResponse> {
        return fisherQuizService.getQuiz(courseId, quizId, userId)
    }

    @PutMapping("/quizzes/{quizId}")
    fun renameQuiz(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestBody request: FisherQuizTitleRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuizResponse> {
        return fisherQuizService.renameQuiz(courseId, quizId, userId, request)
    }

    @DeleteMapping("/quizzes/{quizId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteQuiz(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return fisherQuizService.deleteQuiz(courseId, quizId, userId)
    }

    @PostMapping("/quizzes/{quizId}/questions")
    @ResponseStatus(HttpStatus.CREATED)
    fun addQuestion(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestBody draft: FisherQuestionDraft,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuestionResponse> {
        return fisherQuizService.addQuestion(courseId, quizId, userId, draft)
    }

    // A literal segment wins over `{questionId}`, so `order` never reaches changeQuestion.
    @PutMapping("/quizzes/{quizId}/questions/order")
    fun reorderQuestions(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestBody request: FisherQuestionOrderRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuizResponse> {
        return fisherQuizService.reorderQuestions(courseId, quizId, userId, request)
    }

    @PutMapping("/quizzes/{quizId}/questions/{questionId}")
    fun changeQuestion(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @PathVariable questionId: String,
        @RequestBody draft: FisherQuestionDraft,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<FisherQuestionResponse> {
        return fisherQuizService.changeQuestion(courseId, quizId, questionId, userId, draft)
    }

    @DeleteMapping("/quizzes/{quizId}/questions/{questionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteQuestion(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @PathVariable questionId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return fisherQuizService.deleteQuestion(courseId, quizId, questionId, userId)
    }

    @PostMapping("/quizzes/{quizId}/questions:copy")
    @ResponseStatus(HttpStatus.CREATED)
    fun copyFromBank(
        @PathVariable courseId: String,
        @PathVariable quizId: String,
        @RequestBody request: FisherCopyRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Flux<FisherQuestionResponse> {
        return fisherQuizService.copyFromBank(courseId, quizId, userId, request)
    }
}

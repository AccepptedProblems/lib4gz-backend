package com.example.lib4gz.exercise.controller

import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.entity.QuestionVisibility
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.example.lib4gz.exercise.model.payload.QuestionResponse
import com.example.lib4gz.exercise.model.payload.ReviewAllResponse
import com.example.lib4gz.exercise.model.payload.ReviewAnswerRow
import com.example.lib4gz.exercise.model.payload.ReviewLessonItem
import com.example.lib4gz.exercise.model.payload.ReviewLessonsResponse
import com.example.lib4gz.exercise.model.payload.ReviewQuestionItem
import com.example.lib4gz.exercise.model.payload.ReviewQuestionsExercise
import com.example.lib4gz.exercise.model.payload.ReviewQuestionsResponse
import com.example.lib4gz.exercise.model.payload.ReviewStudentRow
import com.example.lib4gz.exercise.model.payload.StudentAnswerResponse
import com.example.lib4gz.exercise.model.payload.StudentReviewResponse
import com.example.lib4gz.exercise.model.payload.TallyLine
import com.example.lib4gz.exercise.service.ReviewAllService
import com.example.lib4gz.exercise.service.ReviewReadService
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import reactor.core.publisher.Mono

/** The reviewing routes, what each passes on, and the JSON the web app reads. The service is mocked. */
class ReviewControllerTest {

    private val service = mock(ReviewReadService::class.java)
    private val reviewAll = mock(ReviewAllService::class.java)
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(ReviewController(service, reviewAll))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private val user = """{"id":"usr_s","name":"S","email":"s@x.com","avatarUrl":null}"""
    private val summary = UserSummary(id = "usr_s", name = "S", email = "s@x.com", avatarUrl = null)

    private fun answer(path: String): ResultActions {
        val started = mvc.perform(get(path).header(PZRequestHeader.USER_ID, "usr_t")).andReturn()
        return mvc.perform(asyncDispatch(started))
    }

    private fun ResultActions.andExpectExactly(json: String) {
        andExpect(status().isOk).andExpect(content().json(json, true))
    }

    @Test
    fun `the lessons`() {
        `when`(service.getLessons("crs_1", "usr_t")).thenReturn(
            Mono.just(ReviewLessonsResponse(2, listOf(ReviewLessonItem("les_1", "L", "M", 3, 2, 1))))
        )
        answer("/v1/courses/crs_1/review/lessons").andExpectExactly(
            """{"toReview":2,"lessons":[{"lessonId":"les_1","lessonTitle":"L","moduleTitle":"M","handedIn":3,"toReview":2,"notHandedIn":1}]}"""
        )
    }

    @Test
    fun `a page of students`() {
        `when`(service.pageStudents("les_1", "usr_t", "reviewed", "20", "abc")).thenReturn(
            Mono.just(CursorPage(listOf(ReviewStudentRow(summary, 1, 2, 3, 4, 5, 6)), "next"))
        )
        answer("/v1/lessons/les_1/review/students?list=reviewed&limit=20&cursor=abc").andExpectExactly(
            """{"items":[{"user":$user,"exercisesHandedIn":1,"exerciseCount":2,"toMark":3,"right":4,"wrong":5,"comments":6}],"nextCursor":"next"}"""
        )
    }

    @Test
    fun `marking all as reviewed answers how many students moved`() {
        `when`(reviewAll.markAllReviewed("les_1", "usr_t")).thenReturn(Mono.just(ReviewAllResponse(12)))
        val started = mvc.perform(
            post("/v1/lessons/les_1/review/mark-all-reviewed").header(PZRequestHeader.USER_ID, "usr_t")
        ).andReturn()
        mvc.perform(asyncDispatch(started)).andExpectExactly("""{"students":12}""")
    }

    @Test
    fun `a missing list reaches the service, which knows who asks`() {
        `when`(service.pageStudents("les_1", "usr_t", null, null, null)).thenReturn(Mono.error(UnauthorizedException("No.")))
        answer("/v1/lessons/les_1/review/students")
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.errors[0].reason").value("No."))
    }

    @Test
    fun `one student, the path naming the student and the header the teacher`() {
        `when`(service.getStudent("les_1", "usr_s", "usr_t")).thenReturn(
            Mono.just(StudentReviewResponse(summary, 4, null, "usr_n", null, emptyList()))
        )
        answer("/v1/lessons/les_1/review/students/usr_s").andExpectExactly(
            """{"user":$user,"toReview":4,"previousUserId":null,"nextUserId":"usr_n","review":null,"exercises":[]}"""
        )
    }

    @Test
    fun `the questions, with the right option and the tally`() {
        val meta = mapOf("options" to listOf(mapOf("text" to "a", "isCorrect" to true)))
        val question = QuestionResponse("qst_1", "exc_1", "Q", 0, meta, QuestionVisibility.VISIBLE, 1, 2)
        `when`(service.getQuestions("les_1", "usr_t")).thenReturn(
            Mono.just(
                ReviewQuestionsResponse(
                    listOf(
                        ReviewQuestionsExercise(
                            "exc_1", "E", ExerciseType.MULTIPLE_CHOICE, 0,
                            listOf(ReviewQuestionItem(question, 5, 4, 3, listOf(TallyLine("a", 2))), ReviewQuestionItem(question, 0, 0, 0, null))
                        )
                    )
                )
            )
        )
        val sent = """{"id":"qst_1","exerciseId":"exc_1","content":"Q","orderIndex":0,"meta":{"options":[{"text":"a","isCorrect":true}]},"visibility":"VISIBLE","createdAt":1,"updatedAt":2}"""
        answer("/v1/lessons/les_1/review/questions").andExpectExactly(
            """{"exercises":[{"id":"exc_1","title":"E","type":"MULTIPLE_CHOICE","orderIndex":0,"questions":[
                {"question":$sent,"answers":5,"toMark":4,"comments":3,"tally":[{"text":"a","count":2}]},
                {"question":$sent,"answers":0,"toMark":0,"comments":0,"tally":null}]}]}"""
        )
    }

    @Test
    fun `a page of a question's answers`() {
        val row = ReviewAnswerRow(
            summary, "sub_1",
            StudentAnswerResponse("ans_1", "qst_1", "Q", "a", null, 1, 2, AnswerMark.RIGHT, MarkSource.KEY, 3),
            listOf(AttachmentResponse("att_1", AttachmentKind.IMAGE, "image/jpeg", 9, "https://view.test/1", 5, 4))
        )
        `when`(service.pageAnswers("qst_1", "usr_t", "20", "abc")).thenReturn(Mono.just(CursorPage(listOf(row), "next")))
        answer("/v1/questions/qst_1/review/answers?limit=20&cursor=abc").andExpectExactly(
            """{"items":[{"user":$user,"submissionId":"sub_1",
                "answer":{"id":"ans_1","questionId":"qst_1","questionContent":"Q","answer":"a","teacherComment":null,
                    "createdAt":1,"updatedAt":2,"mark":"RIGHT","markSource":"KEY","answeredAt":3},
                "attachments":[{"id":"att_1","kind":"IMAGE","contentType":"image/jpeg","sizeBytes":9,
                    "url":"https://view.test/1","urlExpiresAt":5,"createdAt":4}]}],"nextCursor":"next"}"""
        )
    }
}

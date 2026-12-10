package com.example.lib4gz.fisher.model.payload

// Every request field is nullable, so a missing or null one reaches the service, which refuses it
// with a message worded for people. As an `Int`, Jackson would read a missing `correctIndex` as 0.

// POST and PUT .../tangerine-fisher/quizzes[/{quizId}]
data class FisherQuizTitleRequest(
    val title: String? = null
)

// POST .../quizzes/{quizId}/questions and PUT .../questions/{questionId}. The fields of the other
// kind are ignored and stored empty.
data class FisherQuestionDraft(
    /** `choice` or `fill`. */
    val kind: String? = null,
    val text: String? = null,
    /** 2 to 4 for `choice`. */
    val options: List<String?>? = null,
    /** An index into `options` for `choice`. */
    val correctIndex: Int? = null,
    /** 1 to 10 for `fill`. */
    val accepted: List<String?>? = null,
    /** 5 to 120; 20 when missing. */
    val seconds: Int? = null
)

// PUT .../quizzes/{quizId}/questions/order: every question of the quiz, once.
data class FisherQuestionOrderRequest(
    val ids: List<String?>? = null
)

// POST .../quizzes/{quizId}/questions:copy
data class FisherCopyRequest(
    val bankQuestionIds: List<String?>? = null
)

/** One row of the course's quiz list. */
data class FisherQuizSummary(
    val id: String,
    val title: String,
    val questionCount: Int,
    val updatedAt: Long
)

/** A question with its key. Only a teacher of the course ever receives one. */
data class FisherQuestionResponse(
    val id: String,
    /** `choice` or `fill`. */
    val kind: String,
    val text: String,
    /** 2 to 4 for `choice`, empty for `fill`. */
    val options: List<String>,
    /** Null for `fill`. */
    val correctIndex: Int?,
    /** Empty for `choice`. */
    val accepted: List<String>,
    val seconds: Int,
    val orderIndex: Int
)

data class FisherQuizResponse(
    val id: String,
    val courseId: String,
    val title: String,
    /** In play order. */
    val questions: List<FisherQuestionResponse>,
    val createdAt: Long,
    val updatedAt: Long
)

package com.example.lib4gz.exercise.model.payload

import com.example.lib4gz.courses.model.payload.UserSummary
import com.example.lib4gz.exercise.model.entity.ExerciseType

// What a teacher's reviewing screens read.

data class ReviewLessonsResponse(
    /** The lessons' [ReviewLessonItem.toReview] added up: a student waiting in 3 lessons counts 3. */
    val toReview: Int,
    val lessons: List<ReviewLessonItem>
)

/** All three counts are of students. */
data class ReviewLessonItem(
    val lessonId: String,
    val lessonTitle: String,
    val moduleTitle: String,
    val handedIn: Int,
    val toReview: Int,
    val notHandedIn: Int
)

/** [toMark], [right], [wrong] and [comments] count answers of handed-in work. */
data class ReviewStudentRow(
    val user: UserSummary,
    val exercisesHandedIn: Int,
    val exerciseCount: Int,
    val toMark: Int,
    val right: Int,
    val wrong: Int,
    val comments: Int
)

/** How many students "mark all as reviewed" moved. */
data class ReviewAllResponse(val students: Int)

data class StudentReviewResponse(
    val user: UserSummary,
    /** Students left to review in this lesson. */
    val toReview: Int,
    /** The neighbours among the students to review, by name. */
    val previousUserId: String?,
    val nextUserId: String?,
    val review: LessonReviewResponse?,
    val exercises: List<StudentReviewExercise>
)

data class StudentReviewExercise(
    val id: String,
    val title: String,
    val type: ExerciseType,
    val orderIndex: Int,
    val questions: List<QuestionResponse>,
    /** Null when the student has not handed this exercise in, a draft included. */
    val submission: SubmissionResponse?
)

data class ReviewQuestionsResponse(val exercises: List<ReviewQuestionsExercise>)

data class ReviewQuestionsExercise(
    val id: String,
    val title: String,
    val type: ExerciseType,
    val orderIndex: Int,
    val questions: List<ReviewQuestionItem>
)

/** The three counts are of handed-in answers, one for each student at most. */
data class ReviewQuestionItem(
    val question: QuestionResponse,
    /** Those with text or a photo: as many as the question's answers read lists. */
    val answers: Int,
    val toMark: Int,
    /** A comment on an answer the student has emptied since is counted too. */
    val comments: Int,
    /** One line for each option, in the question's order. Null unless the exercise is multiple choice. */
    val tally: List<TallyLine>?
)

/** [text] is the option's, trimmed. */
data class TallyLine(val text: String, val count: Int)

data class ReviewAnswerRow(
    val user: UserSummary,
    val submissionId: String,
    val answer: StudentAnswerResponse,
    val attachments: List<AttachmentResponse>
)

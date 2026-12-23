package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.service.AnswerText
import com.example.lib4gz.exercise.service.QuestionKey
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface StudentAnswerRepo : JpaRepository<StudentAnswer, String> {

    /** For locking the answer's submission before anything loads the answer. Hidden exercises are not left out. */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.SubmissionOwnerRow(s.exercise.id, s.user.id) " +
            "FROM StudentAnswer sa JOIN sa.submission s WHERE sa.id = :answerId"
    )
    fun findOwner(answerId: String): SubmissionOwnerRow?

    fun findBySubmission_Id(submissionId: String): List<StudentAnswer>

    fun findByQuestion_Id(questionId: String): List<StudentAnswer>

    fun findBySubmission_IdAndQuestion_Id(submissionId: String, questionId: String): StudentAnswer?

    fun existsBySubmission_IdAndQuestion_Id(submissionId: String, questionId: String): Boolean

    fun deleteBySubmission_Id(submissionId: String)

    @Query("SELECT sa FROM StudentAnswer sa WHERE sa.submission.id = :submissionId ORDER BY sa.question.orderIndex ASC")
    fun findBySubmissionIdOrderedByQuestion(submissionId: String): List<StudentAnswer>

    fun countBySubmission_Id(submissionId: String): Long

    /**
     * Batched fetch of all answers across many submissions, ordered by question.
     * Used by aggregate endpoints to load review-queue data in one query.
     */
    @Query(
        "SELECT sa FROM StudentAnswer sa WHERE sa.submission.id IN :submissionIds " +
                "ORDER BY sa.submission.id ASC, sa.question.orderIndex ASC"
    )
    fun findBySubmissionIdInOrdered(submissionIds: Collection<String>): List<StudentAnswer>

    /**
     * Same as [findBySubmissionIdInOrdered] but eagerly fetches each answer's question,
     * so callers can read `answer.question.content` without firing a separate
     * questions-by-id query.
     */
    @Query(
        "SELECT sa FROM StudentAnswer sa JOIN FETCH sa.question " +
                "WHERE sa.submission.id IN :submissionIds " +
                "ORDER BY sa.submission.id ASC, sa.question.orderIndex ASC"
    )
    fun findBySubmissionIdInOrderedFetchQuestion(submissionIds: Collection<String>): List<StudentAnswer>

    // The two halves of a key change, called through `followKey`. They write past the entity, so they set
    // `updated_at` as `StudentAnswer.preUpdate` does. The exercise's row is locked for writing first, by
    // an earlier statement: this one then sees every answer committed before it.

    /** Marks the question's handed-in answers by its key. A teacher's mark and a blank answer are left. */
    @Modifying
    @Query(
        value = "UPDATE student_answers sa " +
            "SET mark = CASE WHEN ${QuestionKey.IS_RIGHT_SQL} THEN 'RIGHT' ELSE 'WRONG' END, " +
            "mark_source = 'KEY', updated_at = GREATEST(:now, sa.updated_at + 1) " +
            "FROM submissions s WHERE s.id = sa.submission_id AND s.exercise_id = :exerciseId " +
            "AND s.status IN ('SUBMITTED', 'APPROVED') AND sa.question_id = :questionId " +
            "AND sa.mark_source IS DISTINCT FROM 'TEACHER' AND NOT ${AnswerText.BLANK_SQL}",
        nativeQuery = true
    )
    fun markByKey(exerciseId: String, questionId: String, rightTexts: Collection<String>, now: Long): Int

    /** Takes back every mark the question's key gave, for a question that has no key any more. */
    @Modifying
    @Query(
        value = "UPDATE student_answers sa " +
            "SET mark = NULL, mark_source = NULL, updated_at = GREATEST(:now, sa.updated_at + 1) " +
            "FROM submissions s WHERE s.id = sa.submission_id AND s.exercise_id = :exerciseId " +
            "AND sa.question_id = :questionId AND sa.mark_source = 'KEY'",
        nativeQuery = true
    )
    fun clearKeyMarks(exerciseId: String, questionId: String, now: Long): Int
}

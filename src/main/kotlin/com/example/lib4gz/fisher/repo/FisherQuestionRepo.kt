package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherQuestion
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface FisherQuestionRepo : JpaRepository<FisherQuestion, String> {

    /** A quiz's shown questions, in play order. */
    fun findByQuizIdOrderByOrderIndexAsc(quizId: String): List<FisherQuestion>

    fun findByIdAndQuizId(id: String, quizId: String): FisherQuestion?

    fun countByQuizId(quizId: String): Long

    /** `[quizId, count]` for every quiz of the course with at least one shown question. */
    @Query("SELECT q.quizId, COUNT(q) FROM FisherQuestion q WHERE q.courseId = :courseId GROUP BY q.quizId")
    fun countPerQuiz(courseId: String): List<Array<Any>>

    /** `[quizId, count]` for each of [quizIds] with at least one shown question. */
    @Query("SELECT q.quizId, COUNT(q) FROM FisherQuestion q WHERE q.quizId IN :quizIds GROUP BY q.quizId")
    fun countForQuizzes(quizIds: Collection<String>): List<Array<Any>>

    // The hide* updates serve a parent's delete. `NOW()` is the transaction's start, the same value
    // the parent's own `@SQLDelete` writes, so one timestamp finds the whole delete.

    @Modifying
    @Query(
        "UPDATE fisher_questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE quiz_id = :quizId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByQuizId(quizId: String): Int

    @Modifying
    @Query(
        "UPDATE fisher_questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE course_id = :courseId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByCourseId(courseId: String): Int
}

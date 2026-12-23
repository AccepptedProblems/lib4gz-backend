package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.Question
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** What one person was given back on an exercise they handed in: three counts of their answers. */
interface MarkCountsRow {
    val exerciseId: String
    val rightCount: Int
    val markedCount: Int
    val commentCount: Int
}

@Repository
interface QuestionRepo : JpaRepository<Question, String> {

    fun findByExerciseIdOrderByOrderIndexAsc(exerciseId: String): List<Question>

    fun findByExerciseId(exerciseId: String): List<Question>

    @Query("SELECT MAX(q.orderIndex) FROM Question q WHERE q.exerciseId = :exerciseId")
    fun findMaxOrderIndexByExerciseId(exerciseId: String): Int?

    fun existsByExerciseIdAndOrderIndex(exerciseId: String, orderIndex: Int): Boolean

    fun countByExerciseId(exerciseId: String): Long

    fun findByExerciseIdAndVisibility(exerciseId: String, visibility: com.example.lib4gz.exercise.model.entity.QuestionVisibility): List<Question>

    /**
     * Batched fetch for aggregate endpoints to avoid N+1 fan-out across many exercises.
     */
    fun findByExerciseIdInOrderByOrderIndexAsc(exerciseIds: Collection<String>): List<Question>

    /**
     * One row for each exercise of the lesson that [userId], a student of the course, handed in. Answers to
     * deleted questions are not counted. It checks no access: pass the caller's own id and no other.
     */
    @Query(
        "SELECT e.id AS exerciseId, COUNT(sa.id) FILTER (WHERE sa.mark = 'RIGHT') AS rightCount, " +
            "COUNT(sa.mark) AS markedCount, " +
            "COUNT(sa.id) FILTER (WHERE ${ReviewReadRepo.HAS_COMMENT}) AS commentCount " +
            "FROM ${ReviewReadRepo.HANDED_IN_WORK} " +
            "LEFT JOIN (${ReviewReadRepo.VISIBLE_ANSWERS}) ON sa.submission_id = s.id " +
            "WHERE l.id = :lessonId AND s.user_id = :userId GROUP BY e.id",
        nativeQuery = true
    )
    fun countMarks(lessonId: String, userId: String): List<MarkCountsRow>

    // The hide* updates serve a delete that holds the exercises' rows (`ExerciseRepo.lockForDelete*`). `NOW()`
    // is the transaction's start, the same value the parent's own `@SQLDelete` writes, so one timestamp finds
    // the whole delete.

    @Modifying
    @Query(
        "UPDATE questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE exercise_id = :exerciseId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByExerciseId(exerciseId: String): Int

    @Modifying
    @Query(
        "UPDATE questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE exercise_id IN (:lockedIds) AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByLockedExercises(lockedIds: Collection<String>): Int
}

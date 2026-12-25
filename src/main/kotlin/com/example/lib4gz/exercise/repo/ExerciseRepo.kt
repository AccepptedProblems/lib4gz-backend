package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/**
 * Grouped per-lesson count row used by progress computation. Shared by
 * ExerciseRepo (exercises per lesson) and SubmissionRepo (done exercises per
 * lesson for a user) so the two maps join on identical keys.
 */
data class LessonCountRow(val courseId: String, val lessonId: String, val count: Long)

/** The titles a notice about an exercise names, and its lesson's id. */
data class ExerciseTitlesRow(val courseTitle: String, val lessonId: String, val lessonTitle: String, val exerciseTitle: String)

@Repository
interface ExerciseRepo : JpaRepository<Exercise, String> {

    fun findByLesson_IdOrderByOrderIndexAscCreatedAtAsc(lessonId: String): List<Exercise>

    fun findByLesson_Id(lessonId: String): List<Exercise>

    @Query("SELECT MAX(e.orderIndex) FROM Exercise e WHERE e.lesson.id = :lessonId")
    fun findMaxOrderIndexByLessonId(lessonId: String): Int?

    fun countByLesson_Id(lessonId: String): Long

    /** The type as the database holds it now, whatever copy of the exercise the session has. Null when hidden. */
    @Query("SELECT e.type FROM Exercise e WHERE e.id = :exerciseId")
    fun findType(exerciseId: String): ExerciseType?

    /** Null when the exercise is hidden. */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.ExerciseTitlesRow(c.title, l.id, l.title, e.title) " +
            "FROM Exercise e JOIN e.lesson l JOIN l.module m JOIN m.course c WHERE e.id = :exerciseId"
    )
    fun findTitles(exerciseId: String): ExerciseTitlesRow?

    @Query("SELECT e FROM Exercise e WHERE e.lesson.module.course.id = :courseId")
    fun findByCourseId(courseId: String): List<Exercise>

    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.LessonCountRow(" +
                "e.lesson.module.course.id, e.lesson.id, COUNT(e)) " +
                "FROM Exercise e WHERE e.lesson.module.course.id IN :courseIds " +
                "GROUP BY e.lesson.module.course.id, e.lesson.id"
    )
    fun countPerLessonByCourseIds(courseIds: Collection<String>): List<LessonCountRow>

    // Each delete's first write: it holds the rows of the exercises it is about to hide, and answers their ids.
    // Whatever changes a question holds its exercise first, so a delete does too. Always in id order, so two
    // deletes over the same exercises wait for each other instead of deadlocking. `FOR NO KEY UPDATE` is the
    // lock the hide itself takes: it waits for `lockVisibleExercise` and `lockVisibleExerciseForUpdate`, and
    // not for a student's first save, whose new submission only refers to the exercise.

    /** Null when the exercise is already hidden, also by a delete this one waited for. */
    @Query(
        value = "SELECT id FROM exercises WHERE id = :exerciseId AND deleted_at IS NULL FOR NO KEY UPDATE",
        nativeQuery = true
    )
    fun lockForDelete(exerciseId: String): String?

    @Query(
        value = "SELECT id FROM exercises WHERE lesson_id = :lessonId AND deleted_at IS NULL " +
            "ORDER BY id FOR NO KEY UPDATE",
        nativeQuery = true
    )
    fun lockForDeleteByLessonId(lessonId: String): List<String>

    @Query(
        value = "SELECT id FROM exercises WHERE deleted_at IS NULL " +
            "AND lesson_id IN (SELECT id FROM lessons WHERE module_id = :moduleId) " +
            "ORDER BY id FOR NO KEY UPDATE",
        nativeQuery = true
    )
    fun lockForDeleteByModuleId(moduleId: String): List<String>

    @Query(
        value = "SELECT id FROM exercises WHERE deleted_at IS NULL AND lesson_id IN (" +
            "SELECT l.id FROM lessons l JOIN modules m ON l.module_id = m.id WHERE m.course_id = :courseId) " +
            "ORDER BY id FOR NO KEY UPDATE",
        nativeQuery = true
    )
    fun lockForDeleteByCourseId(courseId: String): List<String>

    /**
     * Hides the exercises a parent's delete holds, and no other: one created after the lock is not locked.
     * `NOW()` is the transaction's start, the same value the parent's own `@SQLDelete` writes, so one
     * timestamp finds the whole delete.
     */
    @Modifying
    @Query(
        "UPDATE exercises SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) WHERE id IN (:lockedIds)",
        nativeQuery = true
    )
    fun hideLocked(lockedIds: Collection<String>): Int
}

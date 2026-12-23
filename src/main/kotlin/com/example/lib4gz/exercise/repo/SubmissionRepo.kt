package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** Whose hand-in it is and of which exercise, read without loading the entity. */
data class SubmissionOwnerRow(val exerciseId: String, val userId: String)

@Repository
interface SubmissionRepo : JpaRepository<Submission, String> {

    fun findByExercise_Id(exerciseId: String): List<Submission>

    fun findByUser_Id(userId: String): List<Submission>

    fun findByExercise_IdAndUser_Id(exerciseId: String, userId: String): Submission?

    fun existsByExercise_IdAndUser_Id(exerciseId: String, userId: String): Boolean

    /** For taking [findForUpdate] with only a submission's id in hand. Hidden exercises are not left out. */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.SubmissionOwnerRow(s.exercise.id, s.user.id) " +
            "FROM Submission s WHERE s.id = :submissionId"
    )
    fun findOwner(submissionId: String): SubmissionOwnerRow?

    /**
     * The person's submission with its row write-locked until the transaction ends (`FOR NO KEY UPDATE`
     * on Postgres). Every write to a submission's answers or photos takes it, so two of them on one
     * submission run one after the other. Call it before anything loads this submission or one of its
     * answers in the same transaction: a row already loaded is returned as it was, not re-read.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM Submission s WHERE s.exercise.id = :exerciseId AND s.user.id = :userId")
    fun findForUpdate(exerciseId: String, userId: String): Submission?

    /**
     * Holds every hand-in of the exercise as [findForUpdate] holds one. An exercise that becomes multiple
     * choice takes it: a write that began under the old type holds only its submission.
     */
    @Query(
        value = "SELECT id FROM submissions WHERE exercise_id = :exerciseId ORDER BY id FOR NO KEY UPDATE",
        nativeQuery = true
    )
    fun lockByExerciseId(exerciseId: String): List<String>

    fun findByExercise_IdAndStatus(exerciseId: String, status: SubmissionStatus): List<Submission>

    fun findByUser_IdAndStatus(userId: String, status: SubmissionStatus): List<Submission>

    @Query("SELECT s FROM Submission s WHERE s.exercise.lesson.module.course.id = :courseId")
    fun findByCourseId(courseId: String): List<Submission>

    @Query("SELECT s FROM Submission s WHERE s.exercise.lesson.module.course.id = :courseId AND s.user.id = :userId")
    fun findByCourseIdAndUserId(courseId: String, userId: String): List<Submission>

    fun countByExercise_IdAndStatus(exerciseId: String, status: SubmissionStatus): Long

    // What a delete would hide, for the teacher's confirmation. Drafts count: they are student work
    // too. The join to the exercise carries its @Where, so already hidden exercises are left out.

    fun countByExercise_Id(exerciseId: String): Long

    @Query("SELECT COUNT(s) FROM Submission s WHERE s.exercise.lesson.id = :lessonId")
    fun countByLessonId(lessonId: String): Long

    @Query("SELECT COUNT(s) FROM Submission s WHERE s.exercise.lesson.module.id = :moduleId")
    fun countByModuleId(moduleId: String): Long

    /**
     * Batched lookups used by aggregate endpoints to avoid N+1 fan-out.
     */
    fun findByExercise_IdIn(exerciseIds: Collection<String>): List<Submission>

    fun findByExercise_IdInAndUser_Id(exerciseIds: Collection<String>, userId: String): List<Submission>

    @Query(
        "SELECT s FROM Submission s JOIN FETCH s.user WHERE s.exercise.id IN :exerciseIds"
    )
    fun findByExerciseIdInFetchUser(exerciseIds: Collection<String>): List<Submission>

    @Query("SELECT s FROM Submission s WHERE s.exercise.lesson.id = :lessonId")
    fun findByLessonId(lessonId: String): List<Submission>

    /**
     * Per-lesson count of the user's "done" exercises (one submission per
     * exercise per user is enforced by the unique constraint, so COUNT(s) is
     * the number of distinct exercises done in that lesson).
     */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.LessonCountRow(" +
                "s.exercise.lesson.module.course.id, s.exercise.lesson.id, COUNT(s)) " +
                "FROM Submission s WHERE s.user.id = :userId AND s.status IN :statuses " +
                "AND s.exercise.lesson.module.course.id IN :courseIds " +
                "GROUP BY s.exercise.lesson.module.course.id, s.exercise.lesson.id"
    )
    fun countDonePerLessonByCourseIds(
        courseIds: Collection<String>,
        userId: String,
        statuses: Collection<SubmissionStatus>
    ): List<LessonCountRow>
}
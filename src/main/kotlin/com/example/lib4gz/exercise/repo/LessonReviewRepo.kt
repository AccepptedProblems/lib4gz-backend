package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.LessonReview
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface LessonReviewRepo : JpaRepository<LessonReview, String> {

    /** The student's review in the lesson, with both people loaded. It checks no access. */
    @Query(
        "SELECT r FROM LessonReview r JOIN FETCH r.user JOIN FETCH r.writtenBy " +
            "WHERE r.lessonId = :lessonId AND r.user.id = :userId"
    )
    fun findForStudent(lessonId: String, userId: String): LessonReview?

    /**
     * The same row, locked until the transaction ends and read as it is after any write this waited on:
     * null when that write removed it. Locks nothing when there is no row.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM LessonReview r WHERE r.lessonId = :lessonId AND r.user.id = :userId")
    fun findForUpdate(lessonId: String, userId: String): LessonReview?

    /**
     * How many exercises of the lesson the person has work in with one of these statuses. The join to the
     * exercise carries its @Where, so a hidden exercise is not counted.
     */
    @Query(
        "SELECT COUNT(s) FROM Submission s JOIN s.exercise e " +
            "WHERE e.lesson.id = :lessonId AND s.user.id = :userId AND s.status IN :statuses"
    )
    fun countSubmissions(lessonId: String, userId: String, statuses: Collection<SubmissionStatus>): Long
}

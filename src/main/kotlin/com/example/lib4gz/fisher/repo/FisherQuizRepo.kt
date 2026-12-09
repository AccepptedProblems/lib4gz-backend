package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherQuiz
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface FisherQuizRepo : JpaRepository<FisherQuiz, String>, FisherQuizPageRepo {

    /** A course's shown quizzes, latest change first. */
    fun findByCourseIdOrderByUpdatedAtDesc(courseId: String): List<FisherQuiz>

    /** One shown quiz of the course, for a read. Takes no lock. */
    fun findByIdAndCourseId(id: String, courseId: String): FisherQuiz?

    /**
     * One shown quiz of the course, its row locked until the transaction ends. Every write to a quiz
     * or to its questions takes this first, so those writes run one after another. A quiz hidden by
     * a delete that commits while this waits is not found.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT q FROM FisherQuiz q WHERE q.id = :id AND q.courseId = :courseId")
    fun lockByIdAndCourseId(id: String, courseId: String): FisherQuiz?

    // `NOW()` is the transaction's start, the same value the course's own `@SQLDelete` writes.
    @Modifying
    @Query(
        "UPDATE fisher_quizzes SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE course_id = :courseId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByCourseId(courseId: String): Int
}

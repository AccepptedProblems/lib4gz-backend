package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.repo.ReviewReadRepo.Companion.HANDED_IN_WORK
import com.example.lib4gz.exercise.repo.ReviewReadRepo.Companion.NEEDS_MARK
import com.example.lib4gz.exercise.repo.ReviewReadRepo.Companion.VISIBLE_ANSWERS
import com.example.lib4gz.exercise.repo.ReviewReadRepo.Companion.WAITS
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Repository

/** Marks a whole lesson as reviewed, in native SQL. It checks no access: the service does. */
@Repository
class ReviewAllRepo(private val em: EntityManager) {

    /**
     * Holds the lesson's exercises, then its waiting hand-ins, until the transaction ends: the order every
     * write to an answer takes them in. Call it before [settle], whose own statement then sees what those
     * writes committed.
     */
    fun lock(lessonId: String) {
        em.createNativeQuery("SELECT id FROM exercises WHERE lesson_id = :lessonId AND deleted_at IS NULL ORDER BY id FOR SHARE")
            .setParameter("lessonId", lessonId)
            .resultList
        em.createNativeQuery(
            "SELECT s.id FROM $HANDED_IN_WORK WHERE l.id = :lessonId AND $WAITS ORDER BY s.id FOR NO KEY UPDATE OF s"
        )
            .setParameter("lessonId", lessonId)
            .resultList
    }

    /**
     * Every answer of the lesson that needs a mark stops needing one, and gets none: its `answered_at` turns
     * negative, see `StudentAnswer.answeredAt`. Answers how many students that moved. It writes past the
     * entity, so it sets `updated_at` as `StudentAnswer.preUpdate` does.
     */
    fun settle(lessonId: String, now: Long): Int =
        (em.createNativeQuery(
            "WITH settled AS (" +
                "UPDATE student_answers t SET answered_at = -t.answered_at, updated_at = GREATEST(:now, t.updated_at + 1) " +
                "WHERE t.id IN (SELECT sa.id FROM $HANDED_IN_WORK JOIN ($VISIBLE_ANSWERS) ON sa.submission_id = s.id " +
                "WHERE l.id = :lessonId AND $NEEDS_MARK) RETURNING t.submission_id) " +
                "SELECT COUNT(DISTINCT o.user_id) FROM settled JOIN submissions o ON o.id = settled.submission_id"
        )
            .setParameter("lessonId", lessonId)
            .setParameter("now", now)
            .singleResult as Number).toInt()
}

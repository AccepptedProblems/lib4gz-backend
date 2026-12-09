package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherQuiz
import jakarta.persistence.EntityManager

/** Sort values of the last quiz of a page: the next page starts after it. */
data class FisherQuizKey(val updatedAt: Long, val id: String)

interface FisherQuizPageRepo {

    /** A course's shown quizzes latest change first by (updatedAt, id). [after] null means the first page. */
    fun findPage(courseId: String, after: FisherQuizKey?, max: Int): List<FisherQuiz>
}

/** Spring Data picks this up by name as the implementation of [FisherQuizPageRepo]. */
class FisherQuizPageRepoImpl(private val em: EntityManager) : FisherQuizPageRepo {

    override fun findPage(courseId: String, after: FisherQuizKey?, max: Int): List<FisherQuiz> {
        val jpql = StringBuilder("SELECT q FROM FisherQuiz q WHERE q.courseId = :courseId")
        if (after != null) {
            jpql.append(" AND q.updatedAt <= :afterUpdatedAt AND (q.updatedAt < :afterUpdatedAt OR (q.updatedAt = :afterUpdatedAt AND q.id < :afterId))")
        }
        jpql.append(" ORDER BY q.updatedAt DESC, q.id DESC")

        val query = em.createQuery(jpql.toString(), FisherQuiz::class.java)
            .setParameter("courseId", courseId)
            .setMaxResults(max)
        if (after != null) {
            query.setParameter("afterUpdatedAt", after.updatedAt)
            query.setParameter("afterId", after.id)
        }
        return query.resultList
    }
}

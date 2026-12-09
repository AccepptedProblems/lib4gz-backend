package com.example.lib4gz.race.repo

import com.example.lib4gz.race.model.entity.RaceQuestion
import jakarta.persistence.EntityManager

/** Sort values of the last question of a page: the next page starts after it. */
data class RaceQuestionKey(val orderIndex: Int, val createdAt: Long, val id: String)

interface RaceQuestionPageRepo {

    /**
     * A course's shown questions by (orderIndex, createdAt, id) ascending, the order of the whole list.
     * [moduleId] null means every module of the course. [after] null means the first page.
     */
    fun findCoursePage(courseId: String, moduleId: String?, after: RaceQuestionKey?, max: Int): List<RaceQuestion>
}

/** Spring Data picks this up by name as the implementation of [RaceQuestionPageRepo]. */
class RaceQuestionPageRepoImpl(private val em: EntityManager) : RaceQuestionPageRepo {

    override fun findCoursePage(courseId: String, moduleId: String?, after: RaceQuestionKey?, max: Int): List<RaceQuestion> {
        // The entity's @Where adds `deleted_at IS NULL`, as it does for the whole list.
        val jpql = StringBuilder("SELECT q FROM RaceQuestion q WHERE q.courseId = :courseId")
        if (moduleId != null) jpql.append(" AND q.moduleId = :moduleId")
        if (after != null) {
            jpql.append(
                " AND q.orderIndex >= :afterOrder AND (q.orderIndex > :afterOrder" +
                    " OR (q.orderIndex = :afterOrder AND q.createdAt > :afterCreatedAt)" +
                    " OR (q.orderIndex = :afterOrder AND q.createdAt = :afterCreatedAt AND q.id > :afterId))"
            )
        }
        jpql.append(" ORDER BY q.orderIndex ASC, q.createdAt ASC, q.id ASC")

        val query = em.createQuery(jpql.toString(), RaceQuestion::class.java)
            .setParameter("courseId", courseId)
            .setMaxResults(max)
        if (moduleId != null) query.setParameter("moduleId", moduleId)
        if (after != null) {
            query.setParameter("afterOrder", after.orderIndex)
            query.setParameter("afterCreatedAt", after.createdAt)
            query.setParameter("afterId", after.id)
        }
        return query.resultList
    }
}

package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGameState
import jakarta.persistence.EntityManager

/** Sort values of the last game of a page: the next page starts after it. */
data class FisherFinishedKey(val finishedAt: Long, val id: String)

interface FisherGamePageRepo {

    /**
     * A course's finished games newest first by (finishedAt, id). [after] null means the first page.
     * The state predicate is the one of the partial index `fisher_games_course_id_finished_at_idx`.
     * A game with no finish time is never paged: nothing ties the column to the state, and such a row
     * would sort first and give a cursor that skips every game after it. Every game returned has one.
     */
    fun findFinishedPage(courseId: String, after: FisherFinishedKey?, max: Int): List<FisherGame>
}

/** Spring Data picks this up by name as the implementation of [FisherGamePageRepo]. */
class FisherGamePageRepoImpl(private val em: EntityManager) : FisherGamePageRepo {

    override fun findFinishedPage(courseId: String, after: FisherFinishedKey?, max: Int): List<FisherGame> {
        val jpql = StringBuilder("SELECT g FROM FisherGame g WHERE g.courseId = :courseId AND g.state = :state AND g.finishedAt IS NOT NULL")
        if (after != null) {
            jpql.append(" AND g.finishedAt <= :afterFinishedAt AND (g.finishedAt < :afterFinishedAt OR (g.finishedAt = :afterFinishedAt AND g.id < :afterId))")
        }
        jpql.append(" ORDER BY g.finishedAt DESC, g.id DESC")

        val query = em.createQuery(jpql.toString(), FisherGame::class.java)
            .setParameter("courseId", courseId)
            .setParameter("state", FisherGameState.FINISHED)
            .setMaxResults(max)
        if (after != null) {
            query.setParameter("afterFinishedAt", after.finishedAt)
            query.setParameter("afterId", after.id)
        }
        return query.resultList
    }
}

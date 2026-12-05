package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherGamePlayer
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface FisherGamePlayerRepo : JpaRepository<FisherGamePlayer, String> {

    fun findByGameIdOrderBySlotAsc(gameId: String): List<FisherGamePlayer>

    /** The rows of a finished game that rank, in place order. */
    fun findByGameIdAndPlaceIsNotNullOrderByPlaceAsc(gameId: String): List<FisherGamePlayer>

    /** `[gameId, count]` of the rows that rank, for each of [gameIds] with at least one. */
    @Query(
        "SELECT p.gameId, COUNT(p) FROM FisherGamePlayer p WHERE p.gameId IN :gameIds AND p.place IS NOT NULL GROUP BY p.gameId"
    )
    fun countRanked(gameIds: Collection<String>): List<Array<Any>>

    /** The look of [userId]'s latest player row in [courseId], or null when they have none. */
    @Query(
        "SELECT look FROM fisher_game_players WHERE user_id = :userId AND course_id = :courseId " +
            "ORDER BY joined_at DESC, id DESC LIMIT 1",
        nativeQuery = true
    )
    fun latestLook(userId: String, courseId: String): String?
}

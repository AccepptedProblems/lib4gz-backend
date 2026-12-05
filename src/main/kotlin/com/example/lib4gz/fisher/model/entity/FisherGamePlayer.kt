package com.example.lib4gz.fisher.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** One player of one game, written at join. A watching host has none. Never deleted. */
@Entity
@Table(name = "fisher_game_players")
data class FisherGamePlayer(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("fgp"),

    @Column(name = "game_id", nullable = false, length = 50)
    val gameId: String,

    @Column(name = "user_id", nullable = false, length = 50)
    val userId: String,

    @Column(name = "course_id", nullable = false, length = 50)
    val courseId: String,

    /** A fish id, such as `tangerine`. The ids are settings: no enum and no check constraint. */
    @Column(nullable = false, length = 50)
    var look: String,

    /** Join order, 0 to 29. */
    @Column(nullable = false)
    val slot: Int,

    @Column(nullable = false)
    var points: Int = 0,

    @Column(nullable = false)
    var streak: Int = 0,

    /** Total elapsed milliseconds over right answers: the ranking's tie-break. */
    @Column(name = "right_ms", nullable = false)
    var rightMs: Long = 0,

    /** No answer to the last hook question ended. */
    @Column(nullable = false)
    var slimed: Boolean = false,

    @Column(name = "joined_at", nullable = false, updatable = false)
    val joinedAt: Long = Instant.now().toEpochMilli(),

    /** Final place, 1 first; null until the game is `FINISHED`. */
    @Column
    var place: Int? = null
)

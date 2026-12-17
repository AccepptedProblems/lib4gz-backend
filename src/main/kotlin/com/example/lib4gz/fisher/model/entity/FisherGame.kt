package com.example.lib4gz.fisher.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/** One room, from its lobby to its end. Never deleted. */
@Entity
@Table(name = "fisher_games")
data class FisherGame(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("fgm"),

    @Column(name = "course_id", nullable = false, length = 50)
    val courseId: String,

    /** Still set after the quiz is soft-deleted. */
    @Column(name = "quiz_id", nullable = false, length = 50)
    val quizId: String,

    @Column(name = "quiz_title", nullable = false, columnDefinition = "TEXT")
    val quizTitle: String,

    @Column(name = "host_id", nullable = false, length = 50)
    val hostId: String,

    @Column(name = "host_plays", nullable = false)
    var hostPlays: Boolean = false,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var state: FisherGameState = FisherGameState.LOBBY,

    /** The quiz's questions in play order, copied at Start; null before it. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    var questions: List<FisherGameQuestion>? = null,

    /** Questions ended and saved; the next question to open is `questions[questionsDone]`. */
    @Column(name = "questions_done", nullable = false)
    var questionsDone: Int = 0,

    @Column(name = "opened_at", nullable = false, updatable = false)
    val openedAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "last_activity_at", nullable = false)
    var lastActivityAt: Long = openedAt,

    @Column(name = "started_at")
    var startedAt: Long? = null,

    @Column(name = "finished_at")
    var finishedAt: Long? = null,

    @Column(name = "ended_early", nullable = false)
    var endedEarly: Boolean = false,

    /** The live server running the game; null until one takes it. */
    @Column(name = "server_name", length = 50)
    var serverName: String? = null,

    /** Raised by a takeover and by a close over REST. Not a JPA `@Version`. */
    @Column(name = "server_counter", nullable = false)
    var serverCounter: Int = 0,

    /** The fastest right answer of the last question ended: the rainbow of the next one. */
    @Column(name = "fastest_user_id", length = 50)
    var fastestUserId: String? = null,

    /** True only when the host's Close room over REST ended the game. Never set by expiry or a course delete. */
    @Column(name = "closed_by_host", nullable = false)
    var closedByHost: Boolean = false
)

enum class FisherGameState {
    LOBBY,
    RUNNING,
    FINISHED,
    CLOSED
}

/** A question as copied into a game at Start. `id` is the quiz question's id. */
data class FisherGameQuestion(
    val id: String,
    val kind: FisherQuestionKind,
    val content: String,
    val options: List<String> = emptyList(),
    val correctIndex: Int? = null,
    val accepted: List<String> = emptyList(),
    val seconds: Int
)

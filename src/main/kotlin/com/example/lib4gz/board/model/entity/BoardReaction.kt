package com.example.lib4gz.board.model.entity

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import java.time.Instant

/**
 * One person's reaction on a note or on a comment: exactly one of [noteId] and [commentId] is set.
 * Hard-deleted. The database keeps one row per target, person and emoji.
 * A plain class, not a data class: a generated toString or equals would read through the lazy user.
 */
@Entity
@Table(
    name = "board_reactions",
    uniqueConstraints = [
        UniqueConstraint(columnNames = ["note_id", "user_id", "emoji"]),
        UniqueConstraint(columnNames = ["comment_id", "user_id", "emoji"])
    ]
)
class BoardReaction(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("brc"),

    @Column(name = "note_id", updatable = false, length = 50)
    val noteId: String? = null,

    @Column(name = "comment_id", updatable = false, length = 50)
    val commentId: String? = null,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false, updatable = false)
    val user: User,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    val emoji: BoardEmoji,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Long = Instant.now().toEpochMilli()
)

/** `board_reactions_emoji_check` lists the same names. */
enum class BoardEmoji {
    LIKE,
    LOVE,
    LAUGH,
    WOW,
    SAD,
    THINK
}

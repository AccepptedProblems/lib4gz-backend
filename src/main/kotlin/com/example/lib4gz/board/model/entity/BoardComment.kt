package com.example.lib4gz.board.model.entity

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import java.time.Instant

/**
 * A comment under a note. Hard-deleted, by its own delete or by the database with its note.
 * A plain class, not a data class: a generated toString or equals would read through the lazy author.
 */
@Entity
@Table(name = "board_comments")
class BoardComment(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("bcm"),

    @Column(name = "note_id", nullable = false, updatable = false, length = 50)
    val noteId: String,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "author_id", nullable = false, updatable = false)
    val author: User,

    /** The author's markdown as typed. */
    @Column(nullable = false, columnDefinition = "TEXT")
    var content: String,

    /**
     * The comment this one answers. The database sets it null when that comment is deleted; never
     * updated from here, or an edit could write a deleted id back.
     */
    @Column(name = "reply_to_id", updatable = false, length = 50)
    val replyToId: String? = null,

    /** Stays true when [replyToId] turns null: the original was deleted. */
    @Column(name = "is_reply", nullable = false, updatable = false)
    val isReply: Boolean = replyToId != null,

    /** Epoch ms of the last edit; null is never. */
    @Column(name = "edited_at")
    var editedAt: Long? = null,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Long = Instant.now().toEpochMilli()
) {
    @PreUpdate
    fun preUpdate() {
        updatedAt = Instant.now().toEpochMilli()
    }
}

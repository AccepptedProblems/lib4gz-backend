package com.example.lib4gz.board.model.entity

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import org.hibernate.annotations.DynamicUpdate
import java.time.Instant

/** What an opened note shows beside its face, whether it comes from the entity or from a row of a page. */
interface BoardNoteText {
    val id: String
    val lessonId: String

    /** The author's markdown as typed. */
    val content: String

    /** Epoch ms of the last edit; null is never. A move is not an edit. */
    val editedAt: Long?
}

/**
 * A note pinned on a lesson's board. Hard-deleted; the database removes what hangs off it.
 * An update writes only the columns it changed, so a move never writes an old text back.
 * A plain class, not a data class: a generated toString or equals would read through the lazy author.
 */
@Entity
@Table(name = "board_notes")
@DynamicUpdate
class BoardNote(
    @Id
    @Column(length = 50)
    override val id: String = IdGenerator.generate("bnt"),

    @Column(name = "lesson_id", nullable = false, updatable = false, length = 50)
    override val lessonId: String,

    @Column(name = "course_id", nullable = false, updatable = false, length = 50)
    val courseId: String,

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "author_id", nullable = false, updatable = false)
    val author: User,

    /** The note's centre. */
    @Column(nullable = false)
    var x: Int,

    @Column(nullable = false)
    var y: Int,

    /** Degrees. Never changes after the pin. */
    @Column(nullable = false, updatable = false)
    val tilt: Double,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var color: BoardColor,

    @Column(nullable = false, columnDefinition = "TEXT")
    override var content: String,

    @Column(name = "edited_at")
    override var editedAt: Long? = null,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Long = Instant.now().toEpochMilli()
) : BoardNoteText {
    @PreUpdate
    fun preUpdate() {
        updatedAt = Instant.now().toEpochMilli()
    }
}

/** `board_notes_color_check` lists the same names. */
enum class BoardColor {
    YELLOW,
    PINK,
    BLUE,
    GREEN,
    ORANGE
}

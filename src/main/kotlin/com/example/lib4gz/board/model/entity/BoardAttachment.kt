package com.example.lib4gz.board.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import org.hibernate.annotations.DynamicUpdate
import java.time.Instant

/**
 * A picture of the board. It sits on a note, on a comment, or on neither: just uploaded, or its parent
 * is gone. The database clears [noteId] and [commentId] when the parent is deleted, so an update writes
 * only the columns it changed and never a deleted id back.
 * Hard-deleted, only after its object in storage is gone.
 */
@Entity
@Table(name = "board_attachments")
@DynamicUpdate
class BoardAttachment(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("bat"),

    @Column(name = "uploader_id", nullable = false, updatable = false, length = 50)
    val uploaderId: String,

    /** A plain id with no foreign key: a lesson delete must leave the row. */
    @Column(name = "lesson_id", nullable = false, updatable = false, length = 50)
    val lessonId: String,

    @Column(name = "note_id", length = 50)
    var noteId: String? = null,

    @Column(name = "comment_id", length = 50)
    var commentId: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: BoardAttachmentStatus = BoardAttachmentStatus.PENDING,

    @Column(name = "object_key", nullable = false, updatable = false, unique = true, length = 300)
    val objectKey: String,

    @Column(name = "content_type", nullable = false, updatable = false, length = 100)
    val contentType: String,

    @Column(name = "size_bytes", nullable = false, updatable = false)
    val sizeBytes: Long,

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

/**
 * PENDING until a note or comment takes it, READY once one has, DELETING until its object in storage
 * is gone. `board_attachments_status_check` lists the same names.
 */
enum class BoardAttachmentStatus {
    PENDING,
    READY,
    DELETING
}

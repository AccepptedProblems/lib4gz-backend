package com.example.lib4gz.board.repo

import com.example.lib4gz.board.model.entity.BoardAttachment
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** A picture as a read shows it. [targetId] is the note or the comment it sits on. */
data class BoardPictureRow(
    val id: String,
    val targetId: String,
    val objectKey: String,
    val contentType: String,
    val sizeBytes: Long,
    val createdAt: Long
)

/** A DELETING picture as the sweep needs it. */
data class LoosePictureRow(val id: String, val objectKey: String)

/** Checks no access. A target is the id of a note or of a comment: no two rows of the database share an id. */
@Repository
interface BoardAttachmentRepo : JpaRepository<BoardAttachment, String> {

    /** The pictures sitting on these, oldest first, in one statement. One with no parent matches no target. */
    @Query(
        "SELECT new com.example.lib4gz.board.repo.BoardPictureRow(" +
            "a.id, COALESCE(a.noteId, a.commentId), a.objectKey, a.contentType, a.sizeBytes, a.createdAt) " +
            "FROM BoardAttachment a WHERE (a.noteId IN :targetIds OR a.commentId IN :targetIds) " +
            "AND a.status = com.example.lib4gz.board.model.entity.BoardAttachmentStatus.READY ORDER BY a.createdAt, a.id"
    )
    fun findShown(targetIds: Collection<String>): List<BoardPictureRow>

    /**
     * The pictures a write names and those its target has, locked until the transaction ends, in id order so
     * that two writes naming the same ones cannot deadlock. Load no picture before it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM BoardAttachment a WHERE a.id IN :ids OR a.noteId = :targetId OR a.commentId = :targetId ORDER BY a.id")
    fun lockForWrite(ids: Collection<String>, targetId: String): List<BoardAttachment>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM BoardAttachment a WHERE a.id = :id")
    fun lockById(id: String): BoardAttachment?

    /**
     * The sweep's one rule: up to [limit] pictures with no parent turn DELETING, a PENDING one only when it
     * last changed before [cutoff]. It passes over a row a write holds, so it never waits for one, and a row a
     * write has just taken is read again and no longer matches.
     */
    @Modifying
    @Query(
        value = """
            WITH loose AS (
                SELECT id FROM board_attachments
                WHERE note_id IS NULL AND comment_id IS NULL
                  AND (status = 'READY' OR (status = 'PENDING' AND updated_at < :cutoff))
                ORDER BY updated_at, id LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            UPDATE board_attachments a SET status = 'DELETING', updated_at = :now FROM loose WHERE a.id = loose.id""",
        nativeQuery = true
    )
    fun markLooseDeleting(cutoff: Long, now: Long, limit: Int): Int

    /** DELETING rows for the sweep, oldest first. */
    @Query(
        "SELECT new com.example.lib4gz.board.repo.LoosePictureRow(a.id, a.objectKey) FROM BoardAttachment a " +
            "WHERE a.status = com.example.lib4gz.board.model.entity.BoardAttachmentStatus.DELETING ORDER BY a.updatedAt, a.id"
    )
    fun findDeleting(limit: Limit): List<LoosePictureRow>

    /** Deletes the rows named whose objects are gone. Only DELETING rows. */
    @Modifying
    @Query(
        "DELETE FROM BoardAttachment a WHERE a.id IN :ids " +
            "AND a.status = com.example.lib4gz.board.model.entity.BoardAttachmentStatus.DELETING"
    )
    fun deleteDeletingIn(ids: Collection<String>): Int
}

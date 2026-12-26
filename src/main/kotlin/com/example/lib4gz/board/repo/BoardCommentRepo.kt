package com.example.lib4gz.board.repo

import com.example.lib4gz.board.model.entity.BoardComment
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** One comment with its author and the comment it answers. It reads the people's columns one by one: never the email. */
data class BoardCommentRow(
    val id: String,
    val noteId: String,
    val authorId: String,
    val authorName: String,
    val authorUsername: String,
    val authorAvatarUrl: String?,
    val content: String,
    val isReply: Boolean,
    /** Null, as are the five below, when the comment answers none or the one it answered is gone. */
    val replyToId: String?,
    val replyAuthorId: String?,
    val replyAuthorName: String?,
    val replyAuthorUsername: String?,
    val replyAuthorAvatarUrl: String?,
    val replyContent: String?,
    val editedAt: Long?,
    val createdAt: Long
)

private const val ROW =
    "SELECT new com.example.lib4gz.board.repo.BoardCommentRow(" +
        "c.id, c.noteId, a.id, a.name, a.username, a.avatarUrl, c.content, c.isReply, " +
        "o.id, oa.id, oa.name, oa.username, oa.avatarUrl, o.content, c.editedAt, c.createdAt) " +
        "FROM BoardComment c JOIN c.author a LEFT JOIN BoardComment o ON o.id = c.replyToId LEFT JOIN o.author oa "

private const val NEWEST_FIRST = "ORDER BY c.createdAt DESC, c.id DESC"

/** Checks no access. */
@Repository
interface BoardCommentRepo : JpaRepository<BoardComment, String> {

    @Query("$ROW WHERE c.noteId = :noteId $NEWEST_FIRST")
    fun findNewest(noteId: String, limit: Limit): List<BoardCommentRow>

    /** The same, starting after the comment these two values belong to, whether or not it is still there. */
    @Query(
        "$ROW WHERE c.noteId = :noteId AND c.createdAt <= :createdAt " +
            "AND (c.createdAt < :createdAt OR c.id < :id) $NEWEST_FIRST"
    )
    fun findOlder(noteId: String, createdAt: Long, id: String, limit: Limit): List<BoardCommentRow>

    @Query("$ROW WHERE c.id = :commentId")
    fun findRow(commentId: String): BoardCommentRow?

    @Query("SELECT c.noteId FROM BoardComment c WHERE c.id = :commentId")
    fun findNoteId(commentId: String): String?

    /** The comment, locked until the transaction ends; null when a delete this waited for took it. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM BoardComment c WHERE c.id = :commentId")
    fun lockById(commentId: String): BoardComment?
}

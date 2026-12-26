package com.example.lib4gz.board.model.mapper

import com.example.lib4gz.board.model.entity.BoardNoteText
import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.model.payload.BoardNoteFace
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.BoardQuote
import com.example.lib4gz.board.model.payload.BoardReactionSummary
import com.example.lib4gz.board.repo.BoardCommentRow
import com.example.lib4gz.board.repo.BoardFaceRow
import com.example.lib4gz.board.repo.BoardPersonRow
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import org.springframework.stereotype.Component

@Component
class BoardMapper {

    fun toFace(row: BoardFaceRow) = BoardNoteFace(
        id = row.id,
        x = row.x,
        y = row.y,
        tilt = row.tilt,
        color = row.color,
        author = person(row.authorId, row.authorName, row.authorUsername, row.authorAvatarUrl),
        reactionCount = row.reactionCount.toInt(),
        commentCount = row.commentCount.toInt(),
        createdAt = row.createdAt
    )

    /** The flags are the caller's: the author edits and moves, the author or a teacher deletes. */
    fun toResponse(
        face: BoardNoteFace,
        note: BoardNoteText,
        mentions: List<BoardPerson>,
        attachments: List<AttachmentResponse>,
        reactions: List<BoardReactionSummary>,
        callerId: String,
        callerIsTeacher: Boolean
    ): BoardNoteResponse {
        val isAuthor = face.author.id == callerId
        return BoardNoteResponse(
            id = face.id,
            x = face.x,
            y = face.y,
            tilt = face.tilt,
            color = face.color,
            author = face.author,
            reactionCount = face.reactionCount,
            commentCount = face.commentCount,
            createdAt = face.createdAt,
            lessonId = note.lessonId,
            content = note.content,
            mentions = mentions,
            attachments = attachments,
            reactions = reactions,
            editedAt = note.editedAt,
            canEdit = isAuthor,
            canDelete = isAuthor || callerIsTeacher,
            canMove = isAuthor
        )
    }

    /** The author edits; the author or a teacher deletes. */
    fun toResponse(
        row: BoardCommentRow,
        excerpt: String?,
        mentions: List<BoardPerson>,
        attachments: List<AttachmentResponse>,
        reactions: List<BoardReactionSummary>,
        callerId: String,
        callerIsTeacher: Boolean
    ): BoardCommentResponse {
        val isAuthor = row.authorId == callerId
        return BoardCommentResponse(
            id = row.id,
            noteId = row.noteId,
            author = person(row.authorId, row.authorName, row.authorUsername, row.authorAvatarUrl),
            content = row.content,
            mentions = mentions,
            attachments = attachments,
            reactions = reactions,
            replyTo = excerpt?.let {
                BoardQuote(
                    row.replyToId!!,
                    person(row.replyAuthorId!!, row.replyAuthorName!!, row.replyAuthorUsername!!, row.replyAuthorAvatarUrl),
                    it
                )
            },
            replyToDeleted = row.isReply && row.replyToId == null,
            editedAt = row.editedAt,
            createdAt = row.createdAt,
            canEdit = isAuthor,
            canDelete = isAuthor || callerIsTeacher
        )
    }

    fun toPerson(row: BoardPersonRow) = person(row.id, row.name, row.username, row.avatarUrl)

    private fun person(id: String, name: String, username: String, avatarUrl: String?) =
        BoardPerson(id, name.ifBlank { username }, avatarUrl)
}

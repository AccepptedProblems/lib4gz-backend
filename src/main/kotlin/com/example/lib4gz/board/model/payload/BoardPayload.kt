package com.example.lib4gz.board.model.payload

import com.example.lib4gz.board.model.entity.BoardColor
import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.databind.annotation.JsonDeserialize

/** A person as classmates see them. No email: use this in every board payload, never `UserSummary`. */
data class BoardPerson(
    val id: String,
    val name: String,
    val avatarUrl: String?
)

/** One lesson's board. Sizes are in the board's own points; a note is named by its centre. */
data class BoardResponse(
    val width: Int,
    val height: Int,
    val noteSize: Int,
    val gap: Int,
    val maxNotes: Int,
    /** Does not bind a teacher of the course. */
    val maxNotesPerPerson: Int,
    val myNoteCount: Int,
    val notes: List<BoardNoteFace>
)

/** A note as it lies on the board. */
data class BoardNoteFace(
    val id: String,
    val x: Int,
    val y: Int,
    val tilt: Double,
    val color: BoardColor,
    val author: BoardPerson,
    val reactionCount: Int,
    val commentCount: Int,
    val createdAt: Long
)

/** A note opened: its face, and what the post under it shows the caller. */
data class BoardNoteResponse(
    val id: String,
    val x: Int,
    val y: Int,
    val tilt: Double,
    val color: BoardColor,
    val author: BoardPerson,
    val reactionCount: Int,
    val commentCount: Int,
    val createdAt: Long,
    val lessonId: String,
    /** Markdown as typed. */
    val content: String,
    /** The people [content] names. */
    val mentions: List<BoardPerson>,
    val attachments: List<AttachmentResponse>,
    val reactions: List<BoardReactionSummary>,
    /** Null is never. A move is not an edit. */
    val editedAt: Long?,
    val canEdit: Boolean,
    val canDelete: Boolean,
    val canMove: Boolean
)

/** A note among those of its whole course, with the title of the lesson whose board it lies on. */
data class BoardCourseNoteResponse(
    val note: BoardNoteResponse,
    val lessonTitle: String
)

/** One emoji on a note or a comment. [people] names the first 20 who chose it; [count] counts all. */
data class BoardReactionSummary(
    val emoji: BoardEmoji,
    val count: Int,
    val mine: Boolean,
    val people: List<BoardPerson>
)

/** One comment under a note. */
data class BoardCommentResponse(
    val id: String,
    val noteId: String,
    val author: BoardPerson,
    /** Markdown as typed. */
    val content: String,
    /** The people [content] names, and those the excerpt of [replyTo] names. */
    val mentions: List<BoardPerson>,
    val attachments: List<AttachmentResponse>,
    val reactions: List<BoardReactionSummary>,
    /** Null when this answers no comment, and when the one it answered is gone. */
    val replyTo: BoardQuote?,
    /** This answered a comment that is gone. */
    val replyToDeleted: Boolean,
    /** Null is never. */
    val editedAt: Long?,
    val createdAt: Long,
    val canEdit: Boolean,
    val canDelete: Boolean
)

/** The comment a reply answers. [excerpt] is the start of its markdown. */
data class BoardQuote(
    val id: String,
    val author: BoardPerson,
    val excerpt: String
)

data class PinNoteRequest(
    @JsonDeserialize(using = WholeNumber::class)
    val x: Int,
    @JsonDeserialize(using = WholeNumber::class)
    val y: Int,
    @JsonDeserialize(using = ColorName::class)
    val color: BoardColor,
    @JsonDeserialize(using = PlainText::class)
    val content: String,
    @JsonDeserialize(contentUsing = PlainText::class)
    @JsonSetter(contentNulls = Nulls.FAIL)
    val attachmentIds: List<String> = emptyList()
)

data class MoveNoteRequest(
    @JsonDeserialize(using = WholeNumber::class)
    val x: Int,
    @JsonDeserialize(using = WholeNumber::class)
    val y: Int
)

data class EditNoteRequest(
    @JsonDeserialize(using = PlainText::class)
    val content: String,
    @JsonDeserialize(using = ColorName::class)
    val color: BoardColor,
    /** Every picture the note is to have. Null leaves them as they are. */
    @JsonDeserialize(contentUsing = PlainText::class)
    @JsonSetter(contentNulls = Nulls.FAIL)
    val attachmentIds: List<String>? = null
)

data class AddCommentRequest(
    @JsonDeserialize(using = PlainText::class)
    val content: String,
    /** A comment of the same note. */
    @JsonDeserialize(using = PlainText::class)
    val replyToId: String? = null,
    @JsonDeserialize(contentUsing = PlainText::class)
    @JsonSetter(contentNulls = Nulls.FAIL)
    val attachmentIds: List<String> = emptyList()
)

data class EditCommentRequest(
    @JsonDeserialize(using = PlainText::class)
    val content: String,
    /** Every picture the comment is to have. Null leaves them as they are. */
    @JsonDeserialize(contentUsing = PlainText::class)
    @JsonSetter(contentNulls = Nulls.FAIL)
    val attachmentIds: List<String>? = null
)

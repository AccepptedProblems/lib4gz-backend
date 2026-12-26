package com.example.lib4gz.board.service

import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import org.springframework.stereotype.Component

/** The pictures on notes and comments. Blocking, and called inside the caller's transaction. */
@Component
class BoardPictures(
    private val boardAttachmentRepo: BoardAttachmentRepo,
    private val attachmentMapper: AttachmentMapper,
    private val storage: ObjectStorage
) {

    /** By note or comment, oldest first. One statement for any number of them; none while storage is off. */
    fun of(targetIds: Collection<String>): Map<String, List<AttachmentResponse>> {
        if (targetIds.isEmpty() || !storage.enabled) return emptyMap()
        return boardAttachmentRepo.findShown(targetIds).groupBy({ it.targetId }) {
            attachmentMapper.signed(it.id, AttachmentKind.IMAGE, it.contentType, it.sizeBytes, it.objectKey, it.createdAt)
        }
    }

    /**
     * Makes [ids] the pictures of the note, for its author; null leaves them as they are. Answers whether they
     * changed. Call it with the lesson's lock held.
     */
    fun putOnNote(noteId: String, ids: List<String>?, member: BoardMember): Boolean = put(noteId, ids, member) { this.noteId = it }

    /** [putOnNote] for a comment. Call it with the comment locked, or its note held when the comment is new. */
    fun putOnComment(commentId: String, ids: List<String>?, member: BoardMember): Boolean =
        put(commentId, ids, member) { this.commentId = it }

    private fun put(targetId: String, ids: List<String>?, member: BoardMember, setParent: BoardAttachment.(String?) -> Unit): Boolean {
        val wanted = ids?.toSet() ?: return false
        if (wanted.size > MAX) throw BadRequestException(TOO_MANY)
        // No read shows a picture while storage is off, so an empty list from an edit box means nothing then.
        if (wanted.isEmpty() && !storage.enabled) return false
        // Postgres takes no NUL in a parameter, and no id holds one.
        if (wanted.any { it.contains('\u0000') }) throw BadRequestException(NOT_THERE)

        val (named, dropped) = boardAttachmentRepo.lockForWrite(wanted, targetId).partition { it.id in wanted }
        val added = named.filterNot { it.noteId == targetId || it.commentId == targetId }
        // Under the lock: the sweep either turned the row DELETING before this, or finds it READY after.
        if (named.size < wanted.size || !added.all { it.isFreeFor(member) }) throw BadRequestException(NOT_THERE)
        added.forEach {
            it.setParent(targetId)
            it.status = BoardAttachmentStatus.READY
        }
        dropped.forEach { it.setParent(null) }
        return added.isNotEmpty() || dropped.isNotEmpty()
    }

    private fun BoardAttachment.isFreeFor(member: BoardMember) =
        status == BoardAttachmentStatus.PENDING && uploaderId == member.userId && lessonId == member.lessonId &&
            noteId == null && commentId == null

    companion object {
        /** On one note, and on one comment. */
        const val MAX = 4

        const val TOO_MANY = "You can add up to $MAX pictures."
        const val NOT_THERE = "One of the pictures is no longer there. Remove it and add it again."
    }
}

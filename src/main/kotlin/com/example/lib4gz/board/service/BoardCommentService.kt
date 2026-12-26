package com.example.lib4gz.board.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.model.entity.BoardComment
import com.example.lib4gz.board.model.payload.AddCommentRequest
import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.model.payload.EditCommentRequest
import com.example.lib4gz.board.repo.BoardCommentRepo
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import jakarta.persistence.EntityManager
import org.springframework.data.domain.Limit
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Instant

interface BoardCommentService {

    /** The comments of a note, newest first. [limit] and [cursor] are the raw query text. */
    fun pageComments(noteId: String, userId: String, limit: String?, cursor: String?): Mono<CursorPage<BoardCommentResponse>>

    fun addComment(noteId: String, userId: String, request: AddCommentRequest): Mono<BoardCommentResponse>

    /** The author only. */
    fun editComment(commentId: String, userId: String, request: EditCommentRequest): Mono<BoardCommentResponse>

    /** The author, or a teacher of the course. */
    fun deleteComment(commentId: String, userId: String): Mono<Void>
}

/**
 * The comments under a note. No write here takes the lesson's lock, so a class comments at once. An add and
 * a delete hold the note against its own delete before they touch a comment, and an edit and a delete then
 * lock the comment. Nothing here is `@Transactional`.
 */
@Service
class BoardCommentServiceImpl(
    private val boardAccess: BoardAccess,
    private val boardNoteRepo: BoardNoteRepo,
    private val boardCommentRepo: BoardCommentRepo,
    private val userRepo: UserRepo,
    private val boardPostReader: BoardPostReader,
    private val boardTextRules: BoardTextRules,
    private val boardPictures: BoardPictures,
    private val boardNotices: BoardNotices,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager
) : BoardCommentService {

    override fun pageComments(
        noteId: String,
        userId: String,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<BoardCommentResponse>> = inTransaction {
        val member = boardAccess.ofLessonOfNote(noteId, userId)
        val size = PageLimit.of(limit, PAGE)
        val after = Cursor.decode(cursor, 2)
        val rows = if (after == null) boardCommentRepo.findNewest(noteId, Limit.of(size + 1))
        else boardCommentRepo.findOlder(noteId, Cursor.long(after[0]), after[1], Limit.of(size + 1))
        val page = cursorPageOf(rows, size, { Cursor.encode(it.createdAt, it.id) }) { it }
        CursorPage(boardPostReader.comments(page.items, member), page.nextCursor)
    }

    override fun addComment(noteId: String, userId: String, request: AddCommentRequest): Mono<BoardCommentResponse> = inTransactionThenTell {
        val member = boardAccess.ofLessonOfNote(noteId, userId)
        boardTextRules.checkComment(request.content, member.courseId)
        boardNoteRepo.holdNote(noteId) ?: throw BoardAccess.removed()
        request.replyToId?.let { requireUnder(noteId, it) }

        val comment = BoardComment(
            noteId = noteId,
            author = userRepo.getReferenceById(userId),
            content = request.content,
            replyToId = request.replyToId
        )
        boardPictures.putOnComment(comment.id, request.attachmentIds, member)
        entityManager.persist(comment)
        // Through the repository, which turns a broken foreign key into Spring's exception.
        boardCommentRepo.flush()
        val response = boardPostReader.comment(comment.id, member)
        response to boardNotices.ofNewComment(response, member)
    }

    override fun editComment(commentId: String, userId: String, request: EditCommentRequest): Mono<BoardCommentResponse> = inTransactionThenTell {
        val member = boardAccess.ofLessonOfComment(commentId, userId)
        val comment = lockComment(commentId)
        if (comment.author.id != userId) throw UnauthorizedException(AUTHOR_EDITS)
        val old = comment.content
        boardTextRules.checkComment(request.content, member.courseId, old)
        val newPictures = boardPictures.putOnComment(commentId, request.attachmentIds, member)
        if (newPictures || comment.content != request.content) {
            comment.content = request.content
            comment.editedAt = Instant.now().toEpochMilli()
        }
        val response = boardPostReader.comment(commentId, member)
        response to boardNotices.ofCommentEdit(response, member, old)
    }

    override fun deleteComment(commentId: String, userId: String): Mono<Void> = inTransaction {
        val member = boardAccess.ofLessonOfComment(commentId, userId)
        // Without it, a delete of the note and this one could each hold a comment the other waits for: a
        // reply's row is written when its original goes.
        boardNoteRepo.holdNoteOfComment(commentId) ?: throw BoardAccess.removed()
        val comment = lockComment(commentId)
        if (comment.author.id != userId && !member.isTeacher) throw UnauthorizedException(AUTHOR_OR_TEACHER_DELETES)
        boardCommentRepo.delete(comment)
    }.then()

    private fun <T : Any> inTransaction(work: () -> T): Mono<T> =
        Mono.fromCallable { transactionTemplate.underNote(work) }.subscribeOn(Schedulers.boundedElastic())

    /** One transaction, then, once it has committed, the lines of the bell it leaves. */
    private fun <T : Any> inTransactionThenTell(work: () -> Pair<T, BoardNotice?>): Mono<T> = Mono.fromCallable {
        val (answer, notice) = transactionTemplate.underNote(work)
        boardNotices.tell(notice)
        answer
    }.subscribeOn(Schedulers.boundedElastic())

    private fun lockComment(commentId: String): BoardComment =
        boardCommentRepo.lockById(commentId) ?: throw BoardAccess.removed()

    private fun requireUnder(noteId: String, replyToId: String) {
        // Postgres takes no NUL in a parameter, and no id holds one.
        val under = if (replyToId.contains('\u0000')) null else boardCommentRepo.findNoteId(replyToId)
        if (under == null) throw BoardAccess.removed()
        if (under != noteId) throw BadRequestException(REPLY_ELSEWHERE)
    }

    companion object {
        /** Comments of a call without `limit`. */
        const val PAGE = 50

        const val REPLY_ELSEWHERE = "You can only reply to a comment under the same note."
        const val AUTHOR_EDITS = "Only the person who wrote this comment can edit it."
        const val AUTHOR_OR_TEACHER_DELETES = "Only the person who wrote this comment or a teacher can delete it."
    }
}

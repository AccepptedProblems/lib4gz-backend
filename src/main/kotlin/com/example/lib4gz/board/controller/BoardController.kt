package com.example.lib4gz.board.controller

import com.example.lib4gz.board.model.payload.AddCommentRequest
import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.model.payload.BoardCourseNoteResponse
import com.example.lib4gz.board.model.payload.BoardNoteFace
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.BoardResponse
import com.example.lib4gz.board.model.payload.EditCommentRequest
import com.example.lib4gz.board.model.payload.EditNoteRequest
import com.example.lib4gz.board.model.payload.MoveNoteRequest
import com.example.lib4gz.board.model.payload.PinNoteRequest
import com.example.lib4gz.board.service.BoardAttachmentService
import com.example.lib4gz.board.service.BoardCommentService
import com.example.lib4gz.board.service.BoardReactionService
import com.example.lib4gz.board.service.BoardService
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.multipart.MultipartFile
import reactor.core.publisher.Mono

/** The whiteboard of a lesson. Every call is for a teacher or an ACTIVE member of its course. */
@RestController
@RequestMapping("/v1")
class BoardController(
    private val boardService: BoardService,
    private val boardCommentService: BoardCommentService,
    private val boardReactionService: BoardReactionService,
    private val boardAttachmentService: BoardAttachmentService
) {

    @GetMapping("/lessons/{lessonId}/board")
    fun getBoard(
        @PathVariable lessonId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardResponse> {
        return boardService.getBoard(lessonId, userId)
    }

    /** 409 when the spot was taken, the board is full or the caller has no note left to pin. */
    @PostMapping("/lessons/{lessonId}/board/notes")
    @ResponseStatus(HttpStatus.CREATED)
    fun pinNote(
        @PathVariable lessonId: String,
        @RequestBody request: PinNoteRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardNoteResponse> {
        return boardService.pinNote(lessonId, userId, request)
    }

    @GetMapping("/board-notes/{noteId}")
    fun getNote(
        @PathVariable noteId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardNoteResponse> {
        return boardService.getNote(noteId, userId)
    }

    /** The notes of all the course's boards a page at a time, newest first. A missing or non-numeric `limit` gives 10. */
    @GetMapping("/courses/{courseId}/board-notes")
    fun pageCourseNotes(
        @PathVariable courseId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<BoardCourseNoteResponse>> {
        return boardService.pageCourseNotes(courseId, userId, limit, cursor)
    }

    /** The author only. */
    @PatchMapping("/board-notes/{noteId}")
    fun editNote(
        @PathVariable noteId: String,
        @RequestBody request: EditNoteRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardNoteResponse> {
        return boardService.editNote(noteId, userId, request)
    }

    /** The author only. 409 when the spot was taken. */
    @PutMapping("/board-notes/{noteId}/position")
    fun moveNote(
        @PathVariable noteId: String,
        @RequestBody request: MoveNoteRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardNoteFace> {
        return boardService.moveNote(noteId, userId, request)
    }

    /** The author, or a teacher of the course. */
    @DeleteMapping("/board-notes/{noteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteNote(
        @PathVariable noteId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardService.deleteNote(noteId, userId)
    }

    /** The comments of a note a page at a time, newest first. A missing or non-numeric `limit` gives 50. */
    @GetMapping("/board-notes/{noteId}/comments")
    fun pageComments(
        @PathVariable noteId: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<CursorPage<BoardCommentResponse>> {
        return boardCommentService.pageComments(noteId, userId, limit, cursor)
    }

    @PostMapping("/board-notes/{noteId}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    fun addComment(
        @PathVariable noteId: String,
        @RequestBody request: AddCommentRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardCommentResponse> {
        return boardCommentService.addComment(noteId, userId, request)
    }

    /** The author only. */
    @PatchMapping("/board-comments/{commentId}")
    fun editComment(
        @PathVariable commentId: String,
        @RequestBody request: EditCommentRequest,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<BoardCommentResponse> {
        return boardCommentService.editComment(commentId, userId, request)
    }

    /** The author, or a teacher of the course. */
    @DeleteMapping("/board-comments/{commentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun deleteComment(
        @PathVariable commentId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardCommentService.deleteComment(commentId, userId)
    }

    // The caller's own reaction. Each of the four answers 204 when repeated.

    @PutMapping("/board-notes/{noteId}/reactions/{emoji}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reactToNote(
        @PathVariable noteId: String,
        @PathVariable emoji: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardReactionService.reactToNote(noteId, userId, emoji)
    }

    @DeleteMapping("/board-notes/{noteId}/reactions/{emoji}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unreactToNote(
        @PathVariable noteId: String,
        @PathVariable emoji: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardReactionService.unreactToNote(noteId, userId, emoji)
    }

    @PutMapping("/board-comments/{commentId}/reactions/{emoji}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun reactToComment(
        @PathVariable commentId: String,
        @PathVariable emoji: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardReactionService.reactToComment(commentId, userId, emoji)
    }

    @DeleteMapping("/board-comments/{commentId}/reactions/{emoji}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unreactToComment(
        @PathVariable commentId: String,
        @PathVariable emoji: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardReactionService.unreactToComment(commentId, userId, emoji)
    }

    /** One part named `file`. No `consumes`: a request that is not a form must reach the 400 for a missing part. */
    @PostMapping("/lessons/{lessonId}/board/attachments")
    @ResponseStatus(HttpStatus.CREATED)
    fun uploadPicture(
        @PathVariable lessonId: String,
        @RequestPart("file") file: MultipartFile,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<AttachmentResponse> {
        return boardAttachmentService.upload(lessonId, userId, file)
    }

    /** The uploader only, and only while the picture is on no note and no comment. */
    @DeleteMapping("/board-attachments/{attachmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun removePicture(
        @PathVariable attachmentId: String,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<Void> {
        return boardAttachmentService.remove(attachmentId, userId)
    }

    /** Whom a text of this board may tag. `q` searches names only; without `limit` at most 8. */
    @GetMapping("/lessons/{lessonId}/board/people")
    fun findPeople(
        @PathVariable lessonId: String,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) limit: String?,
        @RequestHeader(PZRequestHeader.USER_ID) userId: String
    ): Mono<List<BoardPerson>> {
        return boardService.findPeople(lessonId, userId, q, limit)
    }
}

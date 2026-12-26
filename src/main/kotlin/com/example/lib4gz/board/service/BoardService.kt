package com.example.lib4gz.board.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.model.entity.BoardNote
import com.example.lib4gz.board.model.mapper.BoardMapper
import com.example.lib4gz.board.model.payload.BoardCourseNoteResponse
import com.example.lib4gz.board.model.payload.BoardNoteFace
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.BoardResponse
import com.example.lib4gz.board.model.payload.EditNoteRequest
import com.example.lib4gz.board.model.payload.MoveNoteRequest
import com.example.lib4gz.board.model.payload.PinNoteRequest
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardPeopleRepo
import com.example.lib4gz.board.repo.BoardPersonRow
import com.example.lib4gz.board.repo.BoardSpot
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import jakarta.persistence.EntityManager
import org.springframework.data.domain.Limit
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Instant

interface BoardService {

    fun getBoard(lessonId: String, userId: String): Mono<BoardResponse>

    fun pinNote(lessonId: String, userId: String, request: PinNoteRequest): Mono<BoardNoteResponse>

    fun getNote(noteId: String, userId: String): Mono<BoardNoteResponse>

    /** The notes of every board of a course, newest first. [limit] and [cursor] are the raw query text. */
    fun pageCourseNotes(courseId: String, userId: String, limit: String?, cursor: String?): Mono<CursorPage<BoardCourseNoteResponse>>

    /** The author only. */
    fun editNote(noteId: String, userId: String, request: EditNoteRequest): Mono<BoardNoteResponse>

    /** The author only. */
    fun moveNote(noteId: String, userId: String, request: MoveNoteRequest): Mono<BoardNoteFace>

    /** The author, or a teacher of the course. */
    fun deleteNote(noteId: String, userId: String): Mono<Void>

    /** Whom a text of this board may tag, by name. [q] and [limit] are the raw query text. */
    fun findPeople(lessonId: String, userId: String, q: String?, limit: String?): Mono<List<BoardPerson>>
}

/**
 * The notes of a board, and the people who may use it. Every write is one transaction that first takes the lesson's row
 * ([BoardAccess.lockLesson]), so the writes of one board run one after another and each sees the notes the
 * one before it left. Nothing here is `@Transactional`.
 */
@Service
class BoardServiceImpl(
    private val boardAccess: BoardAccess,
    private val boardNoteRepo: BoardNoteRepo,
    private val userRepo: UserRepo,
    private val boardPeopleRepo: BoardPeopleRepo,
    private val boardPostReader: BoardPostReader,
    private val boardTextRules: BoardTextRules,
    private val boardPictures: BoardPictures,
    private val boardNotices: BoardNotices,
    private val boardMapper: BoardMapper,
    private val properties: BoardProperties,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager
) : BoardService {

    override fun getBoard(lessonId: String, userId: String): Mono<BoardResponse> = inTransaction {
        boardAccess.ofLesson(lessonId, userId)
        val notes = boardNoteRepo.findFaces(lessonId).map(boardMapper::toFace)
        BoardResponse(
            width = BoardGeometry.WIDTH,
            height = BoardGeometry.HEIGHT,
            noteSize = BoardGeometry.NOTE_SIZE,
            gap = BoardGeometry.GAP,
            maxNotes = properties.maxNotes,
            maxNotesPerPerson = properties.maxNotesPerPerson,
            myNoteCount = notes.count { it.author.id == userId },
            notes = notes
        )
    }

    override fun pinNote(lessonId: String, userId: String, request: PinNoteRequest): Mono<BoardNoteResponse> = inTransactionThenTell {
        val member = boardAccess.lockLesson(lessonId, userId)
        boardTextRules.checkNote(request.content, member.courseId)
        val spots = boardNoteRepo.findSpots(lessonId)
        if (spots.size >= properties.maxNotes) throw conflict(BOARD_FULL)
        val mine = spots.count { it.authorId == userId }
        if (!member.isTeacher && mine >= properties.maxNotesPerPerson) throw conflict(allowanceUsed(mine))
        requireFree(request.x, request.y, spots)

        val note = BoardNote(
            lessonId = lessonId,
            courseId = member.courseId,
            author = userRepo.findById(userId).orElseThrow { ResourceNotFoundException("User not found with id: $userId") },
            x = request.x,
            y = request.y,
            tilt = BoardGeometry.drawTilt(),
            color = request.color,
            content = request.content
        )
        boardPictures.putOnNote(note.id, request.attachmentIds, member)
        entityManager.persist(note)
        boardPostReader.note(note, member) to boardNotices.ofNote(note.id, member, request.content)
    }

    override fun getNote(noteId: String, userId: String): Mono<BoardNoteResponse> = inTransaction {
        val member = boardAccess.ofLessonOfNote(noteId, userId)
        boardPostReader.note(findNote(noteId), member)
    }

    override fun pageCourseNotes(
        courseId: String,
        userId: String,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<BoardCourseNoteResponse>> = inTransaction {
        val member = boardAccess.ofCourse(courseId, userId)
        val size = PageLimit.of(limit, COURSE_NOTES_PAGE)
        val after = Cursor.decode(cursor, 2)
        val rows = if (after == null) boardNoteRepo.findNewestOfCourse(courseId, Limit.of(size + 1))
        else boardNoteRepo.findOlderOfCourse(courseId, Cursor.long(after[0]), after[1], Limit.of(size + 1))
        val page = cursorPageOf(rows, size, { Cursor.encode(it.createdAt, it.id) }) { it }
        val titles = page.items.associate { it.id to it.lessonTitle }
        val notes = boardPostReader.notes(page.items, member)
        CursorPage(notes.map { BoardCourseNoteResponse(it, titles.getValue(it.id)) }, page.nextCursor)
    }

    override fun editNote(noteId: String, userId: String, request: EditNoteRequest): Mono<BoardNoteResponse> = inTransactionThenTell {
        val member = boardAccess.lockLessonOfNote(noteId, userId)
        val note = findNote(noteId)
        if (note.author.id != userId) throw UnauthorizedException(AUTHOR_EDITS)
        val old = note.content
        boardTextRules.checkNote(request.content, member.courseId, old)
        val newPictures = boardPictures.putOnNote(noteId, request.attachmentIds, member)
        if (newPictures || note.content != request.content || note.color != request.color) {
            note.content = request.content
            note.color = request.color
            note.editedAt = Instant.now().toEpochMilli()
        }
        boardPostReader.note(note, member) to boardNotices.ofNote(noteId, member, request.content, old)
    }

    override fun moveNote(noteId: String, userId: String, request: MoveNoteRequest): Mono<BoardNoteFace> = inTransaction {
        val member = boardAccess.lockLessonOfNote(noteId, userId)
        val note = findNote(noteId)
        if (note.author.id != userId) throw UnauthorizedException(AUTHOR_MOVES)
        requireFree(request.x, request.y, boardNoteRepo.findSpots(member.lessonId).filter { it.noteId != noteId })
        note.x = request.x
        note.y = request.y
        faceOf(noteId)
    }

    /** Locks as a move does: unlocked, a move that had loaded the note would fail on the missing row. */
    override fun deleteNote(noteId: String, userId: String): Mono<Void> = inTransaction {
        val member = boardAccess.lockLessonOfNote(noteId, userId)
        val note = findNote(noteId)
        if (note.author.id != userId && !member.isTeacher) throw UnauthorizedException(AUTHOR_OR_TEACHER_DELETES)
        boardNoteRepo.delete(note)
    }.then()

    override fun findPeople(lessonId: String, userId: String, q: String?, limit: String?): Mono<List<BoardPerson>> = inTransaction {
        val member = boardAccess.ofLesson(lessonId, userId)
        boardPeopleRepo.findPeopleOfCourse(member.courseId, namePattern(q), Limit.of(PageLimit.of(limit, PEOPLE_LIMIT)))
            .map { boardMapper.toPerson(BoardPersonRow(it[0] as String, it[1] as String, it[2] as String, it[3] as String?)) }
    }

    private fun <T : Any> inTransaction(work: () -> T): Mono<T> =
        Mono.fromCallable { transactionTemplate.execute { work() }!! }.subscribeOn(Schedulers.boundedElastic())

    /** One transaction, then, once it has committed, the lines of the bell it leaves. */
    private fun <T : Any> inTransactionThenTell(work: () -> Pair<T, BoardNotice?>): Mono<T> = Mono.fromCallable {
        val (answer, notice) = transactionTemplate.execute { work() }!!
        boardNotices.tell(notice)
        answer
    }.subscribeOn(Schedulers.boundedElastic())

    private fun findNote(noteId: String): BoardNote =
        boardNoteRepo.findById(noteId).orElseThrow { BoardAccess.removed() }

    /** The query writes what the session holds first, so it reads the note as this transaction left it. */
    private fun faceOf(noteId: String): BoardNoteFace = boardMapper.toFace(boardNoteRepo.findFace(noteId)!!)

    private fun requireFree(x: Int, y: Int, others: List<BoardSpot>) {
        if (!BoardGeometry.isOnBoard(x, y)) throw BadRequestException(OFF_BOARD)
        if (others.any { !BoardGeometry.areApart(x, y, it.x, it.y) }) throw conflict(SPOT_TAKEN)
    }

    companion object {
        /** Notes of a course in a call without `limit`. */
        const val COURSE_NOTES_PAGE = 10

        const val SPOT_TAKEN = "Someone just pinned a note here. Pick another spot."
        const val BOARD_FULL = "This board is full."
        const val OFF_BOARD = "A note must lie fully on the board."
        const val AUTHOR_EDITS = "Only the person who wrote this note can edit it."
        const val AUTHOR_MOVES = "Only the person who wrote this note can move it."
        const val AUTHOR_OR_TEACHER_DELETES = "Only the person who wrote this note or a teacher can delete it."

        private const val PEOPLE_LIMIT = 8
        private const val SEARCH_MAX_LENGTH = 100

        fun allowanceUsed(count: Int) = "You already have $count notes on this board."

        private fun conflict(message: String) = ResponseStatusException(HttpStatus.CONFLICT, message)

        /** The search text as a LIKE pattern escaped with `!`; everyone when it is empty. Postgres takes no NUL. */
        private fun namePattern(q: String?): String {
            val text = q.orEmpty().replace("\u0000", "").trim().take(SEARCH_MAX_LENGTH)
            return "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
        }
    }
}

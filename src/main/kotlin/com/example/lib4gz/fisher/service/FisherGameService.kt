package com.example.lib4gz.fisher.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGameState
import com.example.lib4gz.fisher.model.payload.FisherFinishedGameResponse
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomRequest
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomResponse
import com.example.lib4gz.fisher.model.payload.FisherRankingResponse
import com.example.lib4gz.fisher.model.payload.FisherRankingRow
import com.example.lib4gz.fisher.model.payload.FisherRoomResponse
import com.example.lib4gz.fisher.repo.FisherFinishedKey
import com.example.lib4gz.fisher.repo.FisherGamePlayerRepo
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Clock

/** A course's Tangerine Fisher rooms over REST: open, read, close, and the saved rankings. */
interface FisherGameService {

    fun openRoom(courseId: String, userId: String, request: FisherOpenRoomRequest): Mono<FisherRoomResponse>

    fun openRoomOf(courseId: String, userId: String): Mono<FisherOpenRoomResponse>

    fun closeRoom(courseId: String, roomId: String, userId: String): Mono<Void>

    fun listFinished(courseId: String, userId: String): Flux<FisherFinishedGameResponse>

    /** One page of the finished games, newest first. [limit] and [cursor] are the raw query text. */
    fun pageFinished(courseId: String, userId: String, limit: String?, cursor: String?): Mono<CursorPage<FisherFinishedGameResponse>>

    fun ranking(courseId: String, roomId: String, userId: String): Mono<FisherRankingResponse>
}

internal const val LIVE_OFF = "Live games are not switched on yet."

/** A person's shown name: their name, or their username when the name is blank. */
internal fun shownName(user: User?): String = user?.name?.takeIf { it.isNotBlank() } ?: user?.username.orEmpty()

@Service
class FisherGameServiceImpl(
    private val fisherGameRepo: FisherGameRepo,
    private val fisherGamePlayerRepo: FisherGamePlayerRepo,
    private val fisherQuizRepo: FisherQuizRepo,
    private val fisherQuestionRepo: FisherQuestionRepo,
    private val fisherGameEnding: FisherGameEnding,
    private val fisherProperties: FisherProperties,
    private val courseRepo: CourseRepo,
    private val userRepo: UserRepo,
    private val enrollmentService: EnrollmentService,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock = Clock.systemUTC()
) : FisherGameService {

    override fun openRoom(courseId: String, userId: String, request: FisherOpenRoomRequest): Mono<FisherRoomResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId, "Only a teacher of this course can open a Tangerine Fisher room.")
            if (!fisherProperties.liveSwitchedOn) {
                throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, LIVE_OFF)
            }
            val quizId = request.quizId?.takeIf { it.isNotBlank() }
                ?: throw BadRequestException("Pick a quiz to open a room with.")
            val now = clock.millis()
            val game = try {
                transactionTemplate.execute {
                    // Lock order: the quiz row (so the quiz cannot be deleted under the new room), then the
                    // opens' lock, then the unfinished game rows.
                    val quiz = fisherQuizRepo.lockByIdAndCourseId(quizId, courseId)
                        ?: throw ResourceNotFoundException("That quiz is not in this course.")
                    if (fisherQuestionRepo.countByQuizId(quiz.id) == 0L) {
                        throw BadRequestException("This quiz has no questions yet. Add one, then open a room.")
                    }
                    // One open at a time over all courses: the count below and the insert see every
                    // room opened before this one, so two opens at the cap cannot both pass.
                    fisherGameRepo.lockOpens(OPENS_LOCK)
                    val open = fisherGameRepo.lockByStateIn(UNFINISHED)
                        .map { fisherGameEnding.settleLocked(it, now) }
                        .filter { it.state in UNFINISHED }
                    if (open.any { it.courseId == courseId }) {
                        throw courseHasRoom()
                    }
                    if (open.size >= fisherProperties.maxRooms) {
                        throw ResponseStatusException(
                            HttpStatus.CONFLICT,
                            "${fisherProperties.maxRooms} rooms are open across Lib4GZ right now, the most at once. Try again in a few minutes."
                        )
                    }
                    fisherGameRepo.saveAndFlush(
                        FisherGame(
                            courseId = courseId,
                            quizId = quiz.id,
                            quizTitle = quiz.title,
                            hostId = userId,
                            openedAt = now,
                            lastActivityAt = now
                        )
                    )
                }!!
            } catch (e: DataIntegrityViolationException) {
                // The partial unique index is the last word on one unfinished game per course.
                if (generateSequence<Throwable>(e) { it.cause }.any { it.message?.contains(COURSE_INDEX) == true }) {
                    throw courseHasRoom()
                }
                throw e
            }
            toRoom(game)
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun openRoomOf(courseId: String, userId: String): Mono<FisherOpenRoomResponse> {
        return Mono.fromCallable {
            requireCourse(courseId)
            if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException("Only people in this course can see its Tangerine Fisher room.")
            }
            settleCourse(courseId, clock.millis())
            val game = fisherGameRepo.findByCourseIdAndStateIn(courseId, UNFINISHED).firstOrNull()
            FisherOpenRoomResponse(game?.let { toRoom(it) })
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun closeRoom(courseId: String, roomId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            requireCourse(courseId)
            if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException(NOT_HOST)
            }
            // Read with no lock first: only the host may take the row lock, which a live save waits on.
            val read = fisherGameRepo.findByIdAndCourseId(roomId, courseId) ?: throw roomNotFound()
            if (read.hostId != userId) {
                throw UnauthorizedException(NOT_HOST)
            }
            val now = clock.millis()
            transactionTemplate.execute {
                // The row lock orders this close with a live save, a takeover and another close: whichever
                // comes second sees the first one's write. The host never changes; checked again all the same.
                val game = fisherGameRepo.lockByIdAndCourseId(roomId, courseId) ?: throw roomNotFound()
                if (game.hostId != userId) {
                    throw UnauthorizedException(NOT_HOST)
                }
                // A room that has already ended, by expiry or another close, is left as it is.
                val settled = fisherGameEnding.settleLocked(game, now)
                if (settled.state in UNFINISHED) fisherGameEnding.endNow(settled, now)
            }
            Unit
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    override fun listFinished(courseId: String, userId: String): Flux<FisherFinishedGameResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId, RANKINGS_FOR_TEACHERS)
            settleCourse(courseId, clock.millis())
            val games = fisherGameRepo.findTop20ByCourseIdAndStateOrderByFinishedAtDesc(courseId, FisherGameState.FINISHED)
            val counts = if (games.isEmpty()) emptyMap() else fisherGamePlayerRepo.countRanked(games.map { it.id })
                .associate { row -> row[0] as String to (row[1] as Number).toInt() }
            games.map { FisherFinishedGameResponse(it.id, it.quizTitle, it.finishedAt ?: 0, it.endedEarly, counts[it.id] ?: 0) }
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun pageFinished(
        courseId: String,
        userId: String,
        limit: String?,
        cursor: String?
    ): Mono<CursorPage<FisherFinishedGameResponse>> {
        return Mono.fromCallable {
            // Before any input is read: a non-teacher learns nothing from a bad cursor.
            requireTeacher(courseId, userId, RANKINGS_FOR_TEACHERS)
            val size = PageLimit.of(limit)
            val after = Cursor.decode(cursor, 2)?.let { FisherFinishedKey(Cursor.long(it[0]), it[1]) }
            settleCourse(courseId, clock.millis())
            val games = fisherGameRepo.findFinishedPage(courseId, after, size + 1)
            // Ranked players are counted for this page's games only, in one grouped query.
            val shown = games.take(size)
            val counts = if (shown.isEmpty()) emptyMap() else fisherGamePlayerRepo.countRanked(shown.map { it.id })
                .associate { row -> row[0] as String to (row[1] as Number).toInt() }
            // The page query keeps only games with a finish time.
            fun finishedAt(g: FisherGame) = checkNotNull(g.finishedAt) { "finished game ${g.id} has no finish time" }
            cursorPageOf(games, size, { Cursor.encode(finishedAt(it), it.id) }) {
                FisherFinishedGameResponse(it.id, it.quizTitle, finishedAt(it), it.endedEarly, counts[it.id] ?: 0)
            }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun ranking(courseId: String, roomId: String, userId: String): Mono<FisherRankingResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId, RANKINGS_FOR_TEACHERS)
            settleCourse(courseId, clock.millis())
            val game = fisherGameRepo.findByIdAndCourseId(roomId, courseId)
                ?.takeIf { it.state == FisherGameState.FINISHED }
                ?: throw ResourceNotFoundException("That game is not among this course's finished games.")
            // The game's own copy of the title and its player rows: a ranking outlives its quiz.
            val rows = fisherGamePlayerRepo.findByGameIdAndPlaceIsNotNullOrderByPlaceAsc(game.id)
            val users = userRepo.findAllById(rows.map { it.userId }).associateBy { it.id }
            FisherRankingResponse(
                id = game.id,
                quizTitle = game.quizTitle,
                finishedAt = game.finishedAt ?: 0,
                endedEarly = game.endedEarly,
                ranking = rows.map { FisherRankingRow(it.userId, shownName(users[it.userId]), it.look, it.points, it.place!!) }
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    /**
     * The Expiry row on a read: the course's unfinished game, read with no lock, is ended when its stored
     * times say it expired, after locking its row and checking again in a transaction of its own.
     */
    private fun settleCourse(courseId: String, now: Long) {
        val expired = fisherGameRepo.findByCourseIdAndStateIn(courseId, UNFINISHED)
            .filter { fisherGameEnding.expiryOf(it, now) != null }
        if (expired.isEmpty()) return
        transactionTemplate.execute {
            expired.forEach { stale -> fisherGameRepo.lockById(stale.id)?.let { fisherGameEnding.settleLocked(it, now) } }
        }
    }

    private fun toRoom(game: FisherGame) = FisherRoomResponse(
        id = game.id,
        quizId = game.quizId,
        quizTitle = game.quizTitle,
        hostId = game.hostId,
        hostName = shownName(userRepo.findById(game.hostId).orElse(null)),
        state = game.state.name,
        openedAt = game.openedAt,
        liveUrl = fisherProperties.liveAddress(game.courseId)
    )

    private fun requireCourse(courseId: String) {
        if (!courseRepo.existsById(courseId)) {
            throw ResourceNotFoundException("Course not found with id: $courseId")
        }
    }

    private fun requireTeacher(courseId: String, userId: String, refusal: String) {
        requireCourse(courseId)
        if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
            throw UnauthorizedException(refusal)
        }
    }

    private fun courseHasRoom() =
        ResponseStatusException(HttpStatus.CONFLICT, "This course already has an open room. Close it before opening another.")

    private fun roomNotFound() = ResourceNotFoundException("That room is not in this course.")

    private companion object {
        /** The key of the opens' advisory lock: "FISH". */
        const val OPENS_LOCK = 0x46495348L
        const val COURSE_INDEX = "fisher_games_course_id_unfinished_key"
        const val NOT_HOST = "Only the teacher who opened this room can close it."
        const val RANKINGS_FOR_TEACHERS = "Only a teacher of this course can see its finished Tangerine Fisher games."
    }
}

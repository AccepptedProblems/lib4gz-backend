package com.example.lib4gz.fisher.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.model.entity.FisherQuestion
import com.example.lib4gz.fisher.model.entity.FisherQuestionKind
import com.example.lib4gz.fisher.model.entity.FisherQuiz
import com.example.lib4gz.fisher.model.mapper.FisherMapper
import com.example.lib4gz.fisher.model.payload.FisherCopyRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionDraft
import com.example.lib4gz.fisher.model.payload.FisherQuestionOrderRequest
import com.example.lib4gz.fisher.model.payload.FisherQuestionResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizResponse
import com.example.lib4gz.fisher.model.payload.FisherQuizSummary
import com.example.lib4gz.fisher.model.payload.FisherQuizTitleRequest
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizKey
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import com.example.lib4gz.race.repo.RaceQuestionRepo
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Clock
import java.time.Instant
import java.util.Locale

interface FisherQuizService {

    fun listQuizzes(courseId: String, userId: String): Flux<FisherQuizSummary>

    /** One page of the quizzes, latest change first. [limit] and [cursor] are the raw query text. */
    fun pageQuizzes(courseId: String, userId: String, limit: String?, cursor: String?): Mono<CursorPage<FisherQuizSummary>>

    fun createQuiz(courseId: String, userId: String, request: FisherQuizTitleRequest): Mono<FisherQuizResponse>

    fun getQuiz(courseId: String, quizId: String, userId: String): Mono<FisherQuizResponse>

    fun renameQuiz(courseId: String, quizId: String, userId: String, request: FisherQuizTitleRequest): Mono<FisherQuizResponse>

    fun deleteQuiz(courseId: String, quizId: String, userId: String): Mono<Void>

    fun addQuestion(courseId: String, quizId: String, userId: String, draft: FisherQuestionDraft?): Mono<FisherQuestionResponse>

    fun changeQuestion(
        courseId: String,
        quizId: String,
        questionId: String,
        userId: String,
        draft: FisherQuestionDraft?
    ): Mono<FisherQuestionResponse>

    fun deleteQuestion(courseId: String, quizId: String, questionId: String, userId: String): Mono<Void>

    fun reorderQuestions(courseId: String, quizId: String, userId: String, request: FisherQuestionOrderRequest): Mono<FisherQuizResponse>

    fun copyFromBank(courseId: String, quizId: String, userId: String, request: FisherCopyRequest): Flux<FisherQuestionResponse>
}

// The Text limits of the plan's fixed numbers. The quiz pages of the web app copy them.
internal const val MAX_TITLE_LENGTH = 100
internal const val MAX_TEXT_LENGTH = 1000
internal const val MAX_OPTION_LENGTH = 200
internal const val MAX_ACCEPTED_LENGTH = 200
internal const val CHOICE_OPTIONS = 4
internal const val MAX_ACCEPTED = 10
internal const val MAX_QUESTIONS = 50
internal const val MIN_SECONDS = 5
internal const val MAX_SECONDS = 120
internal const val DEFAULT_SECONDS = 20

/** A draft that passed every rule, trimmed, with the other kind's fields emptied. */
internal data class CheckedQuestion(
    val kind: FisherQuestionKind,
    val text: String,
    val options: List<String>,
    val correctIndex: Int?,
    val accepted: List<String>,
    val seconds: Int
)

/**
 * The rules of one question. [label] starts every message, such as "This question". Lists may hold a
 * JSON null despite their element type, so every check is null-safe. Options count as the same after
 * trimming, with case kept, as the bank compares them.
 */
internal fun checkQuestion(label: String, draft: FisherQuestionDraft?): CheckedQuestion {
    if (draft == null) {
        throw BadRequestException("$label is empty.")
    }
    val kind = FisherMapper.kindOf(draft.kind)
        ?: throw BadRequestException("$label needs a kind: choice or fill.")
    val text = draft.text?.trim().orEmpty()
    if (text.isEmpty()) {
        throw BadRequestException("$label has no text.")
    }
    if (text.length > MAX_TEXT_LENGTH) {
        throw BadRequestException("$label is longer than ${grouped(MAX_TEXT_LENGTH)} characters.")
    }
    val seconds = draft.seconds ?: DEFAULT_SECONDS
    if (seconds !in MIN_SECONDS..MAX_SECONDS) {
        throw BadRequestException("$label needs a time from $MIN_SECONDS to $MAX_SECONDS seconds.")
    }
    return when (kind) {
        FisherQuestionKind.CHOICE -> {
            val options = draft.options.orEmpty()
            if (options.size != CHOICE_OPTIONS) {
                throw BadRequestException("$label needs exactly $CHOICE_OPTIONS options; it has ${options.size}.")
            }
            if (options.any { it.isNullOrBlank() }) {
                throw BadRequestException("$label has an empty option.")
            }
            val trimmed = options.map { it!!.trim() }
            if (trimmed.any { it.length > MAX_OPTION_LENGTH }) {
                throw BadRequestException("$label has an option longer than ${grouped(MAX_OPTION_LENGTH)} characters.")
            }
            if (trimmed.toSet().size < trimmed.size) {
                throw BadRequestException("$label has the same option twice.")
            }
            val correctIndex = draft.correctIndex
            if (correctIndex == null || correctIndex !in trimmed.indices) {
                throw BadRequestException("$label needs one of its $CHOICE_OPTIONS options marked as right.")
            }
            CheckedQuestion(kind, text, trimmed, correctIndex, emptyList(), seconds)
        }
        FisherQuestionKind.FILL -> {
            val accepted = draft.accepted.orEmpty()
            if (accepted.size !in 1..MAX_ACCEPTED) {
                throw BadRequestException("$label needs between 1 and $MAX_ACCEPTED accepted answers; it has ${accepted.size}.")
            }
            if (accepted.any { it.isNullOrBlank() }) {
                throw BadRequestException("$label has an empty accepted answer.")
            }
            val trimmed = accepted.map { it!!.trim() }
            if (trimmed.any { it.length > MAX_ACCEPTED_LENGTH }) {
                throw BadRequestException("$label has an accepted answer longer than ${grouped(MAX_ACCEPTED_LENGTH)} characters.")
            }
            CheckedQuestion(kind, text, emptyList(), null, trimmed, seconds)
        }
    }
}

/** A quiz title, trimmed, or a refusal. */
internal fun checkTitle(title: String?): String {
    val trimmed = title?.trim().orEmpty()
    if (trimmed.isEmpty()) {
        throw BadRequestException("A quiz needs a title.")
    }
    if (trimmed.length > MAX_TITLE_LENGTH) {
        throw BadRequestException("A quiz title is at most $MAX_TITLE_LENGTH characters.")
    }
    return trimmed
}

private fun grouped(number: Int) = "%,d".format(Locale.US, number)

@Service
class FisherQuizServiceImpl(
    private val fisherQuizRepo: FisherQuizRepo,
    private val fisherQuestionRepo: FisherQuestionRepo,
    private val fisherGameEnding: FisherGameEnding,
    private val raceQuestionRepo: RaceQuestionRepo,
    private val courseRepo: CourseRepo,
    private val enrollmentService: EnrollmentService,
    private val fisherMapper: FisherMapper,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock = Clock.systemUTC()
) : FisherQuizService {

    // Every call, reads included, is for a teacher of the course: every shape carries the keys.

    override fun listQuizzes(courseId: String, userId: String): Flux<FisherQuizSummary> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val counts = fisherQuestionRepo.countPerQuiz(courseId)
                .associate { row -> row[0] as String to (row[1] as Number).toInt() }
            fisherQuizRepo.findByCourseIdOrderByUpdatedAtDesc(courseId)
                .map { fisherMapper.toSummary(it, counts[it.id] ?: 0) }
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun pageQuizzes(courseId: String, userId: String, limit: String?, cursor: String?): Mono<CursorPage<FisherQuizSummary>> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val size = PageLimit.of(limit)
            val after = Cursor.decode(cursor, 2)?.let { FisherQuizKey(Cursor.long(it[0]), it[1]) }
            val quizzes = fisherQuizRepo.findPage(courseId, after, size + 1)
            // Counted for this page's quizzes only, in one grouped query.
            val shown = quizzes.take(size)
            val counts = if (shown.isEmpty()) emptyMap() else fisherQuestionRepo.countForQuizzes(shown.map { it.id })
                .associate { row -> row[0] as String to (row[1] as Number).toInt() }
            cursorPageOf(quizzes, size, { Cursor.encode(it.updatedAt, it.id) }) { fisherMapper.toSummary(it, counts[it.id] ?: 0) }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun createQuiz(courseId: String, userId: String, request: FisherQuizTitleRequest): Mono<FisherQuizResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val title = checkTitle(request.title)
            transactionTemplate.execute {
                val quiz = fisherQuizRepo.save(FisherQuiz(courseId = courseId, authorId = userId, title = title))
                fisherMapper.toResponse(quiz, emptyList())
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun getQuiz(courseId: String, quizId: String, userId: String): Mono<FisherQuizResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val quiz = fisherQuizRepo.findByIdAndCourseId(quizId, courseId) ?: throw quizNotFound()
            fisherMapper.toResponse(quiz, fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc(quiz.id))
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun renameQuiz(
        courseId: String,
        quizId: String,
        userId: String,
        request: FisherQuizTitleRequest
    ): Mono<FisherQuizResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val title = checkTitle(request.title)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                quiz.title = title
                // Flushed so the reply carries the new `updatedAt`.
                val saved = fisherQuizRepo.saveAndFlush(quiz)
                fisherMapper.toResponse(saved, fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc(quiz.id))
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun deleteQuiz(courseId: String, quizId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                refuseWhileGameUnfinished(quiz.id)
                // The questions go before the quiz's own soft delete, with the same timestamp.
                fisherQuestionRepo.hideByQuizId(quiz.id)
                fisherQuizRepo.delete(quiz)
            }
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    override fun addQuestion(
        courseId: String,
        quizId: String,
        userId: String,
        draft: FisherQuestionDraft?
    ): Mono<FisherQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val checked = checkQuestion("This question", draft)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                // Counted under the quiz's lock: a second add waits here and then sees this one.
                val count = fisherQuestionRepo.countByQuizId(quiz.id).toInt()
                requireRoom(count, 1)
                val question = FisherQuestion(
                    quizId = quiz.id,
                    courseId = courseId,
                    kind = checked.kind,
                    content = checked.text,
                    seconds = checked.seconds,
                    orderIndex = count
                ).also { write(it, checked) }
                val saved = fisherQuestionRepo.save(question)
                touch(quiz)
                fisherMapper.toResponse(saved)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun changeQuestion(
        courseId: String,
        quizId: String,
        questionId: String,
        userId: String,
        draft: FisherQuestionDraft?
    ): Mono<FisherQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val checked = checkQuestion("This question", draft)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                val question = findQuestion(quiz, questionId)
                // The id and `orderIndex` stay; the kind may change.
                write(question, checked)
                val saved = fisherQuestionRepo.save(question)
                touch(quiz)
                fisherMapper.toResponse(saved)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun deleteQuestion(courseId: String, quizId: String, questionId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                val question = findQuestion(quiz, questionId)
                fisherQuestionRepo.delete(question)
                // The rest close the gap, so `orderIndex` stays 0 to n - 1.
                val rest = fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc(quiz.id).filter { it.id != question.id }
                renumber(rest)
                touch(quiz)
            }
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    override fun reorderQuestions(
        courseId: String,
        quizId: String,
        userId: String,
        request: FisherQuestionOrderRequest
    ): Mono<FisherQuizResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                val current = fisherQuestionRepo.findByQuizIdOrderByOrderIndexAsc(quiz.id)
                val ids = request.ids.orEmpty()
                val byId = current.associateBy { it.id }
                if (ids.size != current.size || ids.toSet().size != ids.size || !byId.keys.containsAll(ids)) {
                    throw BadRequestException("The new order must name every question of this quiz once. Reload the quiz and try again.")
                }
                val ordered = ids.map { byId.getValue(it!!) }
                renumber(ordered)
                touch(quiz)
                val saved = fisherQuizRepo.saveAndFlush(quiz)
                fisherMapper.toResponse(saved, ordered)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun copyFromBank(
        courseId: String,
        quizId: String,
        userId: String,
        request: FisherCopyRequest
    ): Flux<FisherQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val ids = request.bankQuestionIds.orEmpty()
            if (ids.isEmpty()) {
                throw BadRequestException("Pick at least one question from the game questions.")
            }
            if (ids.any { it.isNullOrBlank() }) {
                throw BadRequestException("A picked question has no id.")
            }
            if (ids.toSet().size != ids.size) {
                throw BadRequestException("The same game question is picked twice.")
            }
            transactionTemplate.execute {
                val quiz = lockQuiz(courseId, quizId)
                val count = fisherQuestionRepo.countByQuizId(quiz.id).toInt()
                requireRoom(count, ids.size)
                // The bank's own lookup: by id and course, shown rows only, each locked. Taken in id
                // order, so two copies of the same questions into two quizzes cannot deadlock.
                val bank = ids.map { it!! }.sorted().associateWith { id ->
                    raceQuestionRepo.findByIdAndCourseId(id, courseId)
                        ?: throw ResourceNotFoundException("A picked question is not in this course's game questions.")
                }
                // All checked before any is written: one bad question copies none.
                val checked = ids.map { id ->
                    val source = bank.getValue(id!!)
                    val draft = FisherQuestionDraft(
                        kind = FisherMapper.wire(FisherQuestionKind.CHOICE),
                        text = source.content,
                        options = source.optionTexts(),
                        correctIndex = source.correctIndex,
                        seconds = DEFAULT_SECONDS
                    )
                    checkQuestion("The game question \"${excerpt(source.content)}\"", draft)
                }
                // New rows that keep no link to the bank: a later edit on either side stays there.
                val copies = checked.mapIndexed { index, question ->
                    FisherQuestion(
                        quizId = quiz.id,
                        courseId = courseId,
                        kind = question.kind,
                        content = question.text,
                        seconds = question.seconds,
                        orderIndex = count + index
                    ).also { write(it, question) }
                }
                val saved = fisherQuestionRepo.saveAll(copies)
                touch(quiz)
                saved.map { fisherMapper.toResponse(it) }
            }!!
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    /**
     * The one place that decides whether a game stops a quiz's delete. Runs under the quiz's lock. An
     * expired game is ended here by the Expiry row and no longer blocks.
     */
    private fun refuseWhileGameUnfinished(quizId: String) {
        if (fisherGameEnding.hasUnfinished(quizId, clock.millis())) {
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "This quiz has a game that has not finished. Close the game first, then delete the quiz."
            )
        }
    }

    /** Every call checks this first, before it reads or changes anything of the course. */
    private fun requireTeacher(courseId: String, userId: String) {
        if (!courseRepo.existsById(courseId)) {
            throw ResourceNotFoundException("Course not found with id: $courseId")
        }
        if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
            throw UnauthorizedException("Only a teacher of this course can see or change its Tangerine Fisher quizzes.")
        }
    }

    /** The quiz's row, locked: every write to a quiz or its questions starts here, inside its transaction. */
    private fun lockQuiz(courseId: String, quizId: String): FisherQuiz =
        fisherQuizRepo.lockByIdAndCourseId(quizId, courseId) ?: throw quizNotFound()

    private fun findQuestion(quiz: FisherQuiz, questionId: String): FisherQuestion =
        fisherQuestionRepo.findByIdAndQuizId(questionId, quiz.id)
            ?: throw ResourceNotFoundException("That question is not in this quiz.")

    private fun requireRoom(count: Int, adding: Int) {
        if (count + adding > MAX_QUESTIONS) {
            val free = (MAX_QUESTIONS - count).coerceAtLeast(0)
            throw BadRequestException(
                "A quiz holds at most $MAX_QUESTIONS questions. This one has $count, so $free more fit."
            )
        }
    }

    private fun write(question: FisherQuestion, checked: CheckedQuestion) {
        question.kind = checked.kind
        question.content = checked.text
        question.options = checked.options
        question.correctIndex = checked.correctIndex
        question.accepted = checked.accepted
        question.seconds = checked.seconds
    }

    /** Gives [questions] the places 0 to n - 1 in their list order, writing only the ones that moved. */
    private fun renumber(questions: List<FisherQuestion>) {
        val moved = questions.filterIndexed { index, question -> question.orderIndex != index }
        questions.forEachIndexed { index, question -> question.orderIndex = index }
        if (moved.isNotEmpty()) fisherQuestionRepo.saveAll(moved)
    }

    /** A write to a quiz's questions is a change of the quiz: it moves to the top of the list. */
    private fun touch(quiz: FisherQuiz) {
        quiz.updatedAt = Instant.now().toEpochMilli()
        fisherQuizRepo.save(quiz)
    }

    private fun excerpt(text: String): String =
        text.trim().let { if (it.length <= EXCERPT) it else it.take(EXCERPT).trimEnd() + "…" }

    private fun quizNotFound() = ResourceNotFoundException("That quiz is not in this course.")

    private companion object {
        const val EXCERPT = 40
    }
}

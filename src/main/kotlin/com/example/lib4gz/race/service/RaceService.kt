package com.example.lib4gz.race.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.ModuleRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.race.model.entity.Race
import com.example.lib4gz.race.model.entity.RaceQuestion
import com.example.lib4gz.race.model.entity.RaceResult
import com.example.lib4gz.race.model.mapper.RaceMapper
import com.example.lib4gz.race.model.payload.AddGameQuestionsRequest
import com.example.lib4gz.race.model.payload.AnswerRequest
import com.example.lib4gz.race.model.payload.AnswerResponse
import com.example.lib4gz.race.model.payload.ChangeGameQuestionRequest
import com.example.lib4gz.race.model.payload.DealtQuestion
import com.example.lib4gz.race.model.payload.DrawGuarantees
import com.example.lib4gz.race.model.payload.DrawRequest
import com.example.lib4gz.race.model.payload.DrawResponse
import com.example.lib4gz.race.model.payload.DrawResult
import com.example.lib4gz.race.model.payload.FinishRaceRequest
import com.example.lib4gz.race.model.payload.LeaderboardResponse
import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.model.payload.RaceQuestionResponse
import com.example.lib4gz.race.model.payload.RaceResultResponse
import com.example.lib4gz.race.model.payload.ReplaceRaceQuestionsRequest
import com.example.lib4gz.race.model.payload.SaveLookRequest
import com.example.lib4gz.race.model.payload.StartRaceRequest
import com.example.lib4gz.race.model.payload.StartRaceResponse
import com.example.lib4gz.race.model.payload.WalletDraws
import com.example.lib4gz.race.model.payload.WalletResponse
import com.example.lib4gz.race.repo.RaceDrawRepo
import com.example.lib4gz.race.repo.RaceGarageRepo
import com.example.lib4gz.race.repo.RaceQuestionRepo
import com.example.lib4gz.race.repo.RaceRepo
import com.example.lib4gz.race.repo.RaceResultRepo
import com.example.lib4gz.race.repo.RaceWalletRepo
import com.example.lib4gz.race.service.RaceProperties.Item
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.security.SecureRandom
import java.time.Clock
import java.util.Locale
import java.util.Random

interface RaceService {

    fun listQuestions(courseId: String, userId: String): Flux<RaceQuestionResponse>

    fun replaceQuestions(courseId: String, userId: String, request: ReplaceRaceQuestionsRequest): Flux<RaceQuestionResponse>

    fun addQuestions(courseId: String, userId: String, request: AddGameQuestionsRequest): Flux<RaceQuestionResponse>

    fun changeQuestion(courseId: String, questionId: String, userId: String, request: ChangeGameQuestionRequest): Mono<RaceQuestionResponse>

    fun deleteQuestion(courseId: String, questionId: String, userId: String): Mono<Void>

    fun startRace(courseId: String, userId: String, request: StartRaceRequest): Mono<StartRaceResponse>

    fun answer(courseId: String, raceId: String, userId: String, request: AnswerRequest): Mono<AnswerResponse>

    fun finishRace(courseId: String, raceId: String, userId: String, request: FinishRaceRequest): Mono<RaceResultResponse>

    fun leaderboard(courseId: String, moduleId: String?, userId: String): Mono<LeaderboardResponse>

    fun wallet(courseId: String, userId: String): Mono<WalletResponse>

    fun saveLook(courseId: String, userId: String, request: SaveLookRequest): Mono<RaceLook>

    fun draw(courseId: String, userId: String, request: DrawRequest): Mono<DrawResponse>
}

/** The most options one dealt question shows: the game has four answer cards. */
internal const val MAX_SHOWN_OPTIONS = 4

/** How many wrong questions a finish sends the key of. Copies the game's `missedShown`. */
internal const val MAX_SHOWN_KEYS = 4

/**
 * The finish reply's key: [answerKey]'s entry at the first [MAX_SHOWN_KEYS] numbers of [wrongSeqs],
 * which is in race order, and null at every other question number.
 */
internal fun shownKey(answerKey: List<Int>, wrongSeqs: List<Int>): List<Int?> {
    val shown = wrongSeqs.take(MAX_SHOWN_KEYS).toSet()
    return answerKey.mapIndexed { seq, key -> key.takeIf { seq in shown } }
}

/** A dealt question: the options in the order to show and the right one among them. */
internal class Card(val question: RaceQuestion, val options: List<String>, val key: Int)

/**
 * [count] cards from [bank]. Each question shows its right option and up to three wrong ones whose
 * text differs from it, in an order from [random]. The bank is shuffled and dealt; when it runs out it
 * is reshuffled, never giving the same question twice in a row, as the game's deck does.
 */
internal fun deal(bank: List<RaceQuestion>, count: Int, random: Random): List<Card> {
    val cards = bank.map { question ->
        val texts = question.optionTexts()
        val right = texts[question.correctIndex]
        // The same wrong options in every deal, picked by the question's id. Picked afresh each time,
        // the right option would be the only one in every deal, and a few deals would show it.
        val wrong = texts.filter { it != right }.distinct()
            .shuffled(Random(question.id.hashCode().toLong()))
            .take(MAX_SHOWN_OPTIONS - 1)
        val shown = (wrong + right).shuffled(random)
        Card(question, shown, shown.indexOf(right))
    }
    val deck = mutableListOf<Card>()
    while (deck.size < count) {
        val pass = cards.shuffled(random).toMutableList()
        if (pass.size > 1 && pass.first() === deck.lastOrNull()) pass.add(pass.removeAt(0))
        deck += pass
    }
    return deck.take(count)
}

@Service
class RaceServiceImpl(
    private val raceQuestionRepo: RaceQuestionRepo,
    private val raceResultRepo: RaceResultRepo,
    private val raceRepo: RaceRepo,
    private val raceWalletRepo: RaceWalletRepo,
    private val raceGarageRepo: RaceGarageRepo,
    private val raceDrawRepo: RaceDrawRepo,
    private val courseRepo: CourseRepo,
    private val moduleRepo: ModuleRepo,
    private val userRepo: UserRepo,
    private val enrollmentService: EnrollmentService,
    private val raceMapper: RaceMapper,
    private val transactionTemplate: TransactionTemplate,
    private val properties: RaceProperties,
    /** Every reading of the time in a finish and in a saved look. Spring finds no `Clock` bean and leaves the system clock. */
    private val clock: Clock = Clock.systemUTC(),
    /** Lucky Draw's rolls and picks. A secure source in the app; a test hands a fixed one. */
    private val drawRandom: Random = SecureRandom()
) : RaceService {

    // Not seeded from the race's seed: the browser knows that seed, and could undo the option shuffle
    // with it to find where the teacher typed the right answer.
    private val random = SecureRandom()

    override fun listQuestions(courseId: String, userId: String): Flux<RaceQuestionResponse> {
        return Mono.fromCallable {
            requireCourse(courseId)
            val teacher = enrollmentService.isTeacherInCourse(courseId, userId)
            if (!teacher && !enrollmentService.isEnrolledInCourse(courseId, userId)) {
                throw UnauthorizedException(NOT_ENROLLED)
            }
            raceQuestionRepo.findByCourseIdOrderByOrderIndexAscCreatedAtAsc(courseId)
                .map { raceMapper.toResponse(it, teacher) }
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun replaceQuestions(
        courseId: String,
        userId: String,
        request: ReplaceRaceQuestionsRequest
    ): Flux<RaceQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val moduleIds = moduleRepo.findByCourse_Id(courseId).map { it.id }.toSet()
            val seenIds = mutableSetOf<String>()
            request.questions.forEachIndexed { index, item ->
                validate("Question ${index + 1}", item.content, item.options, item.correctIndex, newRules = false)
                if (item.moduleId !in moduleIds) {
                    throw BadRequestException("Question ${index + 1} is assigned to a module that is not in this course.")
                }
                if (item.id != null && !seenIds.add(item.id)) {
                    throw BadRequestException("Question ${index + 1} is listed twice.")
                }
            }

            transactionTemplate.execute {
                val existing = raceQuestionRepo.findByCourseId(courseId).associateBy { it.id }
                val keptIds = request.questions.mapNotNull { it.id }.toSet()
                existing.values.filter { it.id !in keptIds }.forEach { raceQuestionRepo.delete(it) }

                val questions = request.questions.mapIndexed { index, item ->
                    val options = item.options.map { mapOf("text" to it) }
                    if (item.id == null) {
                        RaceQuestion(
                            courseId = courseId,
                            moduleId = item.moduleId,
                            content = item.content,
                            options = options,
                            correctIndex = item.correctIndex,
                            orderIndex = index
                        )
                    } else {
                        val question = existing[item.id] ?: throw BadRequestException(
                            "Question ${index + 1} is no longer in this course's bank. Reload the page and save again."
                        )
                        question.moduleId = item.moduleId
                        question.content = item.content
                        question.options = options
                        question.correctIndex = item.correctIndex
                        question.orderIndex = index
                        question
                    }
                }
                raceQuestionRepo.saveAll(questions).map { raceMapper.toResponse(it, teacher = true) }
            }!!
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun addQuestions(courseId: String, userId: String, request: AddGameQuestionsRequest): Flux<RaceQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            val count = request.questions.size
            if (count !in 1..MAX_ADDED) {
                throw BadRequestException("Add between 1 and $MAX_ADDED questions at a time; this has $count.")
            }
            requireModule(courseId, request.moduleId)
            // Every question is checked before any is written: a bad one adds none of them. The text and
            // options are stored trimmed, as the caps and the duplicate check measured them.
            val checked = request.questions.mapIndexed { index, draft ->
                val label = "Question ${index + 1}"
                if (draft == null) {
                    throw BadRequestException("$label is empty.")
                }
                draft to validate(label, draft.content, draft.options, draft.correctIndex, newRules = true)
            }

            transactionTemplate.execute {
                // Read with no lock: two Adds at the same moment can share places, and the list then
                // orders them by the time each was made. No game reads the order.
                val after = raceQuestionRepo.findTopByCourseIdOrderByOrderIndexDesc(courseId)?.orderIndex ?: -1
                val questions = checked.mapIndexed { index, (draft, correctIndex) ->
                    RaceQuestion(
                        courseId = courseId,
                        moduleId = request.moduleId,
                        content = draft.content.trim(),
                        options = draft.options.map { mapOf("text" to it.trim()) },
                        correctIndex = correctIndex,
                        orderIndex = after + 1 + index
                    )
                }
                raceQuestionRepo.saveAll(questions).map { raceMapper.toResponse(it, teacher = true) }
            }!!
        }.flatMapMany { Flux.fromIterable(it) }
            .subscribeOn(Schedulers.boundedElastic())
    }

    override fun changeQuestion(
        courseId: String,
        questionId: String,
        userId: String,
        request: ChangeGameQuestionRequest
    ): Mono<RaceQuestionResponse> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            requireModule(courseId, request.moduleId)
            val correctIndex = validate("This question", request.content, request.options, request.correctIndex, newRules = true)

            transactionTemplate.execute {
                val question = findQuestion(courseId, questionId)
                question.moduleId = request.moduleId
                question.content = request.content.trim()
                question.options = request.options.map { mapOf("text" to it.trim()) }
                question.correctIndex = correctIndex
                // Flushed here so the reply carries the new `updatedAt`. The id and `orderIndex` stay.
                raceMapper.toResponse(raceQuestionRepo.saveAndFlush(question), teacher = true)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun deleteQuestion(courseId: String, questionId: String, userId: String): Mono<Void> {
        return Mono.fromCallable {
            requireTeacher(courseId, userId)
            transactionTemplate.execute {
                // The entity's soft delete: one row hidden, never erased, so a question's id stays valid.
                raceQuestionRepo.delete(findQuestion(courseId, questionId))
            }
        }.subscribeOn(Schedulers.boundedElastic()).then()
    }

    /** Every bank write checks this first, before it reads or changes a question. */
    private fun requireTeacher(courseId: String, userId: String) {
        requireCourse(courseId)
        if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
            throw UnauthorizedException("Only a teacher of this course can edit its game questions")
        }
    }

    private fun requireModule(courseId: String, moduleId: String) {
        if (moduleRepo.findByCourse_Id(courseId).none { it.id == moduleId }) {
            throw BadRequestException("That module is not in this course.")
        }
    }

    /** A shown question of this course, by its id and the course together. Hidden or another course's: a 404. */
    private fun findQuestion(courseId: String, questionId: String): RaceQuestion {
        return raceQuestionRepo.findByIdAndCourseId(questionId, courseId)
            ?: throw ResourceNotFoundException("That question is not in this course's game questions.")
    }

    /**
     * The checks of one question; returns its `correctIndex`, never null. [newRules] is the three
     * game-questions calls: at most [NEW_OPTIONS] options, the length caps and no option twice. The old
     * whole-bank save keeps 2 to [OLD_SAVE_OPTIONS] options and no caps, so it can still send back
     * what is stored. `options` may hold a JSON null despite its type, so the checks are null-safe.
     */
    private fun validate(label: String, content: String, options: List<String?>, correctIndex: Int?, newRules: Boolean): Int {
        val maxOptions = if (newRules) NEW_OPTIONS else OLD_SAVE_OPTIONS
        if (content.isBlank()) {
            throw BadRequestException("$label has no text.")
        }
        if (newRules && content.trim().length > MAX_TEXT_LENGTH) {
            throw BadRequestException("$label is longer than ${grouped(MAX_TEXT_LENGTH)} characters.")
        }
        if (options.size !in 2..maxOptions) {
            throw BadRequestException("$label needs between 2 and $maxOptions options; it has ${options.size}.")
        }
        if (options.any { it.isNullOrBlank() }) {
            throw BadRequestException("$label has an empty option.")
        }
        if (newRules && options.any { it!!.trim().length > MAX_OPTION_LENGTH }) {
            throw BadRequestException("$label has an option longer than ${grouped(MAX_OPTION_LENGTH)} characters.")
        }
        if (newRules && options.map { it!!.trim() }.toSet().size < options.size) {
            throw BadRequestException("$label has the same option twice.")
        }
        if (correctIndex == null || correctIndex !in options.indices) {
            throw BadRequestException("$label marks an option that does not exist as correct.")
        }
        return correctIndex
    }

    private fun grouped(number: Int) = "%,d".format(Locale.US, number)

    override fun startRace(courseId: String, userId: String, request: StartRaceRequest): Mono<StartRaceResponse> {
        return Mono.fromCallable {
            requireEnrolled(courseId, userId)
            if (request.questionCount < 1) {
                throw BadRequestException("A race needs at least one question.")
            }
            // A module of another course finds no questions, so it needs no check of its own.
            val bank = if (request.moduleId == null) {
                raceQuestionRepo.findByCourseId(courseId)
            } else {
                raceQuestionRepo.findByCourseIdAndModuleId(courseId, request.moduleId)
            }
            if (bank.isEmpty()) {
                throw BadRequestException("There are no game questions here yet.")
            }

            val deck = deal(bank, minOf(request.questionCount, properties.maxQuestions), random)
            val race = raceRepo.save(
                Race(
                    userId = userId,
                    courseId = courseId,
                    moduleId = request.moduleId,
                    seed = random.nextLong(1L shl 32),
                    questionIds = deck.map { it.question.id },
                    answerKey = deck.map { it.key }
                )
            )
            StartRaceResponse(
                raceId = race.id,
                seed = race.seed,
                questions = deck.mapIndexed { seq, card ->
                    DealtQuestion(
                        seq = seq,
                        questionId = card.question.id,
                        moduleId = card.question.moduleId,
                        content = card.question.content,
                        options = card.options
                    )
                }
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    // No enrolment check: the race row names its user, and start checked enrolment once.
    override fun answer(courseId: String, raceId: String, userId: String, request: AnswerRequest): Mono<AnswerResponse> {
        return Mono.fromCallable {
            if (request.seq < 0) {
                throw BadRequestException(NOT_IN_RACE)
            }
            if (request.choice != null && request.choice !in 0 until MAX_SHOWN_OPTIONS) {
                throw BadRequestException("That answer is not one of the options.")
            }

            // Worked out before the statement, with no read: a right answer adds it there, anything else adds nothing.
            val gold = properties.gold.forAnswer(request.elapsedMs)
            val verdict = raceRepo.answer(raceId, userId, courseId, request.seq, request.choice ?: TIMEOUT, gold)
            if (verdict != null) {
                AnswerResponse(request.seq, verdict.lastCorrect, verdict.correctCount, verdict.wrongCount)
            } else {
                // Refused. One read to tell a resend, which gets the stored verdict, from the rest.
                val race = findRace(courseId, raceId, userId)
                when {
                    request.seq == race.nextSeq - 1 && race.lastCorrect != null ->
                        AnswerResponse(request.seq, race.lastCorrect, race.correctCount, race.wrongCount)
                    race.finishedAt != null -> throw conflict(RACE_OVER)
                    request.seq >= race.answerKey.size -> throw BadRequestException(NOT_IN_RACE)
                    else -> throw conflict("That question has already been answered or skipped.")
                }
            }
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun finishRace(
        courseId: String,
        raceId: String,
        userId: String,
        request: FinishRaceRequest
    ): Mono<RaceResultResponse> {
        return Mono.fromCallable {
            val race = findRace(courseId, raceId, userId)
            if (race.finishedAt != null) {
                throw conflict(RACE_OVER)
            }
            // The first reading: the wall-time check below and the lock's insert, nothing else.
            val now = clock.millis()
            if (request.finishMs <= 0) {
                throw BadRequestException("The finish time must be positive.")
            }
            if (request.finishMs > now - race.startedAt) {
                throw BadRequestException("That finish time is longer than the race has been running.")
            }
            if (request.finishMs < properties.floorMs(race.correctCount)) {
                throw BadRequestException("That finish time is faster than your right answers allow.")
            }

            val gold = properties.gold
            transactionTemplate.execute {
                // The wallet row first, always before the race row: two finishes of the person in this
                // course wait here one after the other, so the count below sees the other's result.
                raceWalletRepo.lock(userId, race.courseId, now)
                // The second reading, taken holding the lock, dates everything below: a finish that waited
                // here for another one is dated after it, and one that waited across midnight is of the new day.
                val lockedAt = clock.millis()
                // The counts, wrong numbers and gold come from the finishing update, not the read above:
                // an answer may have landed in between. The floor needs no second check, since counts
                // only rise and a higher right count only lowers the floor.
                val counts = raceRepo.markFinished(race.id, lockedAt) ?: throw conflict(RACE_OVER)
                val wrongSeqs: List<Int> = JSON.readValue(counts.wrongSeqs)
                val finishedToday = raceResultRepo.countByUserIdAndCourseIdAndCreatedAtGreaterThanEqual(
                    userId, race.courseId, gold.dayStartMs(lockedAt)
                )
                val limitReached = finishedToday >= gold.paidRacesPerDay
                val paid = if (limitReached) 0 else minOf(counts.gold, gold.maxPerRace)
                val result = RaceResult(
                    userId = userId,
                    courseId = race.courseId,
                    moduleId = race.moduleId,
                    finishMs = request.finishMs,
                    correctCount = counts.correctCount,
                    wrongCount = counts.wrongCount,
                    seed = race.seed,
                    gold = paid,
                    createdAt = lockedAt
                )
                val saved = raceResultRepo.save(result)
                if (paid > 0) {
                    raceWalletRepo.add(userId, race.courseId, paid, lockedAt)
                }
                raceMapper.toResponse(saved, shownKey(race.answerKey, wrongSeqs), limitReached)
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun leaderboard(courseId: String, moduleId: String?, userId: String): Mono<LeaderboardResponse> {
        return Mono.fromCallable {
            requireEnrolled(courseId, userId)

            val best = if (moduleId == null) {
                raceResultRepo.findBestPerUserInCourse(courseId)
            } else {
                raceResultRepo.findBestPerUserInModule(courseId, moduleId)
            }
            val mine = if (moduleId == null) {
                raceResultRepo.findTopByUserIdAndCourseIdAndModuleIdIsNullOrderByFinishMsAscCreatedAtAsc(userId, courseId)
            } else {
                raceResultRepo.findTopByUserIdAndCourseIdAndModuleIdOrderByFinishMsAscCreatedAtAsc(userId, courseId, moduleId)
            }

            val userIds = best.map { it.userId }.toSet() + listOfNotNull(mine?.userId)
            val users = userRepo.findAllById(userIds).associateBy { it.id }
            // Each racer's look in this course, for the page's people in one query: never the account's.
            val looks = raceGarageRepo.looks(courseId, userIds)

            LeaderboardResponse(
                rows = best.map { raceMapper.toRow(it, users[it.userId], looks[it.userId]) },
                mine = mine?.let { raceMapper.toRow(it, users[it.userId], looks[it.userId]) }
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    override fun wallet(courseId: String, userId: String): Mono<WalletResponse> {
        return Mono.fromCallable {
            requireEnrolled(courseId, userId)
            // Read without a lock or a transaction: a draw landing between these reads can show one
            // part before it and one after, which the next read puts right.
            val drawn = raceDrawRepo.owned(userId, courseId)
            val counters = raceGarageRepo.allCounters(userId, courseId)
            WalletResponse(
                gold = raceWalletRepo.balance(userId, courseId) ?: 0,
                look = raceGarageRepo.look(userId, courseId),
                owned = properties.items.filter { it.tier == Item.Tier.STARTER || it.id in drawn }.map { it.id },
                draws = WalletDraws(
                    character = guarantees(counters.getValue(Item.Kind.CHARACTER)),
                    kart = guarantees(counters.getValue(Item.Kind.KART))
                )
            )
        }.subscribeOn(Schedulers.boundedElastic())
    }

    // A starter of each kind, or an item of that kind the person has drawn in this course. Anything
    // else, an unknown id included, is refused whatever its shape.
    override fun saveLook(courseId: String, userId: String, request: SaveLookRequest): Mono<RaceLook> {
        return Mono.fromCallable {
            requireEnrolled(courseId, userId)
            val characterId = request.characterId
            val kartId = request.kartId
            if (characterId.isNullOrBlank() || kartId.isNullOrBlank()) {
                throw BadRequestException("Choose a character and a kart.")
            }
            if (!owns(userId, courseId, Item.Kind.CHARACTER, characterId)) {
                throw BadRequestException("That character is not one of yours.")
            }
            if (!owns(userId, courseId, Item.Kind.KART, kartId)) {
                throw BadRequestException("That kart is not one of yours.")
            }
            raceGarageRepo.saveLook(userId, courseId, RaceLook(characterId, kartId), clock.millis())
        }.subscribeOn(Schedulers.boundedElastic())
    }

    /** True when [id] is an item of [kind] that the person owns in the course: a starter, or one drawn there. */
    private fun owns(userId: String, courseId: String, kind: Item.Kind, id: String): Boolean {
        val item = properties.item(id)?.takeIf { it.kind == kind } ?: return false
        return item.tier == Item.Tier.STARTER || raceDrawRepo.owns(userId, courseId, id)
    }

    override fun draw(courseId: String, userId: String, request: DrawRequest): Mono<DrawResponse> {
        return Mono.fromCallable {
            requireEnrolled(courseId, userId)
            val kind = Item.Kind.fromWire(request.kind)
                ?: throw BadRequestException("Choose the Character tab or the Kart tab to draw from.")
            val count = request.count
            val draw = properties.draw
            val price = count?.let { draw.price(it) } ?: throw BadRequestException("You can draw 1 or 10 at a time.")
            // The first reading: the insert of a wallet row the lock creates, nothing else.
            val now = clock.millis()

            transactionTemplate.execute {
                // The wallet row first, as the finish takes it: two draws, or a draw and a finish, of the
                // person in this course run one after the other from here. Everything below is read and
                // written holding it.
                val balance = raceWalletRepo.lock(userId, courseId, now)
                if (balance < price) {
                    // Thrown inside the transaction: the wallet row the lock may have created rolls back too.
                    throw BadRequestException("You need $price gold for this draw and have $balance.")
                }
                // The second reading, holding the lock, dates every row this draw writes.
                val lockedAt = clock.millis()
                raceGarageRepo.create(userId, courseId, lockedAt)
                val counters = raceGarageRepo.counters(userId, courseId, kind)
                val owned = raceDrawRepo.owned(userId, courseId)

                val outcomes = decideDraws(draw, properties.pool(kind), counters, owned, count!!, drawRandom)

                raceDrawRepo.grant(userId, courseId, outcomes.filter { it.isNew }.map { it.item.id }, lockedAt)
                raceDrawRepo.record(userId, courseId, kind, outcomes, lockedAt)
                val refunds = outcomes.sumOf { it.refund }
                raceWalletRepo.add(userId, courseId, refunds - price, lockedAt)
                val after = outcomes.last().counters
                raceGarageRepo.saveCounters(userId, courseId, kind, after)

                DrawResponse(
                    results = outcomes.map { DrawResult(it.item.id, it.item.tier.wire, it.isNew, it.refund) },
                    gold = balance - price + refunds,
                    untilRare = untilRare(draw, after),
                    untilLegendary = untilLegendary(draw, after)
                )
            }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun guarantees(counters: DrawCounters) =
        DrawGuarantees(untilRare(properties.draw, counters), untilLegendary(properties.draw, counters))

    /** Another user's race, or one under another course, is not found: it is not the caller's to see. */
    private fun findRace(courseId: String, raceId: String, userId: String): Race {
        return raceRepo.findByIdAndUserId(raceId, userId)?.takeIf { it.courseId == courseId }
            ?: throw ResourceNotFoundException("That race was not found.")
    }

    private fun conflict(message: String) = ResponseStatusException(HttpStatus.CONFLICT, message)

    private fun requireCourse(courseId: String) {
        if (!courseRepo.existsById(courseId)) {
            throw ResourceNotFoundException("Course not found with id: $courseId")
        }
    }

    private fun requireEnrolled(courseId: String, userId: String) {
        requireCourse(courseId)
        if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
            throw UnauthorizedException(NOT_ENROLLED)
        }
    }

    private companion object {
        /** The `choice` that a timeout stands for: it matches no key, so it counts as wrong. */
        const val TIMEOUT = -1
        const val NOT_ENROLLED = "You need an active enrollment in this course to race"
        const val NOT_IN_RACE = "That question is not part of this race."
        const val RACE_OVER = "This race is already finished."
        /** The most questions one Add takes. */
        const val MAX_ADDED = 100
        /** The longest question text the Add and the change take, counted after trimming. */
        const val MAX_TEXT_LENGTH = 1000
        /** The longest option the Add and the change take, counted after trimming. */
        const val MAX_OPTION_LENGTH = 200
        /** The most options a question takes on the Add and the change. */
        const val NEW_OPTIONS = 4
        /** The most options the old whole-bank save takes, for the web app deployed before the Add. */
        const val OLD_SAVE_OPTIONS = 6
        val JSON = jacksonObjectMapper()
    }
}

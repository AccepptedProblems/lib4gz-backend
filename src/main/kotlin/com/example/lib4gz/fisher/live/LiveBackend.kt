package com.example.lib4gz.fisher.live

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.fisher.engine.Out
import com.example.lib4gz.fisher.model.entity.FisherGameQuestion
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.service.FisherGameStore
import com.example.lib4gz.fisher.service.SaveAnswer
import com.example.lib4gz.fisher.service.StartQuestions
import com.example.lib4gz.fisher.service.TakenGame
import com.example.lib4gz.fisher.service.UNFINISHED
import com.example.lib4gz.fisher.service.shownName

/**
 * Everything the rooms read or write in the database. Every call blocks: the rooms make them on their
 * blocking threads, never on a room's thread. Tests replace it with one in memory.
 */
interface LiveBackend {

    /** The id of [courseId]'s unfinished game, or null. An expired one is found here and refused by [takeOver]. */
    fun unfinishedGame(courseId: String): String?

    fun takeOver(gameId: String, at: Long): TakenGame?

    /** A REFUSED answer also says whether the game's row was closed by its host over REST. */
    fun save(gameId: String, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>?): SaveAnswer

    /**
     * Whether the room that took [gameId] over with [counter] still holds it: REFUSED, with the row's host mark, as a
     * save would be, once the counter has moved (an end over REST, or a takeover by another server). Writes nothing.
     * Throws on a database error; the room then lets in the people waiting for it.
     */
    fun check(gameId: String, counter: Int): SaveAnswer

    fun startLook(userId: String, courseId: String): String

    /** Each person's shown name: their name, or their username when the name is blank. */
    fun shownNames(userIds: Collection<String>): Map<String, String>

    fun questionsForStart(courseId: String, quizId: String): StartQuestions
}

/** The real one: the saves of [FisherGameStore], and two reads of its own. */
class StoreBackend(
    private val store: FisherGameStore,
    private val fisherGameRepo: FisherGameRepo,
    private val userRepo: UserRepo
) : LiveBackend {

    override fun unfinishedGame(courseId: String): String? =
        fisherGameRepo.findByCourseIdAndStateIn(courseId, UNFINISHED).firstOrNull()?.id

    override fun takeOver(gameId: String, at: Long): TakenGame? = store.takeOver(gameId, at)

    override fun save(gameId: String, counter: Int, save: Out.Save, startCopy: List<FisherGameQuestion>?): SaveAnswer =
        store.save(gameId, counter, save, startCopy)

    override fun check(gameId: String, counter: Int): SaveAnswer = store.check(gameId, counter)

    override fun startLook(userId: String, courseId: String): String = store.startLook(userId, courseId)

    override fun shownNames(userIds: Collection<String>): Map<String, String> =
        if (userIds.isEmpty()) emptyMap() else userRepo.findAllById(userIds.toSet()).associate { it.id to shownName(it) }

    override fun questionsForStart(courseId: String, quizId: String): StartQuestions = store.questionsForStart(courseId, quizId)
}

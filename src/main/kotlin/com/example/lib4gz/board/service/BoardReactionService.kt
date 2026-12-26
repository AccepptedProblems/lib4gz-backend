package com.example.lib4gz.board.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.board.model.entity.BoardReaction
import com.example.lib4gz.board.repo.BoardReactionRepo
import com.example.lib4gz.common.exception.BadRequestException
import jakarta.persistence.EntityManager
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** The caller's own reactions. Each call may be repeated. `emoji` is the raw path text. */
interface BoardReactionService {

    fun reactToNote(noteId: String, userId: String, emoji: String): Mono<Void>

    fun unreactToNote(noteId: String, userId: String, emoji: String): Mono<Void>

    fun reactToComment(commentId: String, userId: String, emoji: String): Mono<Void>

    fun unreactToComment(commentId: String, userId: String, emoji: String): Mono<Void>
}

/**
 * No call takes the lesson's lock: a whole class may react at once. The foreign key refuses a reaction on
 * what is gone, and the unique rule a second one. Nothing here is `@Transactional`.
 */
@Service
class BoardReactionServiceImpl(
    private val boardAccess: BoardAccess,
    private val boardReactionRepo: BoardReactionRepo,
    private val userRepo: UserRepo,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager
) : BoardReactionService {

    override fun reactToNote(noteId: String, userId: String, emoji: String): Mono<Void> = react(noteId, userId, {
        boardAccess.ofLessonOfNote(noteId, userId)
        BoardReaction(noteId = noteId, user = userRepo.getReferenceById(userId), emoji = parse(emoji))
    })

    override fun reactToComment(commentId: String, userId: String, emoji: String): Mono<Void> = react(commentId, userId, {
        boardAccess.ofLessonOfComment(commentId, userId)
        BoardReaction(commentId = commentId, user = userRepo.getReferenceById(userId), emoji = parse(emoji))
    })

    override fun unreactToNote(noteId: String, userId: String, emoji: String): Mono<Void> = blocking {
        boardAccess.ofLessonOfNote(noteId, userId)
        boardReactionRepo.remove(noteId, userId, parse(emoji))
    }

    override fun unreactToComment(commentId: String, userId: String, emoji: String): Mono<Void> = blocking {
        boardAccess.ofLessonOfComment(commentId, userId)
        boardReactionRepo.remove(commentId, userId, parse(emoji))
    }

    /** [allowed] checks the caller, then answers the reaction to store. */
    private fun react(targetId: String, userId: String, allowed: () -> BoardReaction): Mono<Void> = Mono.fromCallable {
        try {
            transactionTemplate.underNote {
                val reaction = allowed()
                if (!boardReactionRepo.has(targetId, userId, reaction.emoji)) {
                    entityManager.persist(reaction)
                    // Through the repository, which turns a broken rule into Spring's exception.
                    boardReactionRepo.flush()
                }
            }
        } catch (e: DataIntegrityViolationException) {
            // The same press arrived twice at once. Caught out here: the broken insert ended its transaction.
            if (!e.isDuplicate()) throw e
        }
    }.subscribeOn(Schedulers.boundedElastic()).then()

    private fun blocking(work: () -> Any): Mono<Void> =
        Mono.fromCallable { transactionTemplate.underNote(work) }.subscribeOn(Schedulers.boundedElastic()).then()

    private fun parse(emoji: String): BoardEmoji =
        BoardEmoji.entries.firstOrNull { it.name == emoji } ?: throw BadRequestException(NO_SUCH_REACTION)

    companion object {
        const val NO_SUCH_REACTION = "The board has no such reaction."
    }
}

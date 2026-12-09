package com.example.lib4gz.fisher.repo

import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGameState
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface FisherGameRepo : JpaRepository<FisherGame, String>, FisherGamePageRepo {

    // Reads with no lock. A read that finds an expired game ends it through a locking query below,
    // in a transaction of its own, never on the row read here.

    fun findByCourseIdAndStateIn(courseId: String, states: Collection<FisherGameState>): List<FisherGame>

    fun findByIdAndCourseId(id: String, courseId: String): FisherGame?

    /** A course's newest finished games. */
    fun findTop20ByCourseIdAndStateOrderByFinishedAtDesc(courseId: String, state: FisherGameState): List<FisherGame>

    // Locking reads: the row is locked until the transaction ends and read as it is after any write
    // this waited on. A row whose state left [states] while this waited is not returned.

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM FisherGame g WHERE g.id = :id")
    fun lockById(id: String): FisherGame?

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM FisherGame g WHERE g.id = :id AND g.courseId = :courseId")
    fun lockByIdAndCourseId(id: String, courseId: String): FisherGame?

    /** Every game in [states], over all courses, in id order so two such locks never deadlock. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM FisherGame g WHERE g.state IN :states ORDER BY g.id")
    fun lockByStateIn(states: Collection<FisherGameState>): List<FisherGame>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM FisherGame g WHERE g.quizId = :quizId AND g.state IN :states ORDER BY g.id")
    fun lockByQuizIdAndStateIn(quizId: String, states: Collection<FisherGameState>): List<FisherGame>

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM FisherGame g WHERE g.courseId = :courseId AND g.state IN :states ORDER BY g.id")
    fun lockByCourseIdAndStateIn(courseId: String, states: Collection<FisherGameState>): List<FisherGame>

    /**
     * Serialises every open over all courses until the transaction ends: the count of unfinished games
     * and the insert of a new one run one open at a time. Answers 1.
     */
    @Query("SELECT COUNT(*) FROM (SELECT pg_advisory_xact_lock(:key)) l", nativeQuery = true)
    fun lockOpens(key: Long): Long
}

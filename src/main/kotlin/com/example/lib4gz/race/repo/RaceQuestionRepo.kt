package com.example.lib4gz.race.repo

import com.example.lib4gz.race.model.entity.RaceQuestion
import com.example.lib4gz.race.model.payload.GameQuestionModuleCount
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface RaceQuestionRepo : JpaRepository<RaceQuestion, String>, RaceQuestionPageRepo {

    fun findByCourseIdOrderByOrderIndexAscCreatedAtAsc(courseId: String): List<RaceQuestion>

    fun findByCourseId(courseId: String): List<RaceQuestion>

    fun findByCourseIdAndModuleId(courseId: String, moduleId: String): List<RaceQuestion>

    /**
     * The course's shown questions counted per module, by module id. A module with none is absent. The
     * entity's @Where adds `deleted_at IS NULL`, so the counts match what the list and the page show.
     */
    @Query(
        "SELECT new com.example.lib4gz.race.model.payload.GameQuestionModuleCount(q.moduleId, COUNT(q)) " +
            "FROM RaceQuestion q WHERE q.courseId = :courseId GROUP BY q.moduleId ORDER BY q.moduleId"
    )
    fun countByModule(courseId: String): List<GameQuestionModuleCount>

    /** The bank's last question, by place. */
    fun findTopByCourseIdOrderByOrderIndexDesc(courseId: String): RaceQuestion?

    /**
     * One shown question of the course, locked until the transaction ends. A question hidden by a
     * delete that commits while this waits is not found, so a change never brings it back.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByIdAndCourseId(id: String, courseId: String): RaceQuestion?

    // The hide* updates serve a parent's delete. `NOW()` is the transaction's start, the same value
    // the parent's own `@SQLDelete` writes, so one timestamp finds the whole delete.

    @Modifying
    @Query(
        "UPDATE race_questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE module_id = :moduleId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByModuleId(moduleId: String): Int

    @Modifying
    @Query(
        "UPDATE race_questions SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE course_id = :courseId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByCourseId(courseId: String): Int
}

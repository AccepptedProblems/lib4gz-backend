package com.example.lib4gz.courses.repo

import com.example.lib4gz.courses.model.entity.Lesson
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/**
 * Lightweight projection used by aggregate endpoints to authorize on a lesson
 * without hydrating the lesson, module, course, or creator entities. Reads only
 * the FK columns already present on the joined rows.
 */
data class LessonCourseAuthView(val courseId: String, val creatorId: String)

/** A lesson's place and title, read without its entity, whose summary would be one more query for each lesson. */
data class LessonTitleView(val moduleId: String, val title: String, val orderIndex: Int)

@Repository
interface LessonRepo : JpaRepository<Lesson, String> {

    fun findByModule_IdOrderByOrderIndexAscCreatedAtAsc(moduleId: String): List<Lesson>

    fun findByModule_Id(moduleId: String): List<Lesson>

    @Query("SELECT MAX(l.orderIndex) FROM Lesson l WHERE l.module.id = :moduleId")
    fun findMaxOrderIndexByModuleId(moduleId: String): Int?

    fun countByModule_Id(moduleId: String): Long

    @Query("SELECT l FROM Lesson l WHERE l.module.course.id = :courseId")
    fun findByCourseId(courseId: String): List<Lesson>

    @Query(
        "SELECT new com.example.lib4gz.courses.repo.LessonTitleView(m.id, l.title, l.orderIndex) " +
                "FROM Lesson l JOIN l.module m WHERE m.course.id = :courseId"
    )
    fun findTitlesByCourseId(courseId: String): List<LessonTitleView>

    @Query(
        "SELECT new com.example.lib4gz.courses.repo.LessonCourseAuthView(c.id, c.createdBy.id) " +
                "FROM Lesson l JOIN l.module m JOIN m.course c WHERE l.id = :lessonId"
    )
    fun findCourseAuthByLessonId(lessonId: String): LessonCourseAuthView?

    // The hide* updates serve a parent's delete. `NOW()` is the transaction's start, the same value
    // the parent's own `@SQLDelete` writes, so one timestamp finds the whole delete.

    @Modifying
    @Query(
        "UPDATE lessons SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE module_id = :moduleId AND deleted_at IS NULL",
        nativeQuery = true
    )
    fun hideByModuleId(moduleId: String): Int

    @Modifying
    @Query(
        "UPDATE lessons SET deleted_at = CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint) " +
            "WHERE deleted_at IS NULL AND module_id IN (SELECT id FROM modules WHERE course_id = :courseId)",
        nativeQuery = true
    )
    fun hideByCourseId(courseId: String): Int
}
package com.example.lib4gz.courses.repo

import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

@Repository
interface EnrollmentRepo : JpaRepository<Enrollment, String>, EnrollmentPageRepo {

    fun findByUser_Id(userId: String): List<Enrollment>

    fun findByCourse_IdAndUser_Id(courseId: String, userId: String): Enrollment?

    /**
     * The person's enrollment, locked until the transaction ends and read as it is after any write
     * this waited on. Locks nothing when there is no row.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM Enrollment e WHERE e.course.id = :courseId AND e.user.id = :userId")
    fun lockByCourseIdAndUserId(courseId: String, userId: String): Enrollment?

    /** The enrollment with this id, locked as [lockByCourseIdAndUserId] locks it. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM Enrollment e WHERE e.id = :id")
    fun lockById(id: String): Enrollment?

    fun existsByCourse_IdAndUser_Id(courseId: String, userId: String): Boolean

    fun findByCourse_IdAndStatus(courseId: String, status: EnrollmentStatus): List<Enrollment>

    @Query("SELECT e FROM Enrollment e WHERE e.course.id = :courseId AND e.user.id = :userId AND e.status = 'ACTIVE'")
    fun findActiveEnrollment(courseId: String, userId: String): Enrollment?

    @Query(
        "SELECT e.user.id FROM Enrollment e " +
            "WHERE e.course.id = :courseId AND e.role = 'TEACHER' AND e.status = 'ACTIVE'"
    )
    fun findActiveTeacherIds(courseId: String): List<String>

    fun countByCourse_IdAndStatus(courseId: String, status: EnrollmentStatus): Long

    /**
     * Batched fetch of the caller's enrollments across many courses.
     * Used by `GET /me/courses` and list endpoints to populate `myEnrollment` without N+1.
     */
    fun findByCourse_IdInAndUser_Id(courseIds: Collection<String>, userId: String): List<Enrollment>
}
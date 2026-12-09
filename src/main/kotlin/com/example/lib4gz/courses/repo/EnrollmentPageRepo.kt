package com.example.lib4gz.courses.repo

import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import jakarta.persistence.EntityManager

/** Sort values of the last row of a page: the next page starts after it. */
data class EnrollmentKey(val createdAt: Long, val id: String)

interface EnrollmentPageRepo {

    /**
     * A course's enrollments newest first by (createdAt, id), the user fetched with each row.
     * [statuses] empty means every state. [searchPattern] is a LIKE pattern escaped with `!`,
     * matched against the user's name or email without case. [after] null means the first page.
     */
    fun findCoursePage(
        courseId: String,
        statuses: Set<EnrollmentStatus>,
        searchPattern: String?,
        after: EnrollmentKey?,
        max: Int,
    ): List<Enrollment>
}

/** Spring Data picks this up by name as the implementation of [EnrollmentPageRepo]. */
class EnrollmentPageRepoImpl(private val em: EntityManager) : EnrollmentPageRepo {

    override fun findCoursePage(
        courseId: String,
        statuses: Set<EnrollmentStatus>,
        searchPattern: String?,
        after: EnrollmentKey?,
        max: Int,
    ): List<Enrollment> {
        val jpql = StringBuilder("SELECT e FROM Enrollment e JOIN FETCH e.user u WHERE e.course.id = :courseId")
        if (statuses.isNotEmpty()) jpql.append(" AND e.status IN :statuses")
        if (searchPattern != null) {
            jpql.append(" AND (LOWER(u.name) LIKE LOWER(:pattern) ESCAPE '!' OR LOWER(u.email) LIKE LOWER(:pattern) ESCAPE '!')")
        }
        if (after != null) {
            jpql.append(" AND e.createdAt <= :afterCreatedAt AND (e.createdAt < :afterCreatedAt OR (e.createdAt = :afterCreatedAt AND e.id < :afterId))")
        }
        jpql.append(" ORDER BY e.createdAt DESC, e.id DESC")

        val query = em.createQuery(jpql.toString(), Enrollment::class.java)
            .setParameter("courseId", courseId)
            .setMaxResults(max)
        if (statuses.isNotEmpty()) query.setParameter("statuses", statuses)
        if (searchPattern != null) query.setParameter("pattern", searchPattern)
        if (after != null) {
            query.setParameter("afterCreatedAt", after.createdAt)
            query.setParameter("afterId", after.id)
        }
        return query.resultList
    }
}

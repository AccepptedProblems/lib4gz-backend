package com.example.lib4gz.board.repo

import com.example.lib4gz.auth.model.entity.User
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** What the board shows of one person. Never the email. */
data class BoardPersonRow(val id: String, val name: String, val username: String, val avatarUrl: String?)

private const val PERSON = "SELECT new com.example.lib4gz.board.repo.BoardPersonRow(u.id, u.name, u.username, u.avatarUrl) FROM User u "

/** The name [BoardPersonRow] is shown by. */
private const val SHOWN_NAME = "CASE WHEN TRIM(u.name) = '' THEN u.username ELSE u.name END"

// Between these two, a text without case and accents: taken apart into letters and marks, the marks dropped.
// Unicode takes no Đ apart, so it is named. LOWER comes last, where a database that knows only ASCII still can.
private const val PLAIN = "LOWER(TRANSLATE(REGEXP_REPLACE(NORMALIZE("
private const val END_PLAIN = ", NFD), '[\u0300-\u036f]', '', 'g'), '\u0110\u0111', 'dd'))"

/** Reads the columns of a person one by one, for `BoardPerson`. Checks no access. */
@Repository
interface BoardPeopleRepo : org.springframework.data.repository.Repository<User, String> {

    /** Whoever these ids name, in no order, members of anything or not. */
    @Query("$PERSON WHERE u.id IN :ids")
    fun findPeople(ids: Collection<String>): List<BoardPersonRow>

    /**
     * The course's creator and everyone with an ACTIVE enrollment, each once, by name: the people
     * `EnrollmentService.isEnrolledInCourse` says yes for. [pattern] is a LIKE pattern escaped with `!`,
     * matched against the shown name without case or accents. Each row: id, name, username and avatar.
     */
    @Query(
        value = "SELECT u.id, u.name, u.username, u.avatar_url FROM users u " +
            "WHERE u.id IN (SELECT c.created_by FROM courses c WHERE c.id = :courseId " +
            "UNION SELECT e.user_id FROM enrollments e WHERE e.course_id = :courseId AND e.status = 'ACTIVE') " +
            "AND $PLAIN$SHOWN_NAME$END_PLAIN LIKE $PLAIN:pattern$END_PLAIN ESCAPE '!' ORDER BY LOWER($SHOWN_NAME), u.id",
        nativeQuery = true
    )
    fun findPeopleOfCourse(courseId: String, pattern: String, limit: Limit): List<Array<Any?>>
}

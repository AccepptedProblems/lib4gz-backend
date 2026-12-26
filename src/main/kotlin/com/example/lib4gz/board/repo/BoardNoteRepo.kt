package com.example.lib4gz.board.repo

import com.example.lib4gz.board.model.entity.BoardColor
import com.example.lib4gz.board.model.entity.BoardNote
import com.example.lib4gz.board.model.entity.BoardNoteText
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** Where one note lies and whose it is. */
data class BoardSpot(val noteId: String, val authorId: String, val x: Int, val y: Int)

/** The board a note or a comment lies on. */
interface BoardPlace {
    val lessonId: String
    val courseId: String
}

/** What a line of the bell about a note names, and who wrote the note. */
data class BoardNoticeTitles(val courseTitle: String, val lessonTitle: String, val noteAuthorId: String)

/** One note of a course. It holds no entity: a [BoardNote] loads its author with a statement of its own. */
data class BoardCourseNoteRow(
    override val id: String,
    override val lessonId: String,
    val lessonTitle: String,
    override val content: String,
    override val editedAt: Long?,
    val createdAt: Long
) : BoardNoteText

/** What the board shows of one note. It reads the author's columns one by one: never the email. */
data class BoardFaceRow(
    val id: String,
    val x: Int,
    val y: Int,
    val tilt: Double,
    val color: BoardColor,
    val authorId: String,
    val authorName: String,
    val authorUsername: String,
    val authorAvatarUrl: String?,
    val reactionCount: Long,
    val commentCount: Long,
    val createdAt: Long
)

private const val LESSONS = "FROM lessons l JOIN modules m ON m.id = l.module_id JOIN courses c ON c.id = m.course_id "

private const val VISIBLE = "l.deleted_at IS NULL AND m.deleted_at IS NULL AND c.deleted_at IS NULL"

private const val VISIBLE_LESSON = "SELECT m.course_id $LESSONS WHERE l.id = :lessonId AND $VISIBLE"

private const val PLACE = "SELECT l.id AS \"lessonId\", m.course_id AS \"courseId\" $LESSONS JOIN board_notes n ON n.lesson_id = l.id "

private const val FACE =
    "SELECT new com.example.lib4gz.board.repo.BoardFaceRow(" +
        "n.id, n.x, n.y, n.tilt, n.color, a.id, a.name, a.username, a.avatarUrl, " +
        "(SELECT COUNT(r) FROM BoardReaction r WHERE r.noteId = n.id), " +
        "(SELECT COUNT(k) FROM BoardComment k WHERE k.noteId = n.id), n.createdAt) " +
        "FROM BoardNote n JOIN n.author a "

/** By the note's own course, which never changes: the index that holds the notes in this order starts with it. */
private const val COURSE_NOTES =
    "SELECT new com.example.lib4gz.board.repo.BoardCourseNoteRow(n.id, l.id, l.title, n.content, n.editedAt, n.createdAt) " +
        "FROM BoardNote n JOIN Lesson l ON l.id = n.lessonId JOIN l.module m JOIN m.course c " +
        "WHERE n.courseId = :courseId AND l.deletedAt IS NULL AND m.deletedAt IS NULL AND c.deletedAt IS NULL "

private const val NEWEST_NOTES_FIRST = "ORDER BY n.createdAt DESC, n.id DESC"

/** Checks no access. */
@Repository
interface BoardNoteRepo : JpaRepository<BoardNote, String> {

    // These four are native, so no entity's soft-delete filter applies: the statement names each `deleted_at`.

    /** The course of the lesson. Null when the lesson, its module or its course is hidden or missing. */
    @Query(value = VISIBLE_LESSON, nativeQuery = true)
    fun findVisibleCourseId(lessonId: String): String?

    /**
     * The same, holding the lesson's row until the transaction ends: the one lock of its board. It is the
     * lock a delete of the lesson, its module or its course takes when it hides the lesson, so it waits
     * for that delete and then finds no lesson.
     */
    @Query(value = "$VISIBLE_LESSON FOR NO KEY UPDATE OF l", nativeQuery = true)
    fun lockVisibleLesson(lessonId: String): String?

    /** The board of the note. Null when the note is gone, or its lesson, module or course hidden. */
    @Query(value = "$PLACE WHERE n.id = :noteId AND $VISIBLE", nativeQuery = true)
    fun findVisiblePlace(noteId: String): BoardPlace?

    /** [findVisiblePlace] for the note a comment lies under. */
    @Query(value = "$PLACE JOIN board_comments k ON k.note_id = n.id WHERE k.id = :commentId AND $VISIBLE", nativeQuery = true)
    fun findVisiblePlaceOfComment(commentId: String): BoardPlace?

    /** The id alone: a note loaded before the lesson's lock would stay in the session as it was then. */
    @Query("SELECT n.lessonId FROM BoardNote n WHERE n.id = :noteId")
    fun findLessonId(noteId: String): String?

    /**
     * Keeps the note from being deleted until the transaction ends; null when it is gone. It holds up
     * nothing but a delete: other comments, reactions, edits and moves go on.
     */
    @Query(value = "SELECT n.id FROM board_notes n WHERE n.id = :noteId FOR KEY SHARE", nativeQuery = true)
    fun holdNote(noteId: String): String?

    /** [holdNote] for the note a comment lies under. */
    @Query(
        value = "SELECT n.id FROM board_notes n JOIN board_comments c ON c.note_id = n.id " +
            "WHERE c.id = :commentId FOR KEY SHARE OF n",
        nativeQuery = true
    )
    fun holdNoteOfComment(commentId: String): String?

    @Query(
        "SELECT new com.example.lib4gz.board.repo.BoardSpot(n.id, n.author.id, n.x, n.y) " +
            "FROM BoardNote n WHERE n.lessonId = :lessonId"
    )
    fun findSpots(lessonId: String): List<BoardSpot>

    @Query("$FACE WHERE n.lessonId = :lessonId ORDER BY n.createdAt, n.id")
    fun findFaces(lessonId: String): List<BoardFaceRow>

    @Query("$FACE WHERE n.id = :noteId")
    fun findFace(noteId: String): BoardFaceRow?

    /** In no order. A note that is gone has no row. */
    @Query("$FACE WHERE n.id IN :noteIds")
    fun findFacesOf(noteIds: Collection<String>): List<BoardFaceRow>

    @Query("SELECT COUNT(c) > 0 FROM Course c WHERE c.id = :courseId AND c.deletedAt IS NULL")
    fun isCourseVisible(courseId: String): Boolean

    /** The notes of every visible lesson of the course, newest first. */
    @Query("$COURSE_NOTES $NEWEST_NOTES_FIRST")
    fun findNewestOfCourse(courseId: String, limit: Limit): List<BoardCourseNoteRow>

    /** The same, starting after the note these two values belong to, whether or not it is still there. */
    @Query(
        "$COURSE_NOTES AND n.createdAt <= :createdAt " +
            "AND (n.createdAt < :createdAt OR n.id < :id) $NEWEST_NOTES_FIRST"
    )
    fun findOlderOfCourse(courseId: String, createdAt: Long, id: String, limit: Limit): List<BoardCourseNoteRow>

    /** Null when the note is gone or its lesson hidden. */
    @Query(
        "SELECT new com.example.lib4gz.board.repo.BoardNoticeTitles(c.title, l.title, n.author.id) " +
            "FROM BoardNote n JOIN Lesson l ON l.id = n.lessonId JOIN l.module m JOIN m.course c WHERE n.id = :noteId"
    )
    fun findNoticeTitles(noteId: String): BoardNoticeTitles?

    // What a delete would remove, for the teacher's confirmation. The path through the lesson carries its
    // @Where, so already hidden lessons are left out.

    fun countByLessonId(lessonId: String): Long

    @Query("SELECT COUNT(n) FROM BoardNote n WHERE n.lessonId IN (SELECT l.id FROM Lesson l WHERE l.module.id = :moduleId)")
    fun countByModuleId(moduleId: String): Long

    /**
     * Deletes every note under a lesson, a module or a course, for that parent's delete. Call it after the
     * statement that hides the lessons, in the same transaction: that one waits for a pin holding a lesson, and
     * this one then finds its note. A lesson's own hide is still queued in the session by then, so the flush
     * that comes first is what puts it before this statement. The database removes what hangs off a note.
     */
    @Modifying(flushAutomatically = true)
    @Query(
        value = "DELETE FROM board_notes WHERE lesson_id IN (SELECT l.id FROM lessons l JOIN modules m ON m.id = l.module_id " +
            "WHERE :parentId IN (l.id, m.id, m.course_id))",
        nativeQuery = true
    )
    fun deleteUnder(parentId: String): Int
}

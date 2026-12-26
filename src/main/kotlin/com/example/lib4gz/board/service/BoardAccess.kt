package com.example.lib4gz.board.service

import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardPlace
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.service.EnrollmentService
import org.springframework.stereotype.Component

/** Whom a read answers: what a note or a comment shows depends on these two. */
interface BoardCaller {
    val userId: String
    val isTeacher: Boolean
}

/** A caller who may use the board of [lessonId]. */
data class BoardMember(
    override val userId: String,
    val lessonId: String,
    val courseId: String,
    override val isTeacher: Boolean
) : BoardCaller

/** A caller who may read every board of a course. */
data class CourseBoardsMember(override val userId: String, override val isTeacher: Boolean) : BoardCaller

/**
 * Who may use a board: a teacher or an ACTIVE member of its course, while the lesson, its module and its
 * course are all visible. Call it first, inside the transaction of the read or the write it guards.
 */
@Component
class BoardAccess(
    private val boardNoteRepo: BoardNoteRepo,
    private val enrollmentService: EnrollmentService
) {

    /** For a read, and for a write to what hangs off a note. */
    fun ofLesson(lessonId: String, userId: String): BoardMember =
        member(lessonId, boardNoteRepo.findVisibleCourseId(lessonId), userId)

    /** [ofLesson] for the board the note lies on. The note may be gone by now. */
    fun ofLessonOfNote(noteId: String, userId: String): BoardMember =
        ofPlace(boardNoteRepo.findVisiblePlace(noteId), userId)

    /** [ofLesson] for the board whose note the comment lies under. The comment may be gone by now. */
    fun ofLessonOfComment(commentId: String, userId: String): BoardMember =
        ofPlace(boardNoteRepo.findVisiblePlaceOfComment(commentId), userId)

    /** The same rule for all the boards of a course at once, for a read. */
    fun ofCourse(courseId: String, userId: String): CourseBoardsMember {
        // A hidden course has no members, so only a refusal has to ask which of the two it is.
        if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
            throw if (boardNoteRepo.isCourseVisible(courseId)) UnauthorizedException(MEMBERS_ONLY) else removed()
        }
        return CourseBoardsMember(userId, enrollmentService.isTeacherInCourse(courseId, userId))
    }

    /** For a write to the notes: holds the lesson's row until the transaction ends. Load no note of the board before it. */
    fun lockLesson(lessonId: String, userId: String): BoardMember =
        member(lessonId, boardNoteRepo.lockVisibleLesson(lessonId), userId)

    /** [lockLesson] for the board the note lies on. The note may be gone by now: load it after this. */
    fun lockLessonOfNote(noteId: String, userId: String): BoardMember =
        lockLesson(boardNoteRepo.findLessonId(noteId) ?: throw removed(), userId)

    private fun ofPlace(place: BoardPlace?, userId: String): BoardMember =
        if (place == null) throw removed() else member(place.lessonId, place.courseId, userId)

    private fun member(lessonId: String, courseId: String?, userId: String): BoardMember {
        if (courseId == null) throw removed()
        if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
            // A course deleted since the lesson was looked up has no members either.
            throw if (boardNoteRepo.findVisibleCourseId(lessonId) == null) removed() else UnauthorizedException(MEMBERS_ONLY)
        }
        return BoardMember(userId, lessonId, courseId, enrollmentService.isTeacherInCourse(courseId, userId))
    }

    companion object {
        const val REMOVED = "This was removed."
        const val MEMBERS_ONLY = "Only members of this course can use its board."

        fun removed() = ResourceNotFoundException(REMOVED)
    }
}

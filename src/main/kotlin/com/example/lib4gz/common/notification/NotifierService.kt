package com.example.lib4gz.common.notification

import com.example.lib4gz.common.notification.email.EmailSender
import com.example.lib4gz.common.notification.inbox.InboxEvent
import com.example.lib4gz.common.notification.inbox.InboxWriter
import com.example.lib4gz.common.notification.inbox.NotificationType
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * How the app tells a person something, and what it says. Callers name the business event;
 * the wording and the channel are decided here and nowhere else.
 *
 * Blocking on purpose, like [EmailSender]. A code is sent inside the caller's
 * `Mono.fromCallable` + `TransactionTemplate` block, so a delivery failure rolls their writes back.
 * A notice about something that already happened is sent after the commit, and the caller decides
 * that a failure only gets logged.
 *
 * From [enrollmentRequested] on, the methods write or delete lines of the bell. They never throw: a failure is
 * logged here. Call them after the action has committed, never inside its transaction. The person who
 * acted is dropped from the recipients. A line holds the titles as they are now; one about a board also holds the
 * ids of the note and the comment it opens.
 */
interface NotifierService {
    /** The code that proves an address before a sign-up may continue. */
    fun sendRegistrationOtp(email: String, code: String, ttlMinutes: Long)

    /** Tells the address an account no longer uses that it was replaced. */
    fun sendEmailChanged(oldEmail: String, newEmail: String)

    /** A student asked to join a course and waits for a teacher. */
    fun enrollmentRequested(studentId: String, teacherIds: Collection<String>, courseId: String, courseTitle: String)

    /** A teacher let a student into a course. */
    fun enrollmentApproved(teacherId: String, studentId: String, courseId: String, courseTitle: String)

    /** A person is no longer in a course, or withdrew their request to join it: their lines about it go. */
    fun enrollmentEnded(personId: String, courseId: String)

    /** A student handed in work, for the first time or again. */
    fun submissionHandedIn(
        studentId: String, teacherIds: Collection<String>,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    )

    /** A teacher approved a student's submission. */
    fun submissionApproved(
        teacherId: String, studentId: String, submissionId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, exerciseTitle: String
    )

    /** A teacher asked a student to revise a submission. */
    fun revisionRequested(
        teacherId: String, studentId: String, submissionId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, exerciseTitle: String
    )

    /** A teacher marked or commented on a student's answers. */
    fun answersReviewed(
        teacherId: String, studentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    )

    /** A teacher wrote a review of a student's work in a lesson. */
    fun lessonReviewed(
        teacherId: String, studentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    )

    /** Someone commented on a person's note on a lesson's board. */
    fun boardNoteCommented(
        actorId: String, noteAuthorId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String
    )

    /** Someone answered a person's comment, [answeredCommentId], with [commentId]. */
    fun boardCommentReplied(
        actorId: String, commentAuthorId: String, answeredCommentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String
    )

    /** Someone tagged people in a comment, or in the note's own text when [commentId] is null. */
    fun boardMentioned(
        actorId: String, taggedIds: Collection<String>,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String?
    )
}

@Service
class NotifierServiceImpl(
    private val emailSender: EmailSender,
    private val inboxWriter: InboxWriter
) : NotifierService {

    override fun sendRegistrationOtp(email: String, code: String, ttlMinutes: Long) {
        val subject = "Your Lib4GZ sign-up code"
        emailSender.send(
            email,
            subject,
            """
            |$subject: $code
            |
            |The code expires in $ttlMinutes minutes. If you did not ask for it, ignore this email.
            """.trimMargin()
        )
    }

    // No "if this was not you" line yet: there is no password reset to point people to.
    override fun sendEmailChanged(oldEmail: String, newEmail: String) =
        emailSender.send(
            oldEmail,
            "Your Lib4GZ email was changed",
            """
            |The email on your Lib4GZ account changed from $oldEmail to $newEmail on ${LocalDate.now()}.
            |
            |If this was you, there is nothing to do.
            """.trimMargin()
        )

    override fun enrollmentRequested(studentId: String, teacherIds: Collection<String>, courseId: String, courseTitle: String) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.ENROLLMENT_REQUESTED,
                recipientIds = teacherIds,
                actorId = studentId,
                courseId = courseId,
                lessonId = null,
                groupId = courseId,
                params = mapOf("courseTitle" to courseTitle)
            )
        )

    override fun enrollmentApproved(teacherId: String, studentId: String, courseId: String, courseTitle: String) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.ENROLLMENT_APPROVED,
                recipientIds = listOf(studentId),
                actorId = teacherId,
                courseId = courseId,
                lessonId = null,
                groupId = courseId,
                params = mapOf("courseTitle" to courseTitle)
            )
        )

    override fun enrollmentEnded(personId: String, courseId: String) =
        inboxWriter.deleteLinesOfCourse(personId, courseId)

    override fun submissionHandedIn(
        studentId: String, teacherIds: Collection<String>,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.SUBMISSION_HANDED_IN,
                recipientIds = teacherIds,
                actorId = studentId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = lessonId,
                params = mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle)
            )
        )

    override fun submissionApproved(
        teacherId: String, studentId: String, submissionId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, exerciseTitle: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.SUBMISSION_APPROVED,
                recipientIds = listOf(studentId),
                actorId = teacherId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = submissionId,
                params = mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle, "exerciseTitle" to exerciseTitle)
            )
        )

    override fun revisionRequested(
        teacherId: String, studentId: String, submissionId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, exerciseTitle: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.REVISION_REQUESTED,
                recipientIds = listOf(studentId),
                actorId = teacherId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = submissionId,
                params = mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle, "exerciseTitle" to exerciseTitle)
            )
        )

    override fun answersReviewed(
        teacherId: String, studentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.ANSWERS_REVIEWED,
                recipientIds = listOf(studentId),
                actorId = teacherId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = lessonId,
                params = mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle)
            )
        )

    override fun lessonReviewed(
        teacherId: String, studentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.LESSON_REVIEWED,
                recipientIds = listOf(studentId),
                actorId = teacherId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = lessonId,
                params = mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle)
            )
        )

    override fun boardNoteCommented(
        actorId: String, noteAuthorId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.BOARD_NOTE_COMMENTED,
                recipientIds = listOf(noteAuthorId),
                actorId = actorId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = noteId,
                params = boardParams(courseTitle, lessonTitle, noteId, commentId)
            )
        )

    override fun boardCommentReplied(
        actorId: String, commentAuthorId: String, answeredCommentId: String,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.BOARD_COMMENT_REPLIED,
                recipientIds = listOf(commentAuthorId),
                actorId = actorId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = answeredCommentId,
                params = boardParams(courseTitle, lessonTitle, noteId, commentId)
            )
        )

    override fun boardMentioned(
        actorId: String, taggedIds: Collection<String>,
        courseId: String, courseTitle: String, lessonId: String, lessonTitle: String, noteId: String, commentId: String?
    ) =
        inboxWriter.write(
            InboxEvent(
                type = NotificationType.BOARD_MENTIONED,
                recipientIds = taggedIds,
                actorId = actorId,
                courseId = courseId,
                lessonId = lessonId,
                groupId = noteId,
                params = boardParams(courseTitle, lessonTitle, noteId, commentId)
            )
        )

    private fun boardParams(courseTitle: String, lessonTitle: String, noteId: String, commentId: String?): Map<String, String> =
        mapOf("courseTitle" to courseTitle, "lessonTitle" to lessonTitle, "noteId" to noteId) +
            (if (commentId == null) emptyMap() else mapOf("commentId" to commentId))
}

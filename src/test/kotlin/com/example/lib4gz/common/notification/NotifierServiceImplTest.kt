package com.example.lib4gz.common.notification

import com.example.lib4gz.common.notification.email.EmailSender
import com.example.lib4gz.common.notification.inbox.InboxEvent
import com.example.lib4gz.common.notification.inbox.InboxWriter
import com.example.lib4gz.common.notification.inbox.NotificationType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

/** Every message the app sends is made in one class: the wording of its emails, and what each line of the bell holds. */
class NotifierServiceImplTest {

    private val emailSender = mock(EmailSender::class.java)
    private val inboxWriter = mock(InboxWriter::class.java)
    private val notifier = NotifierServiceImpl(emailSender, inboxWriter)

    @Test
    fun `sendRegistrationOtp mails the sign-up code with its expiry`() {
        notifier.sendRegistrationOtp("new@x.com", "123456", 10)

        val (to, subject, body) = sent()
        assertEquals("new@x.com", to)
        assertEquals("Your Lib4GZ sign-up code", subject)
        assertTrue(body.contains("123456"), body)
        assertTrue(body.contains("expires in 10 minutes"), body)
        assertTrue(body.contains("If you did not ask for it, ignore this email."), body)
    }

    @Test
    fun `sendEmailChanged goes to the old address and names both addresses`() {
        notifier.sendEmailChanged("old@x.com", "new@x.com")

        val (to, subject, body) = sent()
        assertEquals("old@x.com", to)
        assertEquals("Your Lib4GZ email was changed", subject)
        assertTrue(body.contains("from old@x.com to new@x.com"), body)
        assertTrue(body.contains("If this was you, there is nothing to do."), body)
        // Nowhere to send people yet: no password reset exists.
        assertFalse(body.contains("not you"), body)
    }

    @Test
    fun `enrollment events go by course and hold its title`() {
        val title = mapOf("courseTitle" to "Course")

        notifier.enrollmentRequested(
            studentId = "usr_s", teacherIds = listOf("usr_t1", "usr_t2"), courseId = "crs_1", courseTitle = "Course"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.ENROLLMENT_REQUESTED, listOf("usr_t1", "usr_t2"), "usr_s", "crs_1", null, "crs_1", title)
        )

        notifier.enrollmentApproved(teacherId = "usr_t", studentId = "usr_s", courseId = "crs_1", courseTitle = "Course")
        verify(inboxWriter).write(
            InboxEvent(NotificationType.ENROLLMENT_APPROVED, listOf("usr_s"), "usr_t", "crs_1", null, "crs_1", title)
        )
    }

    @Test
    fun `the end of an enrollment deletes the person's lines about the course`() {
        notifier.enrollmentEnded(personId = "usr_s", courseId = "crs_1")
        verify(inboxWriter).deleteLinesOfCourse("usr_s", "crs_1")
    }

    @Test
    fun `a hand-in and a teacher's reviews go by lesson and hold two titles`() {
        val titles = mapOf("courseTitle" to "Course", "lessonTitle" to "Lesson")

        notifier.submissionHandedIn(
            studentId = "usr_s", teacherIds = listOf("usr_t1", "usr_t2"),
            courseId = "crs_1", courseTitle = "Course", lessonId = "les_1", lessonTitle = "Lesson"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.SUBMISSION_HANDED_IN, listOf("usr_t1", "usr_t2"), "usr_s", "crs_1", "les_1", "les_1", titles)
        )

        notifier.answersReviewed(
            teacherId = "usr_t", studentId = "usr_s",
            courseId = "crs_1", courseTitle = "Course", lessonId = "les_1", lessonTitle = "Lesson"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.ANSWERS_REVIEWED, listOf("usr_s"), "usr_t", "crs_1", "les_1", "les_1", titles)
        )

        notifier.lessonReviewed(
            teacherId = "usr_t", studentId = "usr_s",
            courseId = "crs_1", courseTitle = "Course", lessonId = "les_1", lessonTitle = "Lesson"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.LESSON_REVIEWED, listOf("usr_s"), "usr_t", "crs_1", "les_1", "les_1", titles)
        )
    }

    @Test
    fun `an approval and a revision request go by submission and hold three titles`() {
        val titles = mapOf("courseTitle" to "Course", "lessonTitle" to "Lesson", "exerciseTitle" to "Exercise")

        notifier.submissionApproved(
            teacherId = "usr_t", studentId = "usr_s", submissionId = "sub_1", courseId = "crs_1", courseTitle = "Course",
            lessonId = "les_1", lessonTitle = "Lesson", exerciseTitle = "Exercise"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.SUBMISSION_APPROVED, listOf("usr_s"), "usr_t", "crs_1", "les_1", "sub_1", titles)
        )

        notifier.revisionRequested(
            teacherId = "usr_t", studentId = "usr_s", submissionId = "sub_1", courseId = "crs_1", courseTitle = "Course",
            lessonId = "les_1", lessonTitle = "Lesson", exerciseTitle = "Exercise"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.REVISION_REQUESTED, listOf("usr_s"), "usr_t", "crs_1", "les_1", "sub_1", titles)
        )
    }

    @Test
    fun `a comment goes by note, a reply by the comment answered, a tag by note, and each holds the ids its link needs`() {
        val note = mapOf("courseTitle" to "Course", "lessonTitle" to "Lesson", "noteId" to "bnt_1")
        val comment = note + ("commentId" to "bcm_2")

        notifier.boardNoteCommented(
            actorId = "usr_a", noteAuthorId = "usr_n", courseId = "crs_1", courseTitle = "Course",
            lessonId = "les_1", lessonTitle = "Lesson", noteId = "bnt_1", commentId = "bcm_2"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.BOARD_NOTE_COMMENTED, listOf("usr_n"), "usr_a", "crs_1", "les_1", "bnt_1", comment)
        )

        notifier.boardCommentReplied(
            actorId = "usr_a", commentAuthorId = "usr_c", answeredCommentId = "bcm_1", courseId = "crs_1", courseTitle = "Course",
            lessonId = "les_1", lessonTitle = "Lesson", noteId = "bnt_1", commentId = "bcm_2"
        )
        verify(inboxWriter).write(
            InboxEvent(NotificationType.BOARD_COMMENT_REPLIED, listOf("usr_c"), "usr_a", "crs_1", "les_1", "bcm_1", comment)
        )

        for ((commentId, params) in listOf("bcm_2" to comment, null to note)) {
            notifier.boardMentioned(
                actorId = "usr_a", taggedIds = listOf("usr_1", "usr_2"), courseId = "crs_1", courseTitle = "Course",
                lessonId = "les_1", lessonTitle = "Lesson", noteId = "bnt_1", commentId = commentId
            )
            verify(inboxWriter).write(
                InboxEvent(NotificationType.BOARD_MENTIONED, listOf("usr_1", "usr_2"), "usr_a", "crs_1", "les_1", "bnt_1", params)
            )
        }
    }

    /** The single `send` the notifier made, as (to, subject, body). */
    private fun sent(): Triple<String, String, String> {
        val to = ArgumentCaptor.forClass(String::class.java)
        val subject = ArgumentCaptor.forClass(String::class.java)
        val body = ArgumentCaptor.forClass(String::class.java)
        verify(emailSender).send(to.capture() ?: "", subject.capture() ?: "", body.capture() ?: "")
        return Triple(to.value, subject.value, body.value)
    }
}

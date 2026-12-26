package com.example.lib4gz.board.service

import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardNoticeTitles
import com.example.lib4gz.common.notification.NotifierService
import com.example.lib4gz.courses.service.EnrollmentService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Whom one write tells and what their lines name, as plain values that outlive its transaction. Nobody is in
 * two of [repliedId], [commentedId] and [taggedIds], and [actorId] is in none.
 */
data class BoardNotice(
    val actorId: String,
    val courseId: String,
    val courseTitle: String,
    val lessonId: String,
    val lessonTitle: String,
    val noteId: String,
    /** Null for a tag in the note's own text. */
    val commentId: String?,
    /** The comment that was answered, and who wrote it. */
    val answeredId: String? = null,
    val repliedId: String? = null,
    /** The note's author. */
    val commentedId: String? = null,
    val taggedIds: Set<String> = emptySet()
)

/**
 * Who hears of a write to a board. Blocking. The three `of…` are called inside the write's transaction, after
 * the write, and answer null when it tells nobody; [tell] is called after the commit.
 *
 * Whom a write tags is read from its text, never from a response's `mentions`, which also name the people its
 * quote tags. An `old` text is the one an edit replaces, read under the lock of that edit: of two edits at
 * once, the second finds the first one's tags in it.
 */
@Component
class BoardNotices(
    private val boardNoteRepo: BoardNoteRepo,
    private val enrollmentService: EnrollmentService,
    private val notifierService: NotifierService
) {
    private val log = LoggerFactory.getLogger(BoardNotices::class.java)

    fun ofNote(noteId: String, member: BoardMember, text: String, old: String = ""): BoardNotice? =
        ofTags(noteId, null, member, text, old)

    fun ofCommentEdit(comment: BoardCommentResponse, member: BoardMember, old: String): BoardNotice? =
        ofTags(comment.noteId, comment.id, member, comment.content, old)

    /** One line per person: a reply to them comes before a comment on their note, and that before a tag. */
    fun ofNewComment(comment: BoardCommentResponse, member: BoardMember): BoardNotice? {
        val titles = boardNoteRepo.findNoticeTitles(comment.noteId) ?: return null
        val replied = comment.replyTo?.author?.id?.takeIf { it != member.userId }
        val commented = titles.noteAuthorId.takeIf { it != member.userId && it != replied }
        val tagged = BoardText.mentionedIds(comment.content) - setOfNotNull(member.userId, replied, commented)
        if (replied == null && commented == null && tagged.isEmpty()) return null
        return notice(titles, comment.noteId, comment.id, member, tagged)
            .copy(answeredId = comment.replyTo?.id, repliedId = replied, commentedId = commented)
    }

    /**
     * Writes the lines, for those who are in the course at this moment. Never throws: the write has committed,
     * and a failure here must not answer an error.
     */
    fun tell(notice: BoardNotice?) {
        if (notice == null) return
        try {
            with(notice) {
                if (repliedId != null && answeredId != null && isMember(repliedId)) {
                    notifierService.boardCommentReplied(
                        actorId = actorId, commentAuthorId = repliedId, answeredCommentId = answeredId,
                        courseId = courseId, courseTitle = courseTitle, lessonId = lessonId, lessonTitle = lessonTitle,
                        noteId = noteId, commentId = commentId!!
                    )
                }
                if (commentedId != null && isMember(commentedId)) {
                    notifierService.boardNoteCommented(
                        actorId = actorId, noteAuthorId = commentedId,
                        courseId = courseId, courseTitle = courseTitle, lessonId = lessonId, lessonTitle = lessonTitle,
                        noteId = noteId, commentId = commentId!!
                    )
                }
                val tagged = taggedIds.filter { isMember(it) }
                if (tagged.isNotEmpty()) {
                    notifierService.boardMentioned(
                        actorId = actorId, taggedIds = tagged,
                        courseId = courseId, courseTitle = courseTitle, lessonId = lessonId, lessonTitle = lessonTitle,
                        noteId = noteId, commentId = commentId
                    )
                }
            }
        } catch (e: Exception) {
            log.error("Telling people about a write to note {} failed", notice.noteId, e)
        }
    }

    private fun BoardNotice.isMember(personId: String) = enrollmentService.isEnrolledInCourse(courseId, personId)

    private fun ofTags(noteId: String, commentId: String?, member: BoardMember, text: String, old: String): BoardNotice? {
        val tagged = BoardText.mentionedIds(text) - BoardText.mentionedIds(old) - member.userId
        if (tagged.isEmpty()) return null
        return boardNoteRepo.findNoticeTitles(noteId)?.let { notice(it, noteId, commentId, member, tagged) }
    }

    private fun notice(titles: BoardNoticeTitles, noteId: String, commentId: String?, member: BoardMember, tagged: Set<String>) =
        BoardNotice(
            actorId = member.userId, courseId = member.courseId, courseTitle = titles.courseTitle,
            lessonId = member.lessonId, lessonTitle = titles.lessonTitle, noteId = noteId, commentId = commentId, taggedIds = tagged
        )
}

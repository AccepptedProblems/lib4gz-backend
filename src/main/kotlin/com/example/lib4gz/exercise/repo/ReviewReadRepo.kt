package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.service.AnswerText
import jakarta.persistence.EntityManager
import jakarta.persistence.Query
import org.springframework.stereotype.Repository

/** Sort values of the last student of a page: the next page starts after them. */
data class StudentKey(val name: String, val id: String)

/** A lesson with handed-in work. [handedIn] and [toReview] count students, [students] is all of the course's. */
data class ReviewLessonRow(
    val lessonId: String,
    val lessonTitle: String,
    val moduleTitle: String,
    val handedIn: Int,
    val toReview: Int,
    val students: Int
)

/** One student's handed-in work in a lesson. The last four count answers. */
data class StudentWorkRow(
    val id: String,
    val name: String,
    val email: String,
    val avatarUrl: String?,
    val exercisesHandedIn: Int,
    val exerciseCount: Int,
    val toMark: Int,
    val right: Int,
    val wrong: Int,
    val comments: Int
)

/** How many students of a lesson are to review, and those just before and after one place among them. */
data class ReviewQueueRow(val toReview: Int, val previousUserId: String?, val nextUserId: String?)

data class ReviewQuestionRef(val lessonId: String, val content: String)

/** Handed-in answers to one question: those that have an answer, need a mark, or carry a comment. */
data class QuestionCountsRow(val questionId: String, val answers: Int, val toMark: Int, val comments: Int)

/** How many handed-in answers to a question have [text] as their trimmed text. */
data class ChoiceCountRow(val questionId: String, val text: String, val count: Int)

/** One student's handed-in answer to a question. */
data class QuestionAnswerRow(
    val userId: String,
    val userName: String,
    val email: String,
    val avatarUrl: String?,
    val submissionId: String,
    val answerId: String,
    val answer: String?,
    val teacherComment: String?,
    val mark: AnswerMark?,
    val markSource: MarkSource?,
    val answeredAt: Long,
    val createdAt: Long,
    val updatedAt: Long
)

/**
 * What a teacher's reviewing screens count and list, in native SQL. It checks no access: the service does,
 * before it calls anything here. Hibernate's soft-delete filter does not reach native SQL, so every
 * statement leaves out hidden modules, lessons, exercises and questions itself.
 */
@Repository
class ReviewReadRepo(private val em: EntityManager) {

    /** The course's lessons with handed-in work of a student, in the course's order. */
    fun findLessons(courseId: String): List<ReviewLessonRow> =
        em.createNativeQuery(
            "SELECT l.id AS lesson_id, l.title AS lesson_title, m.title AS module_title, " +
                "COUNT(DISTINCT s.user_id) AS handed_in, " +
                "COUNT(DISTINCT s.user_id) FILTER (WHERE $WAITS) AS to_review, " +
                "(SELECT COUNT(*) FROM enrollments c WHERE c.course_id = :courseId " +
                "AND c.status = 'ACTIVE' AND c.role = 'LEARNER') AS students " +
                "FROM $HANDED_IN_WORK WHERE m.course_id = :courseId " +
                "GROUP BY l.id, m.id " +
                "ORDER BY m.order_index, m.created_at, m.id, l.order_index, l.created_at, l.id"
        )
            .setParameter("courseId", courseId)
            .rows { ReviewLessonRow(it.text(0), it.text(1), it.text(2), it.int(3), it.int(4), it.int(5)) }

    /**
     * Students with handed-in work in the lesson, by (name, id): those with an answer that needs a mark, or
     * with [toReview] false those with none. [after] null means the first page.
     */
    fun findStudentPage(lessonId: String, toReview: Boolean, after: StudentKey?, max: Int): List<StudentWorkRow> {
        val sql = StringBuilder(
            "SELECT u.id AS user_id, u.name AS user_name, u.email AS user_email, u.avatar_url AS user_avatar, " +
                "COUNT(DISTINCT s.id) AS handed_in, " +
                "(SELECT COUNT(*) FROM exercises x WHERE x.lesson_id = :lessonId AND x.deleted_at IS NULL) AS exercise_count, " +
                "$COUNT_TO_MARK AS to_mark, " +
                "COUNT(sa.id) FILTER (WHERE sa.mark = 'RIGHT') AS marked_right, " +
                "COUNT(sa.id) FILTER (WHERE sa.mark = 'WRONG') AS marked_wrong, " +
                "COUNT(sa.id) FILTER (WHERE $HAS_COMMENT) AS comment_count " +
                "FROM $HANDED_IN_WORK JOIN users u ON u.id = s.user_id " +
                "LEFT JOIN ($VISIBLE_ANSWERS) ON sa.submission_id = s.id " +
                "WHERE l.id = :lessonId"
        )
        if (after != null) sql.append(AFTER_STUDENT)
        sql.append(" GROUP BY u.id HAVING $COUNT_TO_MARK ${if (toReview) ">" else "="} 0 ORDER BY u.name, u.id")

        val query = em.createNativeQuery(sql.toString())
            .setParameter("lessonId", lessonId)
            .setMaxResults(max)
        if (after != null) {
            query.setParameter("afterName", after.name)
            query.setParameter("afterId", after.id)
        }
        return query.rows {
            StudentWorkRow(
                id = it.text(0), name = it.text(1), email = it.text(2), avatarUrl = it[3] as String?,
                exercisesHandedIn = it.int(4), exerciseCount = it.int(5),
                toMark = it.int(6), right = it.int(7), wrong = it.int(8), comments = it.int(9)
            )
        }
    }

    /** The lesson's students to review, seen from [at], who need not be one of them. */
    fun findQueue(lessonId: String, at: StudentKey): ReviewQueueRow =
        em.createNativeQuery(
            "WITH waiting AS (SELECT DISTINCT u.id, u.name FROM $HANDED_IN_WORK " +
                "JOIN users u ON u.id = s.user_id WHERE l.id = :lessonId AND $WAITS) " +
                "SELECT (SELECT COUNT(*) FROM waiting) AS to_review, " +
                "(SELECT w.id FROM waiting w WHERE (w.name, w.id) < (:name, :id) " +
                "ORDER BY w.name DESC, w.id DESC LIMIT 1) AS previous_id, " +
                "(SELECT w.id FROM waiting w WHERE (w.name, w.id) > (:name, :id) " +
                "ORDER BY w.name, w.id LIMIT 1) AS next_id"
        )
            .setParameter("lessonId", lessonId)
            .setParameter("name", at.name)
            .setParameter("id", at.id)
            .rows { ReviewQueueRow(it.int(0), it[1] as String?, it[2] as String?) }
            .single()

    /** Null when the question or its exercise is hidden. The lesson and what is above it are not looked at. */
    fun findQuestion(questionId: String): ReviewQuestionRef? =
        em.createNativeQuery(
            "SELECT e.lesson_id AS lesson_id, q.content AS question_content FROM questions q " +
                "JOIN exercises e ON e.id = q.exercise_id AND e.deleted_at IS NULL " +
                "WHERE q.id = :questionId AND q.deleted_at IS NULL"
        )
            .setParameter("questionId", questionId)
            .rows { ReviewQuestionRef(it.text(0), it.text(1)) }
            .singleOrNull()

    /** The lesson's questions with a handed-in answer row, in no order. */
    fun countByQuestion(lessonId: String): List<QuestionCountsRow> =
        em.createNativeQuery(
            "SELECT q.id AS question_id, COUNT(sa.id) FILTER (WHERE $HAS_ANSWER) AS answer_count, " +
                "$COUNT_TO_MARK AS to_mark, COUNT(sa.id) FILTER (WHERE $HAS_COMMENT) AS comment_count " +
                "FROM $HANDED_IN_WORK JOIN ($VISIBLE_ANSWERS) ON sa.submission_id = s.id " +
                "WHERE l.id = :lessonId GROUP BY q.id"
        )
            .setParameter("lessonId", lessonId)
            .rows { QuestionCountsRow(it.text(0), it.int(1), it.int(2), it.int(3)) }

    /**
     * The lesson's handed-in answers whose trimmed text is one of [texts], counted by question and text. An
     * answer is trimmed as the key trims it.
     */
    fun countChoices(lessonId: String, texts: Set<String>): List<ChoiceCountRow> {
        if (texts.isEmpty()) return emptyList()
        return em.createNativeQuery(
            "SELECT c.question_id AS question_id, c.choice AS choice, COUNT(*) AS choice_count FROM (" +
                "SELECT q.id AS question_id, btrim(sa.answer, '${AnswerText.WHITE_SPACE}') AS choice " +
                "FROM $HANDED_IN_WORK JOIN ($VISIBLE_ANSWERS) ON sa.submission_id = s.id " +
                "WHERE l.id = :lessonId) c " +
                "WHERE c.choice IN (:texts) GROUP BY c.question_id, c.choice"
        )
            .setParameter("lessonId", lessonId)
            .setParameter("texts", texts)
            .rows { ChoiceCountRow(it.text(0), it.text(1), it.int(2)) }
    }

    /** The question's handed-in answers that have an answer, by the student's (name, id). [after] null means the first page. */
    fun findAnswerPage(questionId: String, after: StudentKey?, max: Int): List<QuestionAnswerRow> {
        val sql = StringBuilder(
            "SELECT u.id AS user_id, u.name AS user_name, u.email AS user_email, u.avatar_url AS user_avatar, " +
                "s.id AS submission_id, sa.id AS answer_id, sa.answer AS answer_text, sa.teacher_comment AS teacher_comment, " +
                "sa.mark AS mark, sa.mark_source AS mark_source, sa.answered_at AS answered_at, " +
                "sa.created_at AS answer_created_at, sa.updated_at AS answer_updated_at " +
                "FROM $HANDED_IN_WORK JOIN users u ON u.id = s.user_id " +
                "JOIN ($VISIBLE_ANSWERS) ON sa.submission_id = s.id AND q.exercise_id = e.id " +
                "WHERE q.id = :questionId AND $HAS_ANSWER"
        )
        if (after != null) sql.append(AFTER_STUDENT)
        sql.append(" ORDER BY u.name, u.id")

        val query = em.createNativeQuery(sql.toString())
            .setParameter("questionId", questionId)
            .setMaxResults(max)
        if (after != null) {
            query.setParameter("afterName", after.name)
            query.setParameter("afterId", after.id)
        }
        return query.rows {
            QuestionAnswerRow(
                userId = it.text(0), userName = it.text(1), email = it.text(2), avatarUrl = it[3] as String?,
                submissionId = it.text(4), answerId = it.text(5), answer = it[6] as String?, teacherComment = it[7] as String?,
                mark = (it[8] as String?)?.let(AnswerMark::valueOf),
                markSource = (it[9] as String?)?.let(MarkSource::valueOf),
                answeredAt = it.long(10), createdAt = it.long(11), updatedAt = it.long(12)
            )
        }
    }

    private fun <T> Query.rows(map: (Array<*>) -> T): List<T> = resultList.map { map(it as Array<*>) }

    private fun Array<*>.text(i: Int) = this[i] as String

    private fun Array<*>.int(i: Int) = (this[i] as Number).toInt()

    private fun Array<*>.long(i: Int) = (this[i] as Number).toLong()

    // Never pass these through trimIndent or trimMargin: BLANK_SQL holds line breaks that count.
    internal companion object {

        /** Both sides compare in the collation of users.name, the one ORDER BY sorts in. */
        private const val AFTER_STUDENT = " AND (u.name, u.id) > (:afterName, :afterId)"

        /** Handed-in work of the course's students, everything above it visible. One row for each hand-in. */
        const val HANDED_IN_WORK = "modules m " +
            "JOIN lessons l ON l.module_id = m.id AND l.deleted_at IS NULL AND m.deleted_at IS NULL " +
            "JOIN exercises e ON e.lesson_id = l.id AND e.deleted_at IS NULL " +
            "JOIN submissions s ON s.exercise_id = e.id AND s.status IN ('SUBMITTED', 'APPROVED') " +
            "JOIN enrollments en ON en.course_id = m.course_id AND en.user_id = s.user_id " +
            "AND en.status = 'ACTIVE' AND en.role = 'LEARNER'"

        const val VISIBLE_ANSWERS =
            "student_answers sa JOIN questions q ON q.id = sa.question_id AND q.deleted_at IS NULL"

        /** Text, or a stored photo of an open answer. Beside [HANDED_IN_WORK]. */
        const val HAS_ANSWER = "(NOT ${AnswerText.BLANK_SQL} OR (e.type = 'OPEN_ANSWER' AND EXISTS " +
            "(SELECT 1 FROM submission_attachments a WHERE a.submission_id = s.id AND a.status = 'READY')))"

        /** `answered_at` above 0: see `StudentAnswer.answeredAt` for the others. */
        const val NEEDS_MARK = "(sa.mark IS NULL AND sa.answered_at > 0 AND $HAS_ANSWER)"

        const val COUNT_TO_MARK = "COUNT(sa.id) FILTER (WHERE $NEEDS_MARK)"

        /** The hand-in `s` holds an answer that needs a mark. */
        const val WAITS = "EXISTS (SELECT 1 FROM $VISIBLE_ANSWERS WHERE sa.submission_id = s.id AND $NEEDS_MARK)"

        /** Comments saved before blank ones were refused can be blank. */
        const val HAS_COMMENT = "btrim(coalesce(sa.teacher_comment, ''), '${AnswerText.WHITE_SPACE}') <> ''"
    }
}

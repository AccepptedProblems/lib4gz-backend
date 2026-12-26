package com.example.lib4gz.board.service

import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.board.model.entity.BoardNote
import com.example.lib4gz.board.model.mapper.BoardMapper
import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.BoardReactionSummary
import com.example.lib4gz.board.repo.BoardCommentRepo
import com.example.lib4gz.board.repo.BoardCommentRow
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardPeopleRepo
import com.example.lib4gz.board.repo.BoardPersonRow
import com.example.lib4gz.board.repo.BoardReactionRepo
import org.springframework.stereotype.Component

/**
 * A note or comments with all that is shown under them, for a caller [BoardAccess] let in. Blocking, and
 * called inside the caller's transaction. One statement each for the pictures, the reactions and the
 * people tagged, for any number of comments.
 *
 * A person tagged keeps their name here after they leave the course: only a write asks who is a member.
 * One whose user row is gone is left out, and the web app shows their tag as typed.
 */
@Component
class BoardPostReader(
    private val boardNoteRepo: BoardNoteRepo,
    private val boardCommentRepo: BoardCommentRepo,
    private val boardReactionRepo: BoardReactionRepo,
    private val boardPeopleRepo: BoardPeopleRepo,
    private val boardPictures: BoardPictures,
    private val boardMapper: BoardMapper
) {

    fun note(note: BoardNote, member: BoardMember): BoardNoteResponse {
        // The query writes what the session holds first, so it reads the note as this transaction left it.
        val face = boardMapper.toFace(boardNoteRepo.findFace(note.id) ?: throw BoardAccess.removed())
        val tagged = BoardText.mentionedIds(note.content)
        return boardMapper.toResponse(
            face, note, findPeople(tagged).of(tagged), boardPictures.of(listOf(note.id))[note.id].orEmpty(),
            findReactions(listOf(note.id), member)[note.id].orEmpty(),
            member.userId, member.isTeacher
        )
    }

    fun comment(commentId: String, member: BoardMember): BoardCommentResponse =
        comments(listOf(boardCommentRepo.findRow(commentId) ?: throw BoardAccess.removed()), member).single()

    fun comments(rows: List<BoardCommentRow>, member: BoardMember): List<BoardCommentResponse> {
        val shown = rows.map { row ->
            val excerpt = row.replyContent?.let(BoardText::excerpt)
            Shown(row, excerpt, BoardText.mentionedIds(row.content) + BoardText.mentionedIds(excerpt.orEmpty()))
        }
        val people = findPeople(shown.flatMapTo(mutableSetOf()) { it.tagged })
        val pictures = boardPictures.of(rows.map { it.id })
        val reactions = findReactions(rows.map { it.id }, member)
        return shown.map { (row, excerpt, tagged) ->
            boardMapper.toResponse(
                row, excerpt, people.of(tagged), pictures[row.id].orEmpty(), reactions[row.id].orEmpty(), member.userId, member.isTeacher
            )
        }
    }

    private data class Shown(val row: BoardCommentRow, val excerpt: String?, val tagged: Set<String>)

    private fun Map<String, BoardPerson>.of(ids: Set<String>): List<BoardPerson> = ids.mapNotNull(::get)

    private fun findPeople(ids: Set<String>): Map<String, BoardPerson> =
        if (ids.isEmpty()) emptyMap() else boardPeopleRepo.findPeople(ids).map(boardMapper::toPerson).associateBy { it.id }

    /** By target, each emoji somebody chose in the order of `BoardEmoji`. */
    private fun findReactions(targetIds: List<String>, member: BoardMember): Map<String, List<BoardReactionSummary>> {
        if (targetIds.isEmpty()) return emptyMap()
        return boardReactionRepo.summarize(targetIds, member.userId, SHOWN_PEOPLE)
            .groupBy { it[0] as String }
            .mapValues { (_, ofTarget) ->
                ofTarget.groupBy { BoardEmoji.valueOf(it[1] as String) }.toSortedMap().map { (emoji, rows) ->
                    BoardReactionSummary(
                        emoji = emoji,
                        count = (rows[0][2] as Number).toInt(),
                        mine = rows[0][3] as Boolean,
                        people = rows.map {
                            boardMapper.toPerson(BoardPersonRow(it[4] as String, it[5] as String, it[6] as String, it[7] as String?))
                        }
                    )
                }
            }
    }

    companion object {
        /** The most people named under one emoji. */
        const val SHOWN_PEOPLE = 20
    }
}

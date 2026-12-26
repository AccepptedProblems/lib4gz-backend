package com.example.lib4gz.board.repo

import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.board.model.entity.BoardReaction
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** Checks no access. A target is the id of a note or of a comment: no two rows of the database share an id. */
@Repository
interface BoardReactionRepo : JpaRepository<BoardReaction, String> {

    @Query(
        "SELECT COUNT(r) > 0 FROM BoardReaction r " +
            "WHERE (r.noteId = :targetId OR r.commentId = :targetId) AND r.user.id = :userId AND r.emoji = :emoji"
    )
    fun has(targetId: String, userId: String, emoji: BoardEmoji): Boolean

    @Modifying
    @Query(
        "DELETE FROM BoardReaction r " +
            "WHERE (r.noteId = :targetId OR r.commentId = :targetId) AND r.user.id = :userId AND r.emoji = :emoji"
    )
    fun remove(targetId: String, userId: String, emoji: BoardEmoji): Int

    /**
     * The first [people] people of each emoji on each target, first to react first. Each row: target id,
     * emoji, how many chose it, whether [callerId] did, then the person's id, name, username and avatar.
     */
    @Query(
        value = """
            SELECT x.target_id, x.emoji, x.total, x.mine, u.id, u.name, u.username, u.avatar_url
            FROM (
                SELECT COALESCE(r.note_id, r.comment_id) AS target_id, r.emoji, r.user_id,
                       COUNT(*) OVER of_emoji AS total,
                       BOOL_OR(r.user_id = :callerId) OVER of_emoji AS mine,
                       ROW_NUMBER() OVER (PARTITION BY r.note_id, r.comment_id, r.emoji ORDER BY r.created_at, r.id) AS place
                FROM board_reactions r
                WHERE r.note_id IN (:targetIds) OR r.comment_id IN (:targetIds)
                WINDOW of_emoji AS (PARTITION BY r.note_id, r.comment_id, r.emoji)
            ) x JOIN users u ON u.id = x.user_id
            WHERE x.place <= :people
            ORDER BY x.target_id, x.emoji, x.place""",
        nativeQuery = true
    )
    fun summarize(targetIds: Collection<String>, callerId: String, people: Int): List<Array<Any?>>
}

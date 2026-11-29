package com.example.lib4gz.race.model.mapper

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.race.model.entity.RaceQuestion
import com.example.lib4gz.race.model.entity.RaceResult
import com.example.lib4gz.race.model.payload.LeaderboardRow
import com.example.lib4gz.race.model.payload.RaceLook
import com.example.lib4gz.race.model.payload.RaceQuestionResponse
import com.example.lib4gz.race.model.payload.RaceResultResponse
import org.springframework.stereotype.Component

@Component
class RaceMapper {

    /**
     * [teacher] is true only for a teacher of the course. Anyone else gets no options and no key: the
     * options in typed order would show where the teacher put the right one.
     */
    fun toResponse(question: RaceQuestion, teacher: Boolean) = RaceQuestionResponse(
        id = question.id,
        courseId = question.courseId,
        moduleId = question.moduleId,
        content = question.content,
        options = if (teacher) question.optionTexts() else emptyList(),
        correctIndex = if (teacher) question.correctIndex else null,
        orderIndex = question.orderIndex,
        createdAt = question.createdAt,
        updatedAt = question.updatedAt
    )

    fun toResponse(result: RaceResult, answerKey: List<Int?>, goldLimitReached: Boolean) = RaceResultResponse(
        id = result.id,
        userId = result.userId,
        courseId = result.courseId,
        moduleId = result.moduleId,
        finishMs = result.finishMs,
        correctCount = result.correctCount,
        wrongCount = result.wrongCount,
        seed = result.seed,
        createdAt = result.createdAt,
        answerKey = answerKey,
        gold = result.gold,
        goldLimitReached = goldLimitReached
    )

    /**
     * [user] is null only for a result whose user row is gone; the row then shows the id. [look] is the
     * racer's look in the result's course, null when none is saved there.
     */
    fun toRow(result: RaceResult, user: User?, look: RaceLook?) = LeaderboardRow(
        userId = result.userId,
        username = user?.username ?: result.userId,
        name = user?.let { it.name.ifBlank { it.username } } ?: result.userId,
        appearance = look,
        finishMs = result.finishMs,
        correctCount = result.correctCount,
        wrongCount = result.wrongCount,
        createdAt = result.createdAt
    )
}

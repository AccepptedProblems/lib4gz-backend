package com.example.lib4gz.board.service

import org.springframework.boot.context.properties.ConfigurationProperties

/** `application.board`: how many notes a lesson's board holds, and how many of them one person may pin. */
@ConfigurationProperties("application.board")
class BoardProperties(
    val maxNotes: Int,
    /** Does not bind a teacher of the course. */
    val maxNotesPerPerson: Int
) {
    init {
        require(maxNotes > 0) { "application.board.max-notes must be above zero" }
        require(maxNotesPerPerson > 0) { "application.board.max-notes-per-person must be above zero" }
    }
}

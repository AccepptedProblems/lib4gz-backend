package com.example.lib4gz.board.service

import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException

/** Postgres' code for a row that names a missing one. */
private const val MISSING_PARENT = "23503"

/** Postgres' code for a second row under a unique rule. */
private const val DUPLICATE = "23505"

/**
 * One transaction that hangs something off a note or a comment, blocking. No lock of the lesson keeps the
 * note or comment there: a delete that commits first makes the insert name a missing row, and the caller
 * reads the same 404 as when it was gone from the start.
 */
internal fun <T : Any> TransactionTemplate.underNote(work: () -> T): T =
    try {
        execute { work() }!!
    } catch (e: DataIntegrityViolationException) {
        throw if (e.sqlState() == MISSING_PARENT) BoardAccess.removed() else e
    }

internal fun DataIntegrityViolationException.isDuplicate(): Boolean = sqlState() == DUPLICATE

private fun DataIntegrityViolationException.sqlState(): String? =
    generateSequence<Throwable>(this) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState

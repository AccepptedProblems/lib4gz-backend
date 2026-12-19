package com.example.lib4gz.exercise.job

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import com.example.lib4gz.exercise.repo.DeletingRow
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Limit
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration

/** The photo sweep against a mocked repository, a fake storage and a transaction template that records when it is open. */
class AttachmentSweepJobTest {

    private val repo = mock(SubmissionAttachmentRepo::class.java)
    private val events = mutableListOf<String>()
    private var inTransaction = false
    private var transactions = 0

    /** Runs the callback as a transaction would, and records that one is open meanwhile. */
    private val transactionTemplate = mock(TransactionTemplate::class.java).also { tx ->
        `when`(tx.execute(any<TransactionCallback<Any>>())).thenAnswer {
            check(!inTransaction) { "nested transaction" }
            inTransaction = true
            transactions++
            try {
                (it.arguments[0] as TransactionCallback<*>).doInTransaction(mock(TransactionStatus::class.java))
            } finally {
                inTransaction = false
            }
        }
    }

    private class FakeStorage(override var enabled: Boolean = true) : ObjectStorage {
        var onDelete: (List<String>) -> Unit = {}
        override fun put(key: String, bytes: ByteArray, contentType: String) = error("not called")
        override fun presignView(key: String, ttl: Duration) = error("not called")
        override fun delete(keys: List<String>) = onDelete(keys)
    }

    private val storage = FakeStorage()
    private val now = 1_800_000_000_000L
    private val job = AttachmentSweepJob(repo, storage, transactionTemplate) { now }

    private val rows = listOf(DeletingRow("att_1", "submissions/sub_1/att_1.jpg"), DeletingRow("att_2", "submissions/sub_1/att_2.jpg"))

    @BeforeEach
    fun stubs() {
        `when`(repo.markStalePendingDeleting(anyLong(), anyLong(), anyInt())).thenAnswer {
            assertTrue(inTransaction, "age-out outside a transaction")
            events += "mark"
            0
        }
        `when`(repo.findDeleting(any(Limit::class.java) ?: Limit.of(1))).thenAnswer {
            assertTrue(inTransaction, "read outside a transaction")
            events += "read"
            rows
        }
        `when`(repo.deleteDeletingIn(anyCollection())).thenAnswer {
            assertTrue(inTransaction, "row delete outside a transaction")
            events += "delete rows ${(it.arguments[0] as Collection<*>).toList()}"
            (it.arguments[0] as Collection<*>).size
        }
        storage.onDelete = { keys ->
            assertFalse(inTransaction, "storage called with a transaction open")
            events += "delete objects $keys"
        }
    }

    @Test
    fun `deletes the rows only after their objects, with no transaction open during the storage call`() {
        assertEquals(2, job.sweepOnce())

        assertEquals(
            listOf(
                "mark",
                "read",
                "delete objects [submissions/sub_1/att_1.jpg, submissions/sub_1/att_2.jpg]",
                "delete rows [att_1, att_2]"
            ),
            events
        )
        // The read and the row delete are two transactions, the storage call between them in none.
        assertEquals(2, transactions)
        verify(repo).findDeleting(Limit.of(500))
    }

    @Test
    fun `storage off does nothing at all`() {
        storage.enabled = false

        assertEquals(0, job.sweepOnce())
        job.passAfterDelete()

        verifyNoInteractions(repo)
        assertEquals(0, transactions)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `a PENDING row ages out at 61 minutes and not at 59`() {
        job.sweepOnce()

        val cutoff = org.mockito.ArgumentCaptor.forClass(Long::class.java)
        val limit = org.mockito.ArgumentCaptor.forClass(Int::class.java)
        verify(repo).markStalePendingDeleting(cutoff.capture(), org.mockito.ArgumentMatchers.eq(now), limit.capture())
        // The query moves a row whose updated_at is before the cutoff (the database test runs the SQL).
        val minute = 60_000L
        assertTrue(now - 61 * minute < cutoff.value, "61 minutes old must age out")
        assertFalse(now - 59 * minute < cutoff.value, "59 minutes old must stay")
        assertEquals(500, limit.value)
    }

    @Test
    fun `any exception from storage leaves every row of that call`() {
        for (failure in listOf(StorageProperties.unavailable(), IllegalStateException("not the SDK's"), RuntimeException("boom"))) {
            storage.onDelete = { throw failure }

            assertEquals(0, job.sweepOnce())  // a throw here fails the test
            job.passAfterDelete()
        }

        verify(repo, never()).deleteDeletingIn(anyCollection())
    }

    @Test
    fun `nothing DELETING means no storage call`() {
        // doReturn: stubbing with `when` would call the stub above, outside a transaction.
        doReturn(emptyList<DeletingRow>()).`when`(repo).findDeleting(any(Limit::class.java) ?: Limit.of(1))

        assertEquals(0, job.sweepOnce())

        assertFalse(events.any { it.startsWith("delete") }, "events: $events")
        assertEquals(1, transactions)
    }

    @Test
    fun `a pass after a delete never throws, even when the database fails`() {
        doThrow(IllegalStateException("database down")).`when`(repo).markStalePendingDeleting(anyLong(), anyLong(), anyInt())

        job.passAfterDelete()  // a throw here fails the test
    }
}

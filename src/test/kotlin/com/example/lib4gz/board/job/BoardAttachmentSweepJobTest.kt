package com.example.lib4gz.board.job

import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.board.repo.LoosePictureRow
import com.example.lib4gz.common.storage.StorageProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Limit
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/** The order of one pass, over a mocked repository. The SQL and the races are `BoardDatabaseTest`'s. */
class BoardAttachmentSweepJobTest {

    private val repo = mock(BoardAttachmentRepo::class.java)
    private val storage = FakeObjectStorage()
    private val now = 1_800_000_000_000L
    private val job = BoardAttachmentSweepJob(repo, storage, TransactionTemplate(MarkingTransactionManager())) { now }
    private val events = mutableListOf<String>()

    private fun inTransaction(event: String) {
        assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), event)
        events += event
    }

    @BeforeEach
    fun stubs() {
        `when`(repo.markLooseDeleting(now - 3_600_000, now, 500)).thenAnswer { inTransaction("mark"); 2 }
        `when`(repo.findDeleting(Limit.of(500))).thenAnswer {
            inTransaction("read")
            listOf(LoosePictureRow("bat_1", "board/a"), LoosePictureRow("bat_2", "board/b"))
        }
        `when`(repo.deleteDeletingIn(anyCollection())).thenAnswer { inTransaction("rows ${it.arguments[0]}"); 2 }
        storage.keys += listOf("board/a", "board/b", "board/c")
        storage.onDelete = { events += "objects" }
    }

    @Test
    fun `one pass ages out after an hour, then deletes the objects, then their rows`() {
        assertEquals(2, job.sweepOnce())
        assertEquals(listOf("mark", "read", "objects", "rows [bat_1, bat_2]"), events)
        assertEquals(setOf("board/c"), storage.keys)
    }

    @Test
    fun `any failure of storage keeps every row, and the next pass takes them`() {
        for (failure in listOf(StorageProperties.unavailable(), IllegalStateException("boom"))) {
            storage.failure = failure
            assertEquals(0, job.sweepOnce())
        }
        verify(repo, never()).deleteDeletingIn(anyCollection())
        storage.failure = null
        assertEquals(2, job.sweepOnce())
    }

    @Test
    fun `storage off does nothing, and nothing to delete calls no storage`() {
        storage.enabled = false
        assertEquals(0, job.sweepOnce())
        verifyNoInteractions(repo)
        storage.enabled = true
        doReturn(emptyList<LoosePictureRow>()).`when`(repo).findDeleting(anyValue())
        assertEquals(0, job.sweepOnce())
        assertEquals(listOf("mark"), events)
    }
}

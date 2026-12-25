package com.example.lib4gz.common.notification.inbox

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.Mockito.mock
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate

/** The two deletes when the database fails them at the commit. What they delete is in `InboxDatabaseTest`. */
@ExtendWith(OutputCaptureExtension::class)
class InboxDeletesTest {

    private val em = mock(EntityManager::class.java, RETURNS_DEEP_STUBS)
    private val transactions = object : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()
        override fun doBegin(transaction: Any, definition: TransactionDefinition) {}
        override fun doCommit(status: DefaultTransactionStatus): Unit = throw IllegalStateException("commit refused")
        override fun doRollback(status: DefaultTransactionStatus) {}
    }

    @Test
    fun `a failing clean-up throws nothing and is logged`(output: CapturedOutput) {
        assertDoesNotThrow { InboxCleanupJob(em, TransactionTemplate(transactions)).sweep() }
        assertTrue(output.out.contains("Notification cleanup failed"))
        assertTrue(output.out.contains("commit refused"))
    }

    @Test
    fun `a failing delete of a person's lines throws nothing and is logged with the course`(output: CapturedOutput) {
        val writer = InboxWriter(em, ObjectMapper(), TransactionTemplate(transactions))
        assertDoesNotThrow { writer.deleteLinesOfCourse("usr_s", "crs_1") }
        assertTrue(output.out.contains("Deleting a person's notifications about course crs_1 failed"))
        assertTrue(output.out.contains("commit refused"))
    }
}

package com.example.lib4gz.exercise.model.mapper

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.repo.AttachmentRow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

/** What a reader receives of a submission's attachments. */
class AttachmentMapperTest {

    private class SigningStorage(override val enabled: Boolean) : ObjectStorage {
        val signed = mutableListOf<Pair<String, Duration>>()
        override fun put(key: String, bytes: ByteArray, contentType: String) = error("not called")
        override fun presignView(key: String, ttl: Duration): String {
            check(enabled) { "presignView called with storage off" }
            signed += key to ttl
            return "https://view.test/$key"
        }
        override fun delete(keys: List<String>) = error("not called")
    }

    private fun row(id: String, status: AttachmentStatus, createdAt: Long) =
        AttachmentRow(id, "sub_1", AttachmentKind.IMAGE, status, "submissions/sub_1/$id.jpg", "image/jpeg", 100, createdAt)

    @Test
    fun `PENDING and DELETING rows never appear, READY ones come oldest first with a 6-hour link`() {
        val storage = SigningStorage(enabled = true)
        val rows = listOf(
            row("att_c", AttachmentStatus.READY, 30),
            row("att_p", AttachmentStatus.PENDING, 5),
            row("att_a", AttachmentStatus.READY, 10),
            row("att_d", AttachmentStatus.DELETING, 1),
            row("att_b", AttachmentStatus.READY, 10)
        )

        val before = System.currentTimeMillis()
        val responses = AttachmentMapper(storage).toResponses(rows)

        assertEquals(listOf("att_a", "att_b", "att_c"), responses.map { it.id })
        assertEquals(listOf("https://view.test/submissions/sub_1/att_a.jpg"), responses.take(1).map { it.url })
        assertEquals(setOf(Duration.ofHours(6)), storage.signed.map { it.second }.toSet())
        assertEquals(3, storage.signed.size)
        val sixHours = Duration.ofHours(6).toMillis()
        assertTrue(responses.all { it.urlExpiresAt in (before + sixHours)..(System.currentTimeMillis() + sixHours) })
    }

    @Test
    fun `storage off gives an empty list and signs nothing`() {
        val storage = SigningStorage(enabled = false)

        val responses = AttachmentMapper(storage).toResponses(listOf(row("att_a", AttachmentStatus.READY, 1)))

        assertEquals(emptyList<Any>(), responses)
        assertEquals(0, storage.signed.size)
    }
}

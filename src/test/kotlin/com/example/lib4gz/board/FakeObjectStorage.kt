package com.example.lib4gz.board

import com.example.lib4gz.common.storage.ObjectStorage
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** Storage that keeps its keys in memory and fails on demand. A write to it inside a transaction fails the test. */
class FakeObjectStorage : ObjectStorage {
    override var enabled = true
    val keys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    @Volatile var failure: Exception? = null

    /** Runs before each delete. */
    @Volatile var onDelete: () -> Unit = {}

    override fun put(key: String, bytes: ByteArray, contentType: String) {
        outside()
        keys += key
        failure?.let { throw it }
    }

    override fun presignView(key: String, ttl: Duration) = "https://view.test/$key"

    override fun delete(keys: List<String>) {
        outside()
        onDelete()
        failure?.let { throw it }
        this.keys -= keys.toSet()
    }

    private fun outside() = check(!TransactionSynchronizationManager.isActualTransactionActive()) { "storage called inside a transaction" }
}

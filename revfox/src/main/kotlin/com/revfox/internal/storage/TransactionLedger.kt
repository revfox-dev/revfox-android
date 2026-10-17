package com.revfox.internal.storage

import com.revfox.internal.storageJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Remembers which purchases the backend has already accepted, keyed by
 * purchase token.
 *
 * Play keeps reporting a purchase nobody acknowledged, which is what makes it
 * a durable retry queue. The cost of that guarantee is duplicates: a purchase
 * we posted successfully but could not acknowledge comes back anyway. This
 * ledger is the dedupe side of that trade — it holds no payload, only the
 * customer a purchase was posted for and whether the backend confirmed it.
 */
internal interface TransactionLedger {
    fun entry(purchaseToken: String): TransactionLedgerEntry?
    fun markPending(purchaseToken: String, customerId: String, packageId: String? = null)
    fun markSynced(purchaseToken: String)
    fun forget(purchaseToken: String)
    fun clear()
}

@Serializable
internal data class TransactionLedgerEntry(
    /**
     * Who owned the purchase when it was first seen. A purchase posted while
     * anonymous must not be replayed under a later identity.
     */
    val customerId: String,
    val isSynced: Boolean,
    /**
     * The package the product was bought from, so a post retried on a later
     * launch, or a pending purchase that goes through, still reports it.
     */
    val packageId: String? = null,
)

internal class PreferencesTransactionLedger(private val store: KeyValueStore) : TransactionLedger {
    private val lock = Any()
    private var entries: Map<String, TransactionLedgerEntry> = load()

    override fun entry(purchaseToken: String): TransactionLedgerEntry? = synchronized(lock) { entries[purchaseToken] }

    override fun markPending(purchaseToken: String, customerId: String, packageId: String?) = mutate { entries ->
        // A purchase already seen for this customer keeps what it has; re-posting
        // it would be harmless but pointless. It only learns a package it lacked.
        val existing = entries[purchaseToken]
        if (existing?.customerId == customerId) {
            if (existing.packageId == null && packageId != null) {
                entries[purchaseToken] = existing.copy(packageId = packageId)
            }
            return@mutate
        }
        entries[purchaseToken] = TransactionLedgerEntry(customerId, isSynced = false, packageId = packageId)
    }

    override fun markSynced(purchaseToken: String) = mutate { entries ->
        val entry = entries[purchaseToken] ?: return@mutate
        entries[purchaseToken] = entry.copy(isSynced = true)
    }

    override fun forget(purchaseToken: String) = mutate { it.remove(purchaseToken) }

    override fun clear() = synchronized(lock) {
        entries = emptyMap()
        store.delete(StorageKeys.TRANSACTION_LEDGER)
    }

    private fun mutate(body: (MutableMap<String, TransactionLedgerEntry>) -> Unit) = synchronized(lock) {
        val copy = entries.toMutableMap()
        body(copy)
        if (copy == entries) return@synchronized
        entries = copy
        store.write(StorageKeys.TRANSACTION_LEDGER, storageJson.encodeToString(SERIALIZER, copy))
    }

    private fun load(): Map<String, TransactionLedgerEntry> {
        val json = store.read(StorageKeys.TRANSACTION_LEDGER) ?: return emptyMap()
        return runCatching { storageJson.decodeFromString(SERIALIZER, json) }.getOrDefault(emptyMap())
    }

    private companion object {
        val SERIALIZER = MapSerializer(String.serializer(), TransactionLedgerEntry.serializer())
    }
}

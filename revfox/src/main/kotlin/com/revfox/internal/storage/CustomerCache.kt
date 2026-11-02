package com.revfox.internal.storage

import com.revfox.RevFoxCustomer
import com.revfox.internal.storageJson

internal class CustomerCache(private val store: KeyValueStore) {
    fun read(): RevFoxCustomer? {
        val json = store.read(StorageKeys.CACHED_CUSTOMER) ?: return null
        return runCatching { storageJson.decodeFromString(RevFoxCustomer.serializer(), json) }.getOrNull()
    }

    fun write(customer: RevFoxCustomer) {
        store.write(StorageKeys.CACHED_CUSTOMER, storageJson.encodeToString(RevFoxCustomer.serializer(), customer))
    }

    fun clear() {
        store.delete(StorageKeys.CACHED_CUSTOMER)
    }
}

package com.revfox.internal.storage

import com.revfox.RevFoxCustomer
import com.revfox.internal.storageJson

internal interface CustomerCache {
    fun read(): RevFoxCustomer?
    fun write(customer: RevFoxCustomer)
    fun clear()
}

internal class PreferencesCustomerCache(private val store: KeyValueStore) : CustomerCache {
    override fun read(): RevFoxCustomer? {
        val json = store.read(StorageKeys.CACHED_CUSTOMER) ?: return null
        return runCatching { storageJson.decodeFromString(RevFoxCustomer.serializer(), json) }.getOrNull()
    }

    override fun write(customer: RevFoxCustomer) {
        store.write(StorageKeys.CACHED_CUSTOMER, storageJson.encodeToString(RevFoxCustomer.serializer(), customer))
    }

    override fun clear() {
        store.delete(StorageKeys.CACHED_CUSTOMER)
    }
}

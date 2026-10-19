package com.revfox.internal.storage

import android.content.Context
import android.content.SharedPreferences

internal interface KeyValueStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
    fun delete(key: String)
}

/**
 * The SDK's own preferences file, kept apart from the app's defaults so
 * nothing it writes can collide with the host's keys.
 */
internal class SharedPreferencesStore(context: Context) : KeyValueStore {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    override fun read(key: String): String? = preferences.getString(key, null)

    // `commit`, not `apply`: the ledger and the identity are written right
    // before an irreversible step, and must be on disk if the process dies
    // straight after it.
    override fun write(key: String, value: String) {
        preferences.edit().putString(key, value).commit()
    }

    override fun delete(key: String) {
        preferences.edit().remove(key).commit()
    }

    private companion object {
        const val FILE_NAME = "com.revfox.sdk"
    }
}

internal object StorageKeys {
    const val API_KEY_HASH = "revfox.apiKeyHash"
    const val CACHED_CUSTOMER = "revfox.cachedCustomer"
    const val CUSTOMER_ID = "revfox.customerId"
    const val IS_ANONYMOUS = "revfox.isAnonymous"
    const val BENEFITS_BY_PRODUCT = "revfox.benefitsByProduct"
    const val TRANSACTION_LEDGER = "revfox.transactionLedger"
    const val ATTRIBUTES = "revfox.attributes"

    /** Set once the app opted in with `collectDeviceIdentifiers()`; device details are only sent after. */
    const val DEVICE_IDENTIFIERS_COLLECTED = "revfox.deviceIdentifiersCollected"

    /** The anonymous id whose purchases still have to follow a sign-in. */
    const val CARRY_OVER_FROM = "revfox.carryOverFrom"
}

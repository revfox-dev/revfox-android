package com.revfox.internal.storage

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/**
 * Keeps disk off the caller's thread: writes land in memory at once and reach
 * [disk] on [ioDispatcher], one at a time and in the order they were made.
 *
 * Reads come from memory, never from disk, because disk may still be behind:
 * a value written a moment ago is not there until its turn on [ioDispatcher].
 */
internal class WriteBehindStore(
    private val disk: KeyValueStore,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) : KeyValueStore {
    private val lock = Any()
    private val values = HashMap<String, String?>()

    override fun read(key: String): String? = synchronized(lock) {
        if (key in values) values[key] else disk.read(key).also { values[key] = it }
    }

    override fun write(key: String, value: String) = enqueue(key, value) { disk.write(key, value) }

    override fun delete(key: String) = enqueue(key, null) { disk.delete(key) }

    /**
     * Returns once every write made before the call is on disk. [ioDispatcher]
     * runs one task at a time, in order, so getting a turn on it means every
     * earlier write has had its turn.
     */
    suspend fun flush() = withContext(ioDispatcher) {}

    // Queued under the lock so two threads cannot reach disk in the opposite
    // order from the one memory ended up in.
    private fun enqueue(key: String, value: String?, write: () -> Unit) = synchronized(lock) {
        values[key] = value
        scope.launch(ioDispatcher) { write() }
        Unit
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

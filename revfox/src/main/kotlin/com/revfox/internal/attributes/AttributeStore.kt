package com.revfox.internal.attributes

import com.revfox.internal.storage.KeyValueStore
import com.revfox.internal.storage.StorageKeys
import com.revfox.internal.storageJson
import kotlinx.serialization.Serializable

internal interface AttributeStore {
    /** Records a value the app set. Takes effect on the next customer sync. */
    fun set(value: String, key: String, customerId: String?)

    /**
     * Everything that differs from what the backend last accepted for
     * [customerId], given what the SDK collected itself. [previousId] is the
     * anonymous customer being merged in, whose app-set values carry over.
     */
    fun pending(collected: Map<String, String>, customerId: String, previousId: String?): Map<String, String>

    /** The backend accepted [attributes] for [customerId]. */
    fun markSynced(attributes: Map<String, String>, customerId: String)

    /**
     * The install is now running as [customerId]. App-set values that belong
     * to anybody else are dropped, so they cannot follow a sign-out or a switch
     * to another customer.
     */
    fun adopt(customerId: String, previousId: String?)

    /** Forgets what the backend has been sent, so everything goes again. */
    fun resetSync()
}

/**
 * The backend merges attributes into the customer on every event, so the SDK
 * only sends what changed. That needs two things to outlive the process: what
 * the app has set, and what the backend has already accepted.
 */
internal class PreferencesAttributeStore(private val store: KeyValueStore) : AttributeStore {

    @Serializable
    private data class State(
        /** App-set values for this install. Survive sign-out. */
        val device: Map<String, String> = emptyMap(),
        /** App-set values for one customer, [owner]. */
        val customer: Map<String, String> = emptyMap(),
        /**
         * `null` when they were set before any identity was resolved — they
         * belong to whoever the install turns out to be.
         */
        val owner: String? = null,
        /** What the backend last accepted, and for whom. */
        val syncedCustomerId: String? = null,
        val synced: Map<String, String> = emptyMap(),
    )

    private val lock = Any()

    override fun set(value: String, key: String, customerId: String?) = update { state ->
        if (key in AttributeKey.DEVICE_SCOPED) {
            return@update state.copy(device = state.device + (key to value))
        }
        val reset = customerId != null && state.owner != customerId
        state.copy(
            customer = (if (reset) emptyMap() else state.customer) + (key to value),
            owner = if (reset) customerId else state.owner,
        )
    }

    override fun pending(
        collected: Map<String, String>,
        customerId: String,
        previousId: String?,
    ): Map<String, String> {
        val state = synchronized(lock) { read() }
        var desired = collected + state.device
        if (owns(state, customerId, previousId)) {
            desired = desired + state.customer
        }
        val synced = if (state.syncedCustomerId == customerId) state.synced else emptyMap()
        return desired.filter { (key, value) -> synced[key] != value }
    }

    override fun markSynced(attributes: Map<String, String>, customerId: String) = update { state ->
        val base = if (state.syncedCustomerId == customerId) state.synced else emptyMap()
        state.copy(syncedCustomerId = customerId, synced = base + attributes)
    }

    override fun adopt(customerId: String, previousId: String?) = update { state ->
        state.copy(
            customer = if (owns(state, customerId, previousId)) state.customer else emptyMap(),
            owner = customerId,
        )
    }

    override fun resetSync() = update { it.copy(syncedCustomerId = null, synced = emptyMap()) }

    private fun owns(state: State, customerId: String, previousId: String?): Boolean {
        val owner = state.owner ?: return true
        return owner == customerId || owner == previousId
    }

    private fun update(change: (State) -> State) = synchronized(lock) {
        write(change(read()))
    }

    private fun read(): State {
        val json = store.read(StorageKeys.ATTRIBUTES) ?: return State()
        return runCatching { storageJson.decodeFromString(State.serializer(), json) }.getOrDefault(State())
    }

    private fun write(state: State) {
        store.write(StorageKeys.ATTRIBUTES, storageJson.encodeToString(State.serializer(), state))
    }
}

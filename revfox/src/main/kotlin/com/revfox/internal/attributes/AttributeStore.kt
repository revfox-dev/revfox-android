package com.revfox.internal.attributes

import com.revfox.internal.storage.KeyValueStore
import com.revfox.internal.storage.StorageKeys
import com.revfox.internal.storageJson
import kotlinx.serialization.Serializable

/**
 * The backend merges attributes into the customer on every event, so the SDK
 * only sends what changed. That needs two things to outlive the process: what
 * the app has set, and what the backend has already accepted.
 */
internal class AttributeStore(private val store: KeyValueStore) {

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
    private var state: State = load()

    /** Records a value the app set. Takes effect on the next customer sync. */
    fun set(value: String, key: String, customerId: String?) = update { state ->
        if (key in AttributeKey.DEVICE_SCOPED) {
            return@update state.copy(device = state.device + (key to value))
        }
        val reset = customerId != null && state.owner != customerId
        state.copy(
            customer = (if (reset) emptyMap() else state.customer) + (key to value),
            owner = if (reset) customerId else state.owner,
        )
    }

    /**
     * Everything that differs from what the backend last accepted for
     * [customerId], given what the SDK collected itself. [previousId] is the
     * anonymous customer being merged in, whose app-set values carry over.
     */
    fun pending(
        collected: Map<String, String>,
        customerId: String,
        previousId: String?,
    ): Map<String, String> {
        val current = synchronized(lock) { state }
        var desired = collected + current.device
        if (owns(current, customerId, previousId)) {
            desired = desired + current.customer
        }
        val synced = if (current.syncedCustomerId == customerId) current.synced else emptyMap()
        return desired.filter { (key, value) -> synced[key] != value }
    }

    /** The backend accepted [attributes] for [customerId]. */
    fun markSynced(attributes: Map<String, String>, customerId: String) = update { state ->
        val base = if (state.syncedCustomerId == customerId) state.synced else emptyMap()
        state.copy(syncedCustomerId = customerId, synced = base + attributes)
    }

    /**
     * The install is now running as [customerId]. App-set values that belong
     * to anybody else are dropped, so they cannot follow a sign-out or a switch
     * to another customer.
     */
    fun adopt(customerId: String, previousId: String?) = update { state ->
        state.copy(
            customer = if (owns(state, customerId, previousId)) state.customer else emptyMap(),
            owner = customerId,
        )
    }

    /** Forgets what the backend has been sent, so everything goes again. */
    fun resetSync() = update { it.copy(syncedCustomerId = null, synced = emptyMap()) }

    private fun owns(state: State, customerId: String, previousId: String?): Boolean {
        val owner = state.owner ?: return true
        return owner == customerId || owner == previousId
    }

    private fun update(change: (State) -> State) = synchronized(lock) {
        state = change(state)
        store.write(StorageKeys.ATTRIBUTES, storageJson.encodeToString(State.serializer(), state))
    }

    private fun load(): State {
        val json = store.read(StorageKeys.ATTRIBUTES) ?: return State()
        return runCatching { storageJson.decodeFromString(State.serializer(), json) }.getOrDefault(State())
    }
}

package com.revfox.internal.storage

import java.util.UUID

/**
 * Who this install is running as, and the only thing that decides when that
 * changes.
 *
 * Deciding an identity and committing one are deliberately separate here:
 * `setCustomer` has to know what the identity *would* become in order to tell
 * the backend, and must not write it down until the backend agrees.
 */
internal class CustomerIdentityStore(private val store: KeyValueStore) {

    /** Who we are. Not how we got here — that is [Transition]. */
    data class Identity(val id: String, val isAnonymous: Boolean)

    /**
     * How the identity we had relates to the identity we now have.
     *
     * Every way of changing customer — launching, signing in, signing out —
     * produces one of these three, and what follows from a change is answered
     * by the case alone: whose purchases and attributes carry over, and
     * whether what we cached still describes anybody.
     */
    sealed class Transition {
        abstract val identity: Identity

        /** The same customer as before. Everything cached still applies. */
        data class Unchanged(override val identity: Identity) : Transition()

        /**
         * An anonymous session became this customer. What the session bought
         * and set is carried over to it; the cached snapshot described the
         * session, not the customer, so it goes.
         */
        data class Merged(override val identity: Identity, override val previousId: String) : Transition()

        /** Somebody else, or nobody before. Nothing carries over. */
        data class Replaced(override val identity: Identity) : Transition()

        /** The anonymous id being carried over, and the only case that has one. */
        open val previousId: String?
            get() = null

        /** Whether a customer cached under the old identity still describes this one. */
        val discardsCachedCustomer: Boolean
            get() = this !is Unchanged
    }

    /**
     * Which customer this launch belongs to, from the id the app configured
     * and the one earlier launches left behind.
     */
    fun resolve(configuredId: String?): Transition {
        val stored = storedIdentity()
        if (configuredId == null) {
            return if (stored == null) Transition.Replaced(newAnonymous()) else Transition.Unchanged(stored)
        }
        return transition(to = Identity(configuredId, isAnonymous = false), from = stored)
    }

    /**
     * What signing in as [id] does. Not written down — the caller commits it
     * only once the backend has accepted it.
     */
    fun identified(id: String, from: Identity): Transition =
        transition(to = Identity(id, isAnonymous = false), from = from)

    /**
     * What signing out does. Always a new anonymous customer: reusing the
     * previous one would hand the next person their purchases.
     */
    fun signedOut(): Transition = Transition.Replaced(newAnonymous())

    fun persist(identity: Identity) {
        store.write(StorageKeys.CUSTOMER_ID, identity.id)
        store.write(StorageKeys.IS_ANONYMOUS, if (identity.isAnonymous) "1" else "0")
    }

    fun clear() {
        store.delete(StorageKeys.CUSTOMER_ID)
        store.delete(StorageKeys.IS_ANONYMOUS)
    }

    /** The one rule, in the one place every caller reaches it through. */
    private fun transition(to: Identity, from: Identity?): Transition {
        if (from == null) return Transition.Replaced(to)
        // `from`, not `to`: nothing is being committed, so an id the app names
        // that happens to equal the anonymous one stays anonymous.
        if (from.id == to.id) return Transition.Unchanged(from)
        // Only an anonymous session's purchases are the person's own. Carrying
        // a real customer's over would hand them to whoever signs in next.
        if (!from.isAnonymous) return Transition.Replaced(to)
        return Transition.Merged(to, previousId = from.id)
    }

    private fun storedIdentity(): Identity? {
        val id = store.read(StorageKeys.CUSTOMER_ID) ?: return null
        return Identity(id, isAnonymous = store.read(StorageKeys.IS_ANONYMOUS) == "1")
    }

    /**
     * A bare UUID, so the same value fits Play's 64-character
     * `obfuscatedAccountId` and lets a purchase be matched back to this
     * install.
     */
    private fun newAnonymous() = Identity(UUID.randomUUID().toString(), isAnonymous = true)
}

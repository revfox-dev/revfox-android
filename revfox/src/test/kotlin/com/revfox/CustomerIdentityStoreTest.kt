package com.revfox

import com.revfox.internal.storage.CustomerIdentityStore
import com.revfox.internal.storage.CustomerIdentityStore.Identity
import com.revfox.internal.storage.CustomerIdentityStore.Transition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class CustomerIdentityStoreTest {
    private val store = InMemoryStore()
    private val identities = CustomerIdentityStore(store)

    @Test fun freshInstallIsAnonymous() {
        val transition = identities.resolve(configuredId = null)
        assertTrue(transition is Transition.Replaced)
        assertTrue(transition.identity.isAnonymous)
        // A bare UUID, so it fits Play's obfuscated account id.
        UUID.fromString(transition.identity.id)
    }

    @Test fun freshInstallWithConfiguredId() {
        assertEquals(Transition.Replaced(Identity("alice", false)), identities.resolve("alice"))
    }

    @Test fun storedIdentityIsReused() {
        identities.persist(Identity("anon", true))
        assertEquals(Transition.Unchanged(Identity("anon", true)), identities.resolve(null))
    }

    @Test fun configuredIdDiffersFromStoredAnonymous() {
        identities.persist(Identity("anon", true))
        assertEquals(Transition.Merged(Identity("alice", false), previousId = "anon"), identities.resolve("alice"))
    }

    @Test fun configuredIdDiffersFromAStoredRealCustomer() {
        identities.persist(Identity("bob", false))
        assertEquals(Transition.Replaced(Identity("alice", false)), identities.resolve("alice"))
    }

    @Test fun configuredIdMatchesStored() {
        identities.persist(Identity("alice", false))
        assertEquals(Transition.Unchanged(Identity("alice", false)), identities.resolve("alice"))
    }

    @Test fun identifiedFromAnonymousMerges() {
        val transition = identities.identified("alice", from = Identity("anon", true))
        assertEquals("anon", transition.previousId)
    }

    @Test fun identifiedFromIdentifiedDoesNotMerge() {
        val transition = identities.identified("alice", from = Identity("bob", false))
        assertTrue(transition is Transition.Replaced)
        assertNull(transition.previousId)
    }

    @Test fun identifiedAsTheSameCustomer() {
        assertTrue(identities.identified("alice", Identity("alice", false)) is Transition.Unchanged)
    }

    @Test fun signedOutMintsFreshIds() {
        assertNotEquals(identities.signedOut().identity.id, identities.signedOut().identity.id)
        assertTrue(identities.signedOut().identity.isAnonymous)
    }

    @Test fun onlyUnchangedKeepsTheCachedCustomer() {
        val identity = Identity("alice", false)
        assertFalse(Transition.Unchanged(identity).discardsCachedCustomer)
        assertTrue(Transition.Merged(identity, "anon").discardsCachedCustomer)
        assertTrue(Transition.Replaced(identity).discardsCachedCustomer)
    }

    @Test fun clearForgetsEverything() {
        identities.persist(Identity("alice", false))
        identities.clear()
        assertTrue(identities.resolve(null).identity.isAnonymous)
    }
}

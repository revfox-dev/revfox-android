package com.revfox

import com.revfox.internal.storage.PreferencesBenefitMapStore
import com.revfox.internal.storage.PreferencesTransactionLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransactionLedgerTest {

    @Test fun pendingIsNotSynced() {
        val ledger = PreferencesTransactionLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        assertFalse(ledger.entry("t")!!.isSynced)
    }

    @Test fun stateIsPersisted() {
        val store = InMemoryStore()
        PreferencesTransactionLedger(store).apply {
            markPending("t", "alice")
            markSynced("t")
        }
        val reloaded = PreferencesTransactionLedger(store).entry("t")!!
        assertEquals("alice", reloaded.customerId)
        assertTrue(reloaded.isSynced)
    }

    @Test fun pendingDoesNotClobberSynced() {
        val ledger = PreferencesTransactionLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        ledger.markSynced("t")
        ledger.markPending("t", "alice")
        assertTrue(ledger.entry("t")!!.isSynced)
    }

    @Test fun differentCustomerResetsEntry() {
        val ledger = PreferencesTransactionLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        ledger.markSynced("t")
        ledger.markPending("t", "bob")
        assertEquals("bob", ledger.entry("t")!!.customerId)
        assertFalse(ledger.entry("t")!!.isSynced)
    }

    @Test fun clearRemovesEntries() {
        val store = InMemoryStore()
        val ledger = PreferencesTransactionLedger(store)
        ledger.markPending("t", "alice")
        ledger.clear()
        assertNull(ledger.entry("t"))
        assertNull(PreferencesTransactionLedger(store).entry("t"))
    }
}

class BenefitMapTest {

    @Test fun mapIsPersisted() {
        val store = InMemoryStore()
        PreferencesBenefitMapStore(store).merge(mapOf("pro:monthly" to listOf("pro")))
        assertEquals(listOf("pro"), PreferencesBenefitMapStore(store).benefits("pro:monthly"))
    }

    @Test fun emptyListDoesNotClobber() {
        val map = PreferencesBenefitMapStore(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro")))
        map.merge(mapOf("pro:monthly" to emptyList()))
        assertEquals(listOf("pro"), map.benefits("pro:monthly"))
    }

    @Test fun newValueWins() {
        val map = PreferencesBenefitMapStore(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro")))
        map.merge(mapOf("pro:monthly" to listOf("pro", "extra")))
        assertEquals(listOf("pro", "extra"), map.benefits("pro:monthly"))
    }

    @Test fun unknownProductIsEmpty() {
        assertEquals(emptyList<String>(), PreferencesBenefitMapStore(InMemoryStore()).benefits("nope"))
    }

    /** Play names only the product; the backend names the base plan. */
    @Test fun bareProductFallsBackToItsBasePlans() {
        val map = PreferencesBenefitMapStore(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro"), "other:yearly" to listOf("other")))
        assertEquals(listOf("pro"), map.benefits("pro"))
        assertEquals(emptyList<String>(), map.benefits("pro:yearly"))
    }
}

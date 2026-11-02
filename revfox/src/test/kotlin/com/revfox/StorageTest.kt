package com.revfox

import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.PurchaseLedger
import com.revfox.internal.storage.WriteBehindStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PurchaseLedgerTest {

    @Test fun pendingIsNotSynced() {
        val ledger = PurchaseLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        assertFalse(ledger.entry("t")!!.isSynced)
    }

    @Test fun stateIsPersisted() {
        val store = InMemoryStore()
        PurchaseLedger(store).apply {
            markPending("t", "alice")
            markSynced("t")
        }
        val reloaded = PurchaseLedger(store).entry("t")!!
        assertEquals("alice", reloaded.customerId)
        assertTrue(reloaded.isSynced)
    }

    @Test fun pendingDoesNotClobberSynced() {
        val ledger = PurchaseLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        ledger.markSynced("t")
        ledger.markPending("t", "alice")
        assertTrue(ledger.entry("t")!!.isSynced)
    }

    @Test fun differentCustomerResetsEntry() {
        val ledger = PurchaseLedger(InMemoryStore())
        ledger.markPending("t", "alice")
        ledger.markSynced("t")
        ledger.markPending("t", "bob")
        assertEquals("bob", ledger.entry("t")!!.customerId)
        assertFalse(ledger.entry("t")!!.isSynced)
    }

    @Test fun clearRemovesEntries() {
        val store = InMemoryStore()
        val ledger = PurchaseLedger(store)
        ledger.markPending("t", "alice")
        ledger.clear()
        assertNull(ledger.entry("t"))
        assertNull(PurchaseLedger(store).entry("t"))
    }
}

class BenefitMapTest {

    @Test fun mapIsPersisted() {
        val store = InMemoryStore()
        BenefitMap(store).merge(mapOf("pro:monthly" to listOf("pro")))
        assertEquals(listOf("pro"), BenefitMap(store).benefits("pro:monthly"))
    }

    @Test fun emptyListDoesNotClobber() {
        val map = BenefitMap(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro")))
        map.merge(mapOf("pro:monthly" to emptyList()))
        assertEquals(listOf("pro"), map.benefits("pro:monthly"))
    }

    @Test fun newValueWins() {
        val map = BenefitMap(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro")))
        map.merge(mapOf("pro:monthly" to listOf("pro", "extra")))
        assertEquals(listOf("pro", "extra"), map.benefits("pro:monthly"))
    }

    @Test fun unknownProductIsEmpty() {
        assertEquals(emptyList<String>(), BenefitMap(InMemoryStore()).benefits("nope"))
    }

    /** Play names only the product; the backend names the base plan. */
    @Test fun bareProductFallsBackToItsBasePlans() {
        val map = BenefitMap(InMemoryStore())
        map.merge(mapOf("pro:monthly" to listOf("pro"), "other:yearly" to listOf("other")))
        assertEquals(listOf("pro"), map.benefits("pro"))
        assertEquals(emptyList<String>(), map.benefits("pro:yearly"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class WriteBehindStoreTest {

    @Test fun readsSeeWritesBeforeDiskDoes() = runTest {
        val disk = InMemoryStore().apply { write("k", "old") }
        val store = WriteBehindStore(disk, backgroundScope, StandardTestDispatcher(testScheduler))
        store.write("k", "new")
        store.delete("gone")
        assertEquals("new", store.read("k"))
        assertEquals("old", disk.read("k"))
        runCurrent()
        assertEquals("new", disk.read("k"))
    }

    @Test fun flushWaitsForEveryEarlierWriteInOrder() = runTest {
        val disk = InMemoryStore()
        val store = WriteBehindStore(disk, backgroundScope, StandardTestDispatcher(testScheduler))
        store.write("k", "1")
        store.write("k", "2")
        store.delete("k")
        store.write("k", "3")
        store.flush()
        assertEquals("3", disk.read("k"))
    }
}

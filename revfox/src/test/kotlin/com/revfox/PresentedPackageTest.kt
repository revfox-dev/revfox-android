package com.revfox

import android.app.Activity
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.networking.PackageResponse
import com.revfox.internal.networking.PackagesResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * A purchase reports the package its product was shown in, so the backend can
 * tell which package sold it, on every later event of the subscription too.
 */
class PresentedPackageTest {

    @Test fun purchaseReportsItsPackage() = runTest {
        val p = Pipeline()
        p.submitter.submit(storePurchase(), "alice", isAnonymous = false, completesPurchases = true, presentedPackageId = "premium")
        assertEquals(listOf<String?>("premium"), p.backend.purchasePackageIds)
    }

    @Test fun retriedPostKeepsThePackage() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw IOException("offline") }
        p.submitter.submit(storePurchase(), "alice", isAnonymous = false, completesPurchases = true, presentedPackageId = "premium")
        // A later launch offers the purchase again, without the purchase call
        // that knew the package.
        p.backend.purchaseHandler = { c, _ -> purchaseResponse(c, "GPA.token-1") }
        p.submit()
        assertEquals(listOf<String?>("premium", "premium"), p.backend.purchasePackageIds)
    }

    @Test fun pendingPurchaseIsReportedWithItsPackage() = runTest {
        val p = Pipeline()
        p.submitter.notePendingPurchase(storePurchase(), "alice", "premium")
        p.submit()
        assertEquals(listOf<String?>("premium"), p.backend.purchasePackageIds)
    }

    @Test fun purchaseWithoutPackageSendsNone() = runTest {
        val p = Pipeline()
        p.submit()
        assertEquals(listOf<String?>(null), p.backend.purchasePackageIds)
    }
}

/** The package travels from [RevFox.fetchPackage] through the base plan into the purchase. */
@OptIn(ExperimentalCoroutinesApi::class)
class FetchedPackagePurchaseTest {
    @After fun reset() = resetRevFox()

    private val activity = Activity()

    private fun TestScope.launchedWithPackage(): Harness {
        val h = Harness()
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"))))
        h.backend.packagesHandler = { PackagesResponse(packages = listOf(PackageResponse("premium", null, listOf("pro:monthly")))) }
        h.launch(backgroundScope, configuration(customerId = "alice"))
        runCurrent()
        return h
    }

    private suspend fun premiumMonthly(): RevFoxBasePlan =
        (RevFox.fetchPackage("premium").products.single() as RevFoxProduct.Subscription).basePlans.single()

    @Test fun purchaseReportsTheFetchedPackage() = runTest {
        val h = launchedWithPackage()
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        RevFox.purchase(activity, premiumMonthly())
        assertEquals(listOf<String?>("premium"), h.backend.purchasePackageIds)
    }

    @Test fun pendingPurchaseReportsTheFetchedPackageOnceItCompletes() = runTest {
        val h = launchedWithPackage()
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase(isPending = true)))
        assertEquals(RevFoxPurchaseResult.Pending, RevFox.purchase(activity, premiumMonthly()))
        h.storeClient.updates.emit(listOf(storePurchase()))
        runCurrent()
        assertEquals(listOf<String?>("premium"), h.backend.purchasePackageIds)
    }
}

/** Google only looks up a one-time product's purchase together with its product id. */
class PlayProductIdTest {

    @Test fun purchaseAndTransferSendThePlayProductId() = runTest {
        val p = Pipeline()
        p.submit(storePurchase(productId = "pro:monthly"))
        p.linker.link(storePurchase(token = "token-2", productId = "coins_100"), "alice", isAnonymous = false)
        assertEquals(listOf<String?>("pro"), p.backend.purchaseProductIds)
        assertEquals(listOf<String?>("coins_100"), p.backend.transferProductIds)
    }
}

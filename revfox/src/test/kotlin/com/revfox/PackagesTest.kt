package com.revfox

import com.revfox.internal.networking.PackageProductResponse
import com.revfox.internal.networking.PackageResponse
import com.revfox.internal.networking.PackagesResponse
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [RevFox.fetchPackages] returns every package, the current one, and each package's products by type. */
@OptIn(ExperimentalCoroutinesApi::class)
class PackagesTest {
    @After fun reset() = resetRevFox()

    private fun TestScope.launched(response: PackagesResponse): Harness {
        val h = Harness()
        h.storeClient.products = listOf(
            subscription(offers = listOf(basePlan("monthly"), basePlan("annual", period = "P1Y"))),
            oneTime(),
        )
        h.backend.packagesHandler = { response }
        h.launch(backgroundScope, configuration(customerId = "alice"))
        runCurrent()
        return h
    }

    private val premium = PackageResponse(
        packageIdentifier = "premium",
        packageDisplayName = "Premium",
        storeIds = listOf("pro:monthly", "pro:annual", "coins"),
        metadata = mapOf("paywall_title" to "Go Pro"),
        products = listOf(
            PackageProductResponse("monthly", "MONTHLY", "Monthly", listOf("pro:monthly")),
            PackageProductResponse("annual", "ANNUAL", "Annual", listOf("pro:annual")),
            PackageProductResponse("coins", "SOMETHING_NEW", null, listOf("coins")),
            PackageProductResponse("weekly", "WEEKLY", null, listOf("pro:weekly")),
        ),
    )
    private val sale = PackageResponse("sale", null, listOf("pro:annual"))

    @Test fun returnsTheCurrentPackageWithItsProductsByType() = runTest {
        val h = launched(PackagesResponse(packages = listOf(premium, sale), currentPackageIdentifier = "premium"))
        val packages = RevFox.fetchPackages()
        // Asked for no package in particular.
        assertEquals(listOf(emptyList<String>()), h.backend.packagesCalls)

        val current = packages.current!!
        assertEquals("premium", current.id)
        assertEquals(mapOf("paywall_title" to "Go Pro"), current.metadata)
        assertEquals(listOf("monthly"), (current.monthly as RevFoxProduct.Subscription).basePlans.map { it.id })
        assertEquals(listOf("annual"), (current.annual as RevFoxProduct.Subscription).basePlans.map { it.id })
        assertEquals("coins", current.product("coins")?.id)
        assertEquals(RevFoxPackageProductType.CUSTOM, current.packageProducts[2].type)
        // Linked on the dashboard, but Play did not return it.
        assertNull(current.weekly)
        assertEquals("premium", current.monthly?.packageId)

        // Each package keeps only the base plans it names.
        val salePackage = packages.get("sale")!!
        assertEquals(listOf("annual"), (salePackage.products.single() as RevFoxProduct.Subscription).basePlans.map { it.id })
        assertEquals("sale", salePackage.products.single().packageId)
    }

    @Test fun noCurrentPackage() = runTest {
        launched(PackagesResponse(packages = listOf(sale)))
        val packages = RevFox.fetchPackages()
        assertNull(packages.current)
        assertEquals(setOf("sale"), packages.all.keys)
    }

    @Test fun olderBackendResponseDecodes() {
        val json = Json { ignoreUnknownKeys = true }
        val response = json.decodeFromString(
            PackagesResponse.serializer(),
            """{"success":true,"event_type":"PACKAGES","packages":[{"packageIdentifier":"premium","storeIds":["pro:monthly"]}]}""",
        )
        assertNull(response.currentPackageIdentifier)
        assertNull(response.packages!!.single().products)
    }
}

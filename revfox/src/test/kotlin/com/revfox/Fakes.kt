package com.revfox

import android.app.Activity
import com.revfox.internal.Dependencies
import com.revfox.internal.DependencyFactory
import com.revfox.internal.ForegroundSignal
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.billing.StoreProductDetails
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.networking.BackendClient
import com.revfox.internal.networking.CustomerResponse
import com.revfox.internal.networking.PackagesResponse
import com.revfox.internal.networking.PurchaseResponse
import com.revfox.internal.networking.PurchaseStatusResponse
import com.revfox.internal.networking.TransactionResponse
import com.revfox.internal.networking.TransferResponse
import com.revfox.internal.storage.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow

internal class InMemoryStore : KeyValueStore {
    val values = mutableMapOf<String, String>()
    override fun read(key: String): String? = synchronized(values) { values[key] }
    override fun write(key: String, value: String) = synchronized(values) { values[key] = value }
    override fun delete(key: String) = synchronized(values) { values.remove(key); Unit }
}

internal class FakeBackend : BackendClient {
    data class CustomerCall(val customerId: String, val environment: RevFoxEnvironment, val attributes: Map<String, String>?)

    val customerCalls = mutableListOf<CustomerCall>()
    val purchaseCalls = mutableListOf<Pair<String, String>>()

    /** The Play product id each purchase and transfer call sent, in order. */
    val purchaseProductIds = mutableListOf<String?>()
    val transferProductIds = mutableListOf<String?>()

    /** The package each purchase call reported, in order. */
    val purchasePackageIds = mutableListOf<String?>()
    val transferCalls = mutableListOf<Pair<String, String>>()
    val packagesCalls = mutableListOf<List<String>>()

    var customerHandler: (CustomerCall) -> CustomerResponse = { customerResponse(it.customerId) }
    var purchaseHandler: (customerId: String, token: String) -> PurchaseResponse = { customerId, token ->
        purchaseResponse(customerId, transactionId = "GPA.$token")
    }
    var transferHandler: (customerId: String, token: String) -> TransferResponse = { customerId, _ ->
        TransferResponse(success = true, eventType = "TRANSFER", customerId = customerId)
    }
    var packagesHandler: (List<String>) -> PackagesResponse = { PackagesResponse(success = true) }

    override suspend fun sendCustomerEvent(
        customerId: String,
        environment: RevFoxEnvironment,
        attributes: Map<String, String>?,
    ): CustomerResponse {
        val call = CustomerCall(customerId, environment, attributes)
        customerCalls += call
        return customerHandler(call)
    }

    override suspend fun sendTransferEvent(customerId: String, purchaseToken: String, productId: String?): TransferResponse {
        transferCalls += customerId to purchaseToken
        transferProductIds += productId
        return transferHandler(customerId, purchaseToken)
    }

    override suspend fun sendPurchaseEvent(
        customerId: String,
        purchaseToken: String,
        productId: String?,
        presentedPackageId: String?,
    ): PurchaseResponse {
        purchaseCalls += customerId to purchaseToken
        purchaseProductIds += productId
        purchasePackageIds += presentedPackageId
        return purchaseHandler(customerId, purchaseToken)
    }

    override suspend fun sendPackagesEvent(ids: List<String>): PackagesResponse {
        packagesCalls += ids
        return packagesHandler(ids)
    }
}

internal class FakeStoreClient : StoreClient {
    override val updates = MutableSharedFlow<List<StorePurchase>>(extraBufferCapacity = 16)

    var uncompleted = listOf<StorePurchase>()
    var owned = listOf<StorePurchase>()
    var products = listOf<StoreProductDetails>()
    var launchResult: StorePurchaseFlowResult = StorePurchaseFlowResult.Cancelled

    val completed = mutableListOf<Pair<String, Boolean>>()
    val launches = mutableListOf<Triple<String, String?, String?>>()

    override suspend fun uncompleted(): List<StorePurchase> = uncompleted
    override suspend fun ownedPurchases(): List<StorePurchase> = owned

    override suspend fun complete(purchase: StorePurchase, consume: Boolean) {
        completed += purchase.purchaseToken to consume
    }

    override suspend fun productDetails(productIds: List<String>): List<StoreProductDetails> =
        products.filter { it.productId in productIds }

    override suspend fun launchPurchase(
        activity: Activity,
        product: StoreProductDetails,
        offerToken: String?,
        obfuscatedAccountId: String?,
    ): StorePurchaseFlowResult {
        launches += Triple(product.productId, offerToken, obfuscatedAccountId)
        return launchResult
    }

    override suspend fun countryCode(): String? = "TR"
}

internal class FakeForeground : ForegroundSignal {
    private var callback: (() -> Unit)? = null
    override fun observe(onForeground: () -> Unit) {
        callback = onForeground
    }
    fun enterForeground() = callback?.invoke()
}

/** Everything a test drives `RevFox` through. */
internal class Harness(
    val store: InMemoryStore = InMemoryStore(),
    val backend: FakeBackend = FakeBackend(),
    val storeClient: FakeStoreClient = FakeStoreClient(),
    val foreground: FakeForeground = FakeForeground(),
    var deviceAttributes: Map<String, String> = mapOf("\$platform" to "android"),
    val environment: RevFoxEnvironment = RevFoxEnvironment.PRODUCTION,
) {
    val factory = DependencyFactory { _, _, _ ->
        Dependencies(
            store = store,
            backendClient = backend,
            storeClient = storeClient,
            deviceAttributes = { deviceAttributes },
            environment = environment,
            foreground = foreground,
        )
    }

    fun launch(scope: CoroutineScope, configuration: RevFoxConfiguration): RevFox {
        RevFox.resetForTesting(factory, scope)
        RevFox.initialize(testContext, configuration)
        return RevFox
    }
}

internal fun resetRevFox() = RevFox.resetForTesting(Harness().factory, CoroutineScope(Job()))

internal fun configuration(
    customerId: String? = null,
    finisher: RevFoxTransactionFinisher = RevFoxTransactionFinisher.AUTOMATIC,
    consumables: Set<String> = emptySet(),
) = RevFoxConfiguration(
    apiKey = "test-key",
    baseUrl = "https://revfox.example.com",
    customerId = customerId,
    transactionFinisher = finisher,
    consumableProductIds = consumables,
)

/** A context the SDK never reads; the fake dependency factory ignores it. */
internal val testContext: android.content.Context
    get() = object : android.content.ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context = this
    }

internal fun customerResponse(
    customerId: String,
    benefits: List<String> = emptyList(),
    purchases: List<PurchaseStatusResponse> = emptyList(),
) = CustomerResponse(
    success = true,
    eventType = "CUSTOMER",
    customerId = customerId,
    benefits = benefits,
    purchases = purchases,
)

internal fun purchaseResponse(
    customerId: String,
    transactionId: String,
    originalTransactionId: String = transactionId,
    productId: String = "pro:monthly",
    benefits: List<String>? = null,
    purchases: List<PurchaseStatusResponse>? = null,
) = PurchaseResponse(
    success = true,
    eventType = "PURCHASE",
    customerId = customerId,
    transaction = TransactionResponse(
        id = transactionId,
        originalTransactionId = originalTransactionId,
        customerId = customerId,
        ownerId = customerId,
        environment = "PRODUCTION",
        store = "PLAY_STORE",
        productId = productId,
        purchasedAtMs = 1_000,
        type = "INITIAL_PURCHASE",
        benefits = benefits,
    ),
    benefits = benefits,
    purchases = purchases,
)

internal fun statusResponse(
    productId: String,
    benefits: List<String>,
    isActive: Boolean = true,
    environment: String? = "PRODUCTION",
) = PurchaseStatusResponse(
    id = "GPA.$productId",
    store = "PLAY_STORE",
    productId = productId,
    environment = environment,
    benefits = benefits,
    isActive = isActive,
    willRenew = true,
    inGracePeriod = false,
    ownership = "PURCHASED",
    purchasedAtMs = 1_000,
)

internal fun storePurchase(
    token: String = "token-1",
    orderId: String? = "GPA.token-1",
    productId: String = "pro",
    isAcknowledged: Boolean = false,
    isPending: Boolean = false,
    accountId: String? = null,
) = StorePurchase(
    purchaseToken = token,
    orderId = orderId,
    productId = productId,
    purchaseTime = 1_000,
    isAcknowledged = isAcknowledged,
    isAutoRenewing = true,
    isPending = isPending,
    obfuscatedAccountId = accountId,
)

internal fun httpError(status: Int, message: String = "HTTP $status", code: RevFoxErrorCode = RevFoxErrorCode.HTTP_ERROR) =
    RevFoxException(code, message, httpStatus = status)

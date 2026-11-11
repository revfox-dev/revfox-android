package com.revfox

import android.app.Activity
import com.revfox.internal.Dependencies
import com.revfox.internal.DependencyFactory
import com.revfox.internal.ActivitySignal
import com.revfox.internal.ForegroundSignal
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.billing.StoreLaunchRequest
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
import com.revfox.internal.storage.StorageKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler

internal class InMemoryStore : KeyValueStore {
    val values = mutableMapOf<String, String>()
    var writeCount: Int = 0
    override fun read(key: String): String? = synchronized(values) { values[key] }
    override fun write(key: String, value: String) = synchronized(values) {
        writeCount++
        values[key] = value
    }
    override fun delete(key: String) = synchronized(values) {
        writeCount++
        values.remove(key)
        Unit
    }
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
    var diskSnapshot: () -> Map<String, String> = { emptyMap() }
    val diskAtTransfer = mutableListOf<Map<String, String>>()
    val packagesCalls = mutableListOf<List<String>>()

    /** Virtual time each customer call takes, so concurrent calls can overlap. */
    var customerDelayMs = 0L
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
        if (customerDelayMs > 0) delay(customerDelayMs)
        return customerHandler(call)
    }

    override suspend fun sendTransferEvent(customerId: String, purchaseToken: String, productId: String?): TransferResponse {
        transferCalls += customerId to purchaseToken
        diskAtTransfer += diskSnapshot()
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
    var ledgerSnapshot: () -> String? = { null }
    val ledgerAtComplete = mutableListOf<String?>()
    val launches = mutableListOf<Triple<String, String?, String?>>()
    var diskSnapshot: () -> Map<String, String> = { emptyMap() }
    val diskAtLaunch = mutableListOf<Map<String, String>>()

    override suspend fun uncompleted(): List<StorePurchase> = uncompleted
    override suspend fun ownedPurchases(): List<StorePurchase> = owned

    override suspend fun complete(purchase: StorePurchase, consume: Boolean) {
        ledgerAtComplete += ledgerSnapshot()
        completed += purchase.purchaseToken to consume
    }

    override suspend fun productDetails(productIds: List<String>): List<StoreProductDetails> =
        products.filter { it.productId in productIds }

    val launchRequests = mutableListOf<StoreLaunchRequest>()
    val inAppMessageActivities = mutableListOf<Activity>()
    var inAppMessageStatusUpdated: (() -> Unit)? = null

    override suspend fun launchPurchase(
        activity: Activity,
        product: StoreProductDetails,
        request: StoreLaunchRequest,
    ): StorePurchaseFlowResult {
        launches += Triple(product.productId, request.offerToken, request.obfuscatedAccountId)
        launchRequests += request
        diskAtLaunch += diskSnapshot()
        return launchResult
    }

    override fun showInAppMessages(activity: Activity, onStatusUpdated: () -> Unit) {
        inAppMessageActivities += activity
        inAppMessageStatusUpdated = onStatusUpdated
    }

    override suspend fun countryCode(): String? = "TR"
}

internal class FakeActivities : ActivitySignal {
    private var callback: ((Activity) -> Unit)? = null
    override fun nextResumed(onResumed: (Activity) -> Unit) {
        callback = onResumed
    }
    val isWaiting: Boolean get() = callback != null
    fun resume(activity: Activity) = callback?.also { callback = null }?.invoke(activity)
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
    val activities: FakeActivities = FakeActivities(),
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
            activities = activities,
        )
    }

    init {
        storeClient.ledgerSnapshot = { store.read(StorageKeys.TRANSACTION_LEDGER) }
        val disk = { synchronized(store.values) { store.values.toMap() } }
        storeClient.diskSnapshot = disk
        backend.diskSnapshot = disk
    }

    /** Disk writes run on the test scheduler, so `runCurrent()` is what puts them on disk. */
    fun reset(scope: CoroutineScope) =
        RevFox.resetForTesting(factory, scope, StandardTestDispatcher(scope.coroutineContext[TestCoroutineScheduler]))

    fun launch(scope: CoroutineScope, configuration: RevFoxConfiguration): RevFox {
        reset(scope)
        RevFox.initialize(testContext, configuration)
        return RevFox
    }
}

internal fun resetRevFox() = RevFox.resetForTesting(Harness().factory, CoroutineScope(Job()), StandardTestDispatcher())

internal fun configuration(
    customerId: String? = null,
    completedBy: PurchasesCompletedBy = PurchasesCompletedBy.REVFOX,
    consumables: Set<String> = emptySet(),
) = RevFoxConfiguration(
    apiKey = "test-key",
    baseUrl = "https://revfox.example.com",
    customerId = customerId,
    purchasesCompletedBy = completedBy,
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
    isAutoRenewing: Boolean = true,
) = StorePurchase(
    purchaseToken = token,
    orderId = orderId,
    productId = productId,
    purchaseTime = 1_000,
    isAcknowledged = isAcknowledged,
    isAutoRenewing = isAutoRenewing,
    isPending = isPending,
    obfuscatedAccountId = accountId,
)

internal fun httpError(status: Int, message: String = "HTTP $status", code: RevFoxErrorCode = RevFoxErrorCode.HTTP_ERROR) =
    RevFoxException(code, message, httpStatus = status)

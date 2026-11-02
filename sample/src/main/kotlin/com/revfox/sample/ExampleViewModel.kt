package com.revfox.sample

import android.app.Activity
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.revfox.RevFox
import com.revfox.RevFoxBasePlan
import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxCustomer
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxException
import com.revfox.RevFoxLogLevel
import com.revfox.RevFoxOffer
import com.revfox.RevFoxPackage
import com.revfox.RevFoxProduct
import com.revfox.RevFoxPurchaseResult
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** The harness's state, and every SDK call it makes. */
class ExampleViewModel(application: Application) : AndroidViewModel(application) {

    var baseUrl by mutableStateOf(BuildConfig.REVFOX_BASE_URL)
    var apiKey by mutableStateOf(BuildConfig.REVFOX_API_KEY)
    var configuredCustomerId by mutableStateOf("")
    var logLevel by mutableStateOf(RevFoxLogLevel.VERBOSE)

    /**
     * Which entitlements to read. Sandbox by default: the harness is for test
     * purchases, and a release build would otherwise read production and
     * never show them. `null` lets the SDK decide from the build type.
     */
    var environment by mutableStateOf<RevFoxEnvironment?>(RevFoxEnvironment.SANDBOX)
    var status by mutableStateOf("Not initialized.")
        private set
    var customer by mutableStateOf<RevFoxCustomer?>(null)
        private set
    var packageId by mutableStateOf("pro")
    var revFoxPackage by mutableStateOf<RevFoxPackage?>(null)
        private set
    var packageStatus by mutableStateOf("No package loaded.")
        private set
    var purchaseStatus by mutableStateOf("No purchase attempted.")
        private set
    var purchasingProductId by mutableStateOf<String?>(null)
        private set
    var restoreStatus by mutableStateOf("No restore attempted.")
        private set

    // Read on every recomposition; the status line changes whenever they do.
    val isInitialized: Boolean get() = RevFox.isInitialized
    val customerId: String? get() = RevFox.customerId

    init {
        // Everything the SDK has to say, including every request and response.
        RevFox.logLevel = logLevel

        viewModelScope.launch {
            RevFox.customer.filterNotNull().collect { update ->
                customer = update
                status = "Customer update received."
                Log.i(
                    TAG,
                    "customer update id=${update.id} anonymous=${update.isAnonymous} " +
                        "benefits=${update.benefits.joinToString(",")} purchases=${update.purchases.size}",
                )
            }
        }
    }

    fun changeLogLevel(level: RevFoxLogLevel) {
        logLevel = level
        RevFox.logLevel = level
    }

    fun initialize() {
        RevFox.logLevel = logLevel

        try {
            RevFox.initialize(
                getApplication(),
                RevFoxConfiguration(
                    apiKey = apiKey.trim(),
                    baseUrl = baseUrl.trim(),
                    customerId = configuredCustomerId.trim().ifEmpty { null },
                    allowInsecure = true,
                    environment = environment,
                ),
            )
            status = "Initialized. Waiting for backend sync…"
        } catch (e: RevFoxException) {
            status = "Failed: ${e.code} — ${e.message}${e.details()}"
        }
    }

    suspend fun fetchPackage() {
        packageStatus = "Fetching $packageId…"
        try {
            val fetched = RevFox.fetchPackage(packageId.trim())
            revFoxPackage = fetched
            packageStatus = "Loaded ${fetched.products.size} product(s)."
            Log.i(
                TAG,
                "package id=${fetched.id} products=${fetched.products.joinToString(",") { it.id }} " +
                    "prices=${fetched.products.joinToString(",") { it.prices() }}",
            )
        } catch (e: RevFoxException) {
            revFoxPackage = null
            packageStatus = "Failed: ${e.code} — ${e.message}${e.details()}"
            Log.e(TAG, "package fetch failed: ${e.code} ${e.message}")
        }
    }

    suspend fun purchase(activity: Activity, product: RevFoxProduct.OneTime) =
        runPurchase(product.id) { RevFox.purchase(activity, product) }

    suspend fun purchase(activity: Activity, basePlan: RevFoxBasePlan, offer: RevFoxOffer? = null) =
        runPurchase(listOfNotNull(basePlan.storeId, offer?.id).joinToString("/")) {
            RevFox.purchase(activity, basePlan, offer)
        }

    private suspend fun runPurchase(label: String, purchase: suspend () -> RevFoxPurchaseResult) {
        purchasingProductId = label
        purchaseStatus = "Purchasing $label…"

        try {
            when (val result = purchase()) {
                is RevFoxPurchaseResult.Success -> {
                    val (purchase, customer) = result
                    purchaseStatus = "success · purchase ${purchase.id} · type ${purchase.type}\n" +
                        "benefits: ${customer.benefits.orDash()}"
                    Log.i(
                        TAG,
                        "purchase success product=$label purchase=${purchase.id} " +
                            "env=${purchase.environment} benefits=${customer.benefits.joinToString(",")} " +
                            "purchases=${customer.purchases.size}",
                    )
                }
                RevFoxPurchaseResult.UserCancelled -> {
                    purchaseStatus = "cancelled"
                    Log.i(TAG, "purchase cancelled")
                }
                RevFoxPurchaseResult.Pending -> {
                    purchaseStatus = "pending — waiting on payment"
                    Log.i(TAG, "purchase pending")
                }
            }
        } catch (e: RevFoxException) {
            purchaseStatus = "failed: ${e.code} — ${e.message}${e.details()}"
            Log.e(TAG, "purchase failed code=${e.code} message=${e.message}${e.details().replace("\n", " ")}")
        } finally {
            purchasingProductId = null
        }
    }

    fun restore() {
        restoreStatus = "Restoring…"
        viewModelScope.launch {
            try {
                val customer = RevFox.restorePurchases()
                restoreStatus = "restored · ${customer.purchases.size} purchase(s)\n" +
                    "benefits: ${customer.benefits.orDash()}"
                Log.i(
                    TAG,
                    "restore success benefits=${customer.benefits.joinToString(",")} " +
                        "purchases=${customer.purchases.size}",
                )
            } catch (e: RevFoxException) {
                restoreStatus = "failed: ${e.code} — ${e.message}${e.details()}"
                Log.e(TAG, "restore failed code=${e.code} message=${e.message}")
            }
        }
    }

    /**
     * Wipes what the SDK persists, so an anonymous first launch can be
     * reproduced without reinstalling the app.
     */
    fun resetLocalState() {
        getApplication<Application>()
            .getSharedPreferences(SDK_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        customer = null
        status = "Local state cleared. Relaunch the app to initialize again."
    }

    private companion object {
        /** Where the SDK keeps everything it stores. */
        const val SDK_PREFERENCES = "com.revfox.sdk"
    }
}

const val TAG = "RevFoxExample"

/** What the store or backend said, beyond the SDK's own summary. */
fun RevFoxException.details(): String {
    val fields = listOfNotNull(
        httpStatus?.let { "httpStatus" to it },
        backendCode?.let { "backendCode" to it },
        playResponseCode?.let { "playResponseCode" to it },
        playDebugMessage?.let { "playDebugMessage" to it },
        productId?.let { "productId" to it },
        offerId?.let { "offerId" to it },
        orderId?.let { "orderId" to it },
    ) + backendDetails.map { (k, v) -> k to v }
    return if (fields.isEmpty()) "" else fields.joinToString("\n", prefix = "\n") { (k, v) -> "$k: $v" }
}

private fun RevFoxProduct.prices(): String = when (this) {
    is RevFoxProduct.OneTime -> price.formatted
    is RevFoxProduct.Subscription -> basePlans.joinToString("/") { it.price.formatted }
}

fun List<String>.orDash(): String = if (isEmpty()) "—" else joinToString(", ")

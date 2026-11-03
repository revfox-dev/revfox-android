package com.revfox.internal.billing

import android.app.Activity
import com.android.billingclient.api.Purchase
import com.revfox.RevFoxException
import com.revfox.RevFoxReplacementMode
import kotlinx.coroutines.flow.Flow

/**
 * The parts of a Play `Purchase` this SDK acts on.
 *
 * `Purchase` can only be built from Play's own JSON, so every decision that
 * depends on one — post it, complete it, derive benefits from it — would be
 * awkward to test against the concrete type. Everything below the public
 * surface works through this instead.
 */
internal data class StorePurchase(
    /** What the backend verifies, and the only field that leaves the device. */
    val purchaseToken: String,
    /** `GPA.1234-5678-9012-34567`, with `..N` appended for the Nth renewal. */
    val orderId: String?,
    /**
     * The Play product id, or `productId:basePlanId` once the purchase flow
     * knows which base plan was bought — Play itself does not say.
     */
    val productId: String,
    val purchaseTime: Long,
    val isAcknowledged: Boolean,
    val isAutoRenewing: Boolean,
    val isPending: Boolean,
    val obfuscatedAccountId: String?,
) {
    /** The product as Play names it, without a base plan. */
    val playProductId: String get() = productId.substringBefore(':')

    companion object {
        fun from(purchase: Purchase) = StorePurchase(
            purchaseToken = purchase.purchaseToken,
            orderId = purchase.orderId?.takeIf { it.isNotBlank() },
            productId = purchase.products.firstOrNull().orEmpty(),
            purchaseTime = purchase.purchaseTime,
            isAcknowledged = purchase.isAcknowledged,
            isAutoRenewing = purchase.isAutoRenewing,
            isPending = purchase.purchaseState == Purchase.PurchaseState.PENDING,
            obfuscatedAccountId = purchase.accountIdentifiers?.obfuscatedAccountId,
        )
    }
}

internal enum class StoreProductType { SUBS, INAPP }

/** The parts of a Play `ProductDetails` this SDK reads. */
internal data class StoreProductDetails(
    val productId: String,
    val type: StoreProductType,
    val name: String,
    val description: String,
    val oneTimeOffer: StorePricingPhase?,
    val subscriptionOffers: List<StoreSubscriptionOffer>,
    /** The Play `ProductDetails` itself, which launching a purchase needs. */
    val handle: Any? = null,
)

internal data class StoreSubscriptionOffer(
    val basePlanId: String,
    /** `null` for the base plan itself. */
    val offerId: String?,
    val offerToken: String,
    val tags: List<String>,
    val phases: List<StorePricingPhase>,
)

internal data class StorePricingPhase(
    val priceMicros: Long,
    val formattedPrice: String,
    val currencyCode: String,
    /** ISO 8601, such as `P1M`. Empty for a one-time price. */
    val billingPeriod: String,
    val billingCycleCount: Int,
    val recurrenceMode: Int,
) {
    companion object {
        // Mirrors ProductDetails.RecurrenceMode.
        const val INFINITE_RECURRING = 1
        const val FINITE_RECURRING = 2
        const val NON_RECURRING = 3
    }
}

internal data class StoreLaunchRequest(
    val offerToken: String?,
    val obfuscatedAccountId: String?,
    val isPersonalizedPrice: Boolean = false,
    val replacement: StoreReplacement? = null,
)

internal data class StoreReplacement(
    /** The Play product id, without a base plan. */
    val oldProductId: String,
    val oldPurchaseToken: String,
    val mode: RevFoxReplacementMode,
)

internal sealed interface StorePurchaseFlowResult {
    data class Purchased(val purchases: List<StorePurchase>) : StorePurchaseFlowResult
    data object Cancelled : StorePurchaseFlowResult
    data class Failed(val error: RevFoxException) : StorePurchaseFlowResult
}

/**
 * Where purchases come from. The real implementation is Play Billing; tests
 * supply their own so the recovery paths can be driven deterministically.
 */
internal interface StoreClient {
    /**
     * Purchases that arrive outside a purchase call: pending payments that
     * completed, purchases made from the Play Store app, promo codes.
     */
    val updates: Flow<List<StorePurchase>>

    /** Purchases nobody has acknowledged yet. This is the retry queue. */
    suspend fun uncompleted(): List<StorePurchase>

    /** What the customer currently owns, per Play. Pending payments excluded. */
    suspend fun ownedPurchases(): List<StorePurchase>

    /**
     * Acknowledges the purchase, or consumes it when [consume] is set so it can
     * be bought again. Never throws: a failure leaves it unacknowledged, and
     * Play reports it again on a later launch.
     */
    suspend fun complete(purchase: StorePurchase, consume: Boolean)

    /** Ids are Play product ids; subscriptions and one-time products alike. */
    suspend fun productDetails(productIds: List<String>): List<StoreProductDetails>

    suspend fun launchPurchase(
        activity: Activity,
        product: StoreProductDetails,
        request: StoreLaunchRequest,
    ): StorePurchaseFlowResult

    /**
     * Shows any message Play has for the customer, such as a declined payment.
     * [onStatusUpdated] runs if the customer fixed a subscription from it.
     */
    fun showInAppMessages(activity: Activity, onStatusUpdated: () -> Unit)

    /** The Play country, ISO 3166-1 alpha-2. Bounded in time; `null` if slow. */
    suspend fun countryCode(): String?
}

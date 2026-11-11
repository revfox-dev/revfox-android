package com.revfox.internal.networking

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal const val PLAY_STORE = "play_store"

@Serializable
internal data class CustomerEventBody(
    @SerialName("customer_id") val customerId: String,
    /**
     * Scopes which entitlements come back. Omitting it returns production and
     * sandbox together, which no build ever wants.
     */
    @SerialName("environment") val environment: String,
    @SerialName("country") val country: String? = null,
    @SerialName("attributes") val attributes: Map<String, String>? = null,
    @SerialName("event_type") val eventType: String = "CUSTOMER",
)

@Serializable
internal data class PurchaseEventBody(
    @SerialName("customer_id") val customerId: String,
    @SerialName("receipt") val receipt: String,
    @SerialName("country") val country: String? = null,
    @SerialName("store") val store: String = PLAY_STORE,
    @SerialName("event_type") val eventType: String = "PURCHASE",
    /**
     * The Play product id. Google only looks up a one-time product's
     * purchase together with it, so the backend needs it to verify one.
     */
    @SerialName("product_id") val productId: String? = null,
    /** The package the product was shown in. Left out when there is none. */
    @SerialName("presented_package_id") val presentedPackageId: String? = null,
)

@Serializable
internal data class TransferEventBody(
    @SerialName("customer_id") val customerId: String,
    @SerialName("receipt") val receipt: String,
    @SerialName("store") val store: String = PLAY_STORE,
    @SerialName("event_type") val eventType: String = "TRANSFER",
    /** The Play product id, needed to verify a one-time product's purchase. */
    @SerialName("product_id") val productId: String? = null,
)

@Serializable
internal data class PackagesEventBody(
    @SerialName("packages") val packages: List<String>,
    @SerialName("store") val store: String = PLAY_STORE,
    @SerialName("event_type") val eventType: String = "PACKAGES",
)

/**
 * `benefits` and `purchases` are omitted by the backend when the customer has
 * none, so both decode as optional and default to empty.
 */
@Serializable
internal data class CustomerResponse(
    @SerialName("success") val success: Boolean = false,
    @SerialName("event_type") val eventType: String = "",
    @SerialName("customer_id") val customerId: String,
    @SerialName("benefits") val benefits: List<String>? = null,
    @SerialName("purchases") val purchases: List<PurchaseStatusResponse>? = null,
)

@Serializable
internal data class PurchaseStatusResponse(
    @SerialName("id") val id: String,
    @SerialName("store") val store: String,
    @SerialName("product_id") val productId: String,
    @SerialName("environment") val environment: String? = null,
    @SerialName("benefits") val benefits: List<String>? = null,
    @SerialName("is_active") val isActive: Boolean,
    @SerialName("will_renew") val willRenew: Boolean,
    @SerialName("in_grace_period") val inGracePeriod: Boolean,
    @SerialName("ownership") val ownership: String? = null,
    @SerialName("purchased_at_ms") val purchasedAtMs: Long? = null,
    @SerialName("renewed_at_ms") val renewedAtMs: Long? = null,
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    @SerialName("unsubscribed_at_ms") val unsubscribedAtMs: Long? = null,
    @SerialName("billing_issue_detected_at_ms") val billingIssueDetectedAtMs: Long? = null,
    @SerialName("grace_period_expires_at_ms") val gracePeriodExpiresAtMs: Long? = null,
    @SerialName("period_type") val periodType: String? = null,
    @SerialName("management_url") val managementUrl: String? = null,
    @SerialName("pending_product_id") val pendingProductId: String? = null,
)

@Serializable
internal data class PurchaseResponse(
    @SerialName("success") val success: Boolean = false,
    @SerialName("event_type") val eventType: String = "",
    @SerialName("customer_id") val customerId: String,
    @SerialName("transaction") val transaction: TransactionResponse,
    @SerialName("benefits") val benefits: List<String>? = null,
    @SerialName("purchases") val purchases: List<PurchaseStatusResponse>? = null,
)

@Serializable
internal data class TransactionResponse(
    @SerialName("id") val id: String,
    @SerialName("original_transaction_id") val originalTransactionId: String = "",
    @SerialName("customer_id") val customerId: String,
    @SerialName("owner_id") val ownerId: String = "",
    @SerialName("account_id") val accountId: String? = null,
    @SerialName("environment") val environment: String,
    @SerialName("store") val store: String,
    @SerialName("product_id") val productId: String,
    @SerialName("product_display_name") val productDisplayName: String? = null,
    @SerialName("country") val country: String? = null,
    @SerialName("purchased_at_ms") val purchasedAtMs: Long,
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    @SerialName("price") val price: Double? = null,
    @SerialName("price_in_purchased_currency") val priceInPurchasedCurrency: Double? = null,
    @SerialName("amount_paid") val amountPaid: Double? = null,
    @SerialName("currency") val currency: String? = null,
    @SerialName("type") val type: String,
    @SerialName("renewal_number") val renewalNumber: Int? = null,
    @SerialName("commission_percentage") val commissionPercentage: Double? = null,
    @SerialName("tax_percentage") val taxPercentage: Double? = null,
    @SerialName("benefits") val benefits: List<String>? = null,
)

/**
 * A `TRANSFER` answers with either a transfer record or, when an anonymous
 * customer restored someone else's purchase, an alias. Neither is read; the
 * benefits it produced are asked for separately.
 */
@Serializable
internal data class TransferResponse(
    @SerialName("success") val success: Boolean = false,
    @SerialName("event_type") val eventType: String = "",
    @SerialName("customer_id") val customerId: String? = null,
)

@Serializable
internal data class PackagesResponse(
    @SerialName("success") val success: Boolean = false,
    @SerialName("event_type") val eventType: String = "",
    @SerialName("packages") val packages: List<PackageResponse>? = null,
    /** Set when every package was asked for and the project has a current one. */
    @SerialName("currentPackageIdentifier") val currentPackageIdentifier: String? = null,
    /**
     * Which benefits each store product grants. Optional because the backend
     * does not send it yet — until it does, the benefit map is filled in from
     * confirmed purchases alone. See `BenefitMap`.
     */
    @SerialName("benefits_by_product") val benefitsByProduct: Map<String, List<String>>? = null,
)

/** The backend writes these keys in camelCase, unlike the rest of the API. */
@Serializable
internal data class PackageResponse(
    @SerialName("packageIdentifier") val packageIdentifier: String,
    @SerialName("packageDisplayName") val packageDisplayName: String? = null,
    @SerialName("storeIds") val storeIds: List<String>? = null,
    @SerialName("metadata") val metadata: Map<String, String>? = null,
    @SerialName("products") val products: List<PackageProductResponse>? = null,
)

@Serializable
internal data class PackageProductResponse(
    @SerialName("identifier") val identifier: String,
    @SerialName("type") val type: String? = null,
    @SerialName("displayName") val displayName: String? = null,
    @SerialName("storeIds") val storeIds: List<String>? = null,
)

@Serializable
internal data class ErrorResponse(
    @SerialName("code") val code: String,
    @SerialName("message") val message: String,
    @SerialName("userInfo") val userInfo: Map<String, String> = emptyMap(),
)

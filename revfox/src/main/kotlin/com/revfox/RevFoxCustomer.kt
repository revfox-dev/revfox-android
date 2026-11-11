package com.revfox

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@Serializable
public data class RevFoxCustomer(
    val id: String,
    val isAnonymous: Boolean,
    val benefits: List<String>,
    val purchases: List<RevFoxOwnedPurchase>,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class RevFoxOwnedPurchase(
    val id: String,
    val productId: String,
    val store: String,
    /**
     * Which store this was bought against. A sandbox purchase never grants
     * anything in a production build, and the reverse is equally true.
     */
    val environment: RevFoxEnvironment,
    val benefits: List<String>,
    val isActive: Boolean,
    val willRenew: Boolean,
    val inGracePeriod: Boolean,
    @JsonNames("purchasedAt") val purchasedAtMillis: Long,
    @JsonNames("renewedAt") val renewedAtMillis: Long?,
    @JsonNames("expiresAt") val expiresAtMillis: Long?,
    @JsonNames("unsubscribedAt") val unsubscribedAtMillis: Long?,
    @JsonNames("billingIssueDetectedAt") val billingIssueDetectedAtMillis: Long?,
    /**
     * When the grace period of a failed renewal ends, while [inGracePeriod] is
     * true. The customer keeps access until then.
     */
    val gracePeriodExpiresAtMillis: Long? = null,
    /**
     * The pricing phase of the latest period: a free trial, an introductory
     * price, a promotional offer, a prepaid plan, or full price.
     */
    val periodType: RevFoxPeriodType = RevFoxPeriodType.NORMAL,
    /**
     * The store page where the customer manages the subscription, or `null`
     * for a one-time purchase or access granted from the RevFox panel. A
     * subscription bought on iOS links to the App Store.
     */
    val managementUrl: String? = null,
    /**
     * The product a subscription that will renew changes to at the end of its
     * period, or `null` without a scheduled change: a deferred Google Play
     * plan change (`productId:basePlanId`), or an App Store downgrade. Once
     * the change takes effect, [productId] is the new product.
     */
    val pendingProductId: String? = null,
)

/** The pricing phase of a purchase's latest period. */
@Serializable
public enum class RevFoxPeriodType {
    /** Full price, or a one-time purchase. */
    NORMAL,

    /** A free trial. */
    TRIAL,

    /** An introductory price. */
    INTRO,

    /**
     * A promotional offer or offer code, or access granted from the RevFox
     * panel or server API.
     */
    PROMOTIONAL,

    /** A prepaid plan. */
    PREPAID,
    ;

    internal companion object {
        /** A value this SDK does not know yet is treated as full price. */
        fun fromBackend(value: String?): RevFoxPeriodType =
            entries.firstOrNull { it.name == value?.uppercase() } ?: NORMAL
    }
}

/**
 * Which Play environment a purchase was made against.
 *
 * License testers buy in [SANDBOX]; everyone else in [PRODUCTION].
 */
@Serializable
public enum class RevFoxEnvironment {
    PRODUCTION,
    SANDBOX,
    ;

    internal companion object {
        /** Anything the backend does not call production is sandbox. */
        fun fromBackend(value: String?): RevFoxEnvironment? = when (value?.uppercase()) {
            null -> null
            "PRODUCTION" -> PRODUCTION
            else -> SANDBOX
        }
    }
}

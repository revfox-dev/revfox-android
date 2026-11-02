package com.revfox

import java.math.BigDecimal

/**
 * A Google Play product the store can sell right now, with prices as Play
 * reports them.
 */
public sealed interface RevFoxProduct {
    /** The Play product id. */
    public val id: String
    public val title: String
    public val description: String

    /**
     * The RevFox package this product was fetched through with
     * [RevFox.fetchPackage], or `null` for a product fetched on its own.
     */
    public val packageId: String?

    /** A one-time (in-app) product. */
    public data class OneTime(
        override val id: String,
        override val title: String,
        override val description: String,
        val price: RevFoxPrice,
        /** Listed in [RevFoxConfiguration.consumableProductIds], so a purchase is consumed. */
        val isConsumable: Boolean,
        override val packageId: String?,
    ) : RevFoxProduct

    /** A subscription, sold through its base plans. */
    public data class Subscription(
        override val id: String,
        override val title: String,
        override val description: String,
        val basePlans: List<RevFoxBasePlan>,
        override val packageId: String?,
    ) : RevFoxProduct
}

/** A base plan of a Play subscription: its own price and billing period. */
public data class RevFoxBasePlan(
    /** The Play product id of the subscription. */
    val productId: String,
    /** The Play base plan id. */
    val id: String,
    val price: RevFoxPrice,
    val billingPeriod: RevFoxPeriod,
    /** A prepaid plan does not renew; the customer tops it up by buying again. */
    val isPrepaid: Boolean,
    /**
     * The offers the customer is eligible for, in Play's order. With no offer
     * named, [RevFox.purchase] applies the first eligible offer Play currently
     * lists for the base plan, which can differ from this list if it was
     * fetched a while ago.
     */
    val offers: List<RevFoxOffer>,
    /** As [RevFoxProduct.packageId]; buying the plan reports this package. */
    val packageId: String?,
) {
    /** `productId:basePlanId`, the id the backend reports purchases of this plan under. */
    public val storeId: String get() = "$productId:$id"
}

/**
 * A Play subscription offer on a base plan. Offers tagged `revfox-ignore` are
 * never listed.
 */
public data class RevFoxOffer(
    /** The Play offer id. */
    val id: String,
    /** The offer's tags, as set in Play Console. */
    val tags: List<String>,
    /** Every pricing phase, in Play's order; the last is the base plan's own price. */
    val phases: List<RevFoxPricingPhase>,
)

public data class RevFoxPricingPhase(
    val price: RevFoxPrice,
    val billingPeriod: RevFoxPeriod,
    /** How many billing periods the phase lasts; `0` when it recurs indefinitely. */
    val cycleCount: Int,
    val recurrence: RevFoxRecurrence,
)

/** Mirrors Play's `RecurrenceMode`. */
public enum class RevFoxRecurrence {
    /** Repeats until the subscription is cancelled. */
    INFINITE,

    /** Repeats for [RevFoxPricingPhase.cycleCount] billing periods. */
    FINITE,

    /** Charged once. */
    NONE,
}

public data class RevFoxPrice(
    val amount: BigDecimal,
    /** Formatted by Play for the customer's locale, such as `$9.99`. */
    val formatted: String,
    /** ISO 4217. */
    val currencyCode: String,
)

public data class RevFoxPeriod(
    val unit: RevFoxPeriodUnit,
    val count: Int,
)

public enum class RevFoxPeriodUnit {
    DAY,
    WEEK,
    MONTH,
    YEAR,
}

public data class RevFoxPackage(
    val id: String,
    val displayName: String?,
    /** A subscription lists only the base plans the package names. */
    val products: List<RevFoxProduct>,
    val metadata: Map<String, String> = emptyMap(),
)

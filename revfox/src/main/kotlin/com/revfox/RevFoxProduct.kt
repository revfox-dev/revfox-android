package com.revfox

import com.revfox.internal.billing.best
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
    /** The offers the customer is eligible for, in Play's order. */
    val offers: List<RevFoxOffer>,
    /** As [RevFoxProduct.packageId]; buying the plan reports this package. */
    val packageId: String?,
) {
    /** `productId:basePlanId`, the id the backend reports purchases of this plan under. */
    public val storeId: String get() = "$productId:$id"

    /**
     * The offer [RevFox.purchase] applies when you name none: the one with the
     * longest free trial, then the one costing least before the base price.
     * Tag an offer `revfox-ignore` to keep it out. The purchase decides from
     * the offers Play lists at that moment, which can differ from [offers] if
     * they were fetched a while ago.
     */
    public val defaultOffer: RevFoxOffer? get() = offers.best()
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
    /** Text set on the package on the dashboard, such as a paywall's title. */
    val metadata: Map<String, String> = emptyMap(),
    /**
     * The package's products as configured on the dashboard, with their
     * types. Look products up with [product], or shorthands such as [monthly].
     */
    val packageProducts: List<RevFoxPackageProduct> = emptyList(),
) {
    /**
     * The Play product of the package's product of this type, or `null` when
     * it has none or Play did not return it. A subscription lists only the
     * base plans linked to that product.
     */
    public fun product(type: RevFoxPackageProductType): RevFoxProduct? =
        packageProducts.firstOrNull { it.type == type }?.let(::storeProduct)

    /** As [product], by identifier: `monthly`, or a custom product's identifier. */
    public fun product(identifier: String): RevFoxProduct? =
        packageProducts.firstOrNull { it.identifier == identifier }?.let(::storeProduct)

    public val monthly: RevFoxProduct? get() = product(RevFoxPackageProductType.MONTHLY)
    public val annual: RevFoxProduct? get() = product(RevFoxPackageProductType.ANNUAL)
    public val sixMonth: RevFoxProduct? get() = product(RevFoxPackageProductType.SIX_MONTH)
    public val threeMonth: RevFoxProduct? get() = product(RevFoxPackageProductType.THREE_MONTH)
    public val twoMonth: RevFoxProduct? get() = product(RevFoxPackageProductType.TWO_MONTH)
    public val weekly: RevFoxProduct? get() = product(RevFoxPackageProductType.WEEKLY)
    public val lifetime: RevFoxProduct? get() = product(RevFoxPackageProductType.LIFETIME)

    private fun storeProduct(packageProduct: RevFoxPackageProduct): RevFoxProduct? {
        for (storeId in packageProduct.storeIds) {
            val playId = storeId.substringBefore(':')
            val basePlanId = if (':' in storeId) storeId.substringAfter(':') else null
            when (val product = products.firstOrNull { it.id == playId } ?: continue) {
                is RevFoxProduct.OneTime -> if (basePlanId == null) return product
                is RevFoxProduct.Subscription -> {
                    // Every base plan of the subscription this product links.
                    val linked = product.basePlans.filter { plan ->
                        packageProduct.storeIds.any { it == plan.productId || it == plan.storeId }
                    }
                    if (linked.isNotEmpty()) return product.copy(basePlans = linked)
                }
            }
        }
        return null
    }
}

/**
 * The role a product has in its package, set on the RevFox dashboard. A
 * package has at most one product of each type except [CUSTOM].
 */
public enum class RevFoxPackageProductType {
    MONTHLY,
    ANNUAL,
    SIX_MONTH,
    THREE_MONTH,
    TWO_MONTH,
    WEEKLY,
    LIFETIME,

    /** Anything else, such as a consumable, found by its identifier. */
    CUSTOM,
    ;

    internal companion object {
        /** A value this SDK does not know yet is treated as custom. */
        fun fromBackend(value: String?): RevFoxPackageProductType =
            entries.firstOrNull { it.name == value?.uppercase() } ?: CUSTOM
    }
}

/**
 * One of a package's products as configured on the RevFox dashboard: what it
 * is called and which Play products it sells in this app. The products
 * themselves, with prices, are in [RevFoxPackage.products].
 */
public data class RevFoxPackageProduct(
    /**
     * How the package names the product: the type's name in lower case for
     * the standard types (`monthly`, `annual`, `six_month`, …), or the
     * identifier set on the dashboard for a custom product.
     */
    val identifier: String,
    val type: RevFoxPackageProductType,
    val displayName: String?,
    /** The Play ids linked to the product: `productId:basePlanId` for a subscription base plan. */
    val storeIds: List<String>,
)

/**
 * Every package configured for the app, and the one marked current on the
 * RevFox dashboard. Returned by [RevFox.fetchPackages].
 */
public data class RevFoxPackages(
    /** The package marked current, or `null` when there is none or it sells nothing Play returned. */
    val current: RevFoxPackage?,
    /** Every package by identifier, the current one included. */
    val all: Map<String, RevFoxPackage>,
) {
    /** The package with this identifier, or `null`. */
    public fun get(id: String): RevFoxPackage? = all[id]
}

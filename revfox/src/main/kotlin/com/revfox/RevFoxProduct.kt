package com.revfox

import java.math.BigDecimal

/**
 * Something the store can sell right now, with prices as Google Play reports
 * them.
 *
 * A Play subscription is sold through its base plans, so each base plan is its
 * own product here, with an id of the form `productId:basePlanId` — the same
 * form the backend reports purchases under. One-time products keep their plain
 * Play product id.
 */
public data class RevFoxProduct(
    val id: String,
    val kind: RevFoxProductKind,
    val title: String,
    val description: String,
    val price: BigDecimal,
    val displayPrice: String,
    val currencyCode: String?,
    val currencySymbol: String?,
    val subscriptionPeriod: RevFoxSubscriptionPeriod?,
    /** The Play subscription the base plan belongs to. */
    val subscriptionGroupId: String?,
    val isFamilyShareable: Boolean,
    /** The offer [RevFox.purchase] applies when you do not name one. */
    val introductoryOffer: RevFoxOffer?,
    val promotionalOffers: List<RevFoxOffer>,
    /**
     * The RevFox package this product was fetched through with
     * [RevFox.fetchPackage], or `null` for a product fetched on its own.
     * Buying the product reports it as the package the customer was shown.
     */
    val packageId: String? = null,
)

public enum class RevFoxProductKind {
    CONSUMABLE,
    NON_CONSUMABLE,
    AUTO_RENEWABLE_SUBSCRIPTION,
    NON_RENEWABLE_SUBSCRIPTION,
}

/**
 * A Play subscription offer, described by its first, discounted phase. The
 * phase after it is always the base plan's own price.
 */
public data class RevFoxOffer(
    /** The Play offer id. */
    val id: String?,
    val kind: RevFoxOfferKind,
    val paymentMode: RevFoxOfferPaymentMode,
    val price: BigDecimal,
    val displayPrice: String,
    val period: RevFoxSubscriptionPeriod,
    val periodCount: Int,
)

public enum class RevFoxOfferKind {
    INTRODUCTORY,
    PROMOTIONAL,
}

public enum class RevFoxOfferPaymentMode {
    PAY_AS_YOU_GO,
    PAY_UP_FRONT,
    FREE_TRIAL,
}

public data class RevFoxSubscriptionPeriod(
    val unit: RevFoxPeriodUnit,
    val value: Int,
)

public enum class RevFoxPeriodUnit {
    DAY,
    WEEK,
    MONTH,
    YEAR,
}

public data class RevFoxPackage(
    val id: String,
    val displayName: String? = null,
    val products: List<RevFoxProduct>,
    val metadata: Map<String, String> = emptyMap(),
)

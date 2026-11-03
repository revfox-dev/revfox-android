package com.revfox

/**
 * Replaces a subscription the customer already has, for an upgrade, downgrade
 * or base plan switch. Without it Play starts a second subscription and bills
 * for both.
 */
public data class RevFoxSubscriptionReplacement(
    /**
     * The subscription being replaced: its Play product id, or
     * `productId:basePlanId` as [RevFoxOwnedPurchase.productId] reports it.
     */
    val oldProductId: String,
    val mode: RevFoxReplacementMode,
)

/**
 * When the change takes effect and how it is charged. Mirrors Play's
 * `ReplacementMode`; see Play's documentation for which modes each kind of
 * change allows. Play refuses a mode it does not allow with
 * [RevFoxErrorCode.INVALID_PURCHASE].
 */
public enum class RevFoxReplacementMode {
    /** Takes effect now; the unused time is credited towards the new plan. */
    WITH_TIME_PRORATION,

    /** Takes effect now, charging the price difference for the rest of the period. */
    CHARGE_PRORATED_PRICE,

    /** Takes effect now, charging the new plan's full price. */
    CHARGE_FULL_PRICE,

    /** Takes effect now; the new price applies from the next renewal. */
    WITHOUT_PRORATION,

    /**
     * Takes effect at the next renewal. The purchase succeeds now, but the
     * customer keeps the old plan's benefits until then.
     */
    DEFERRED,
}

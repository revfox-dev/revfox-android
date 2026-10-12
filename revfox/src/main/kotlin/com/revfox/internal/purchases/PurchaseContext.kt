package com.revfox.internal.purchases

import com.revfox.RevFoxEnvironment

/**
 * Who a purchase belongs to right now, and whether this SDK is the one
 * finishing purchases. Read per purchase rather than captured once, because
 * identity can change while the observer is running.
 */
internal data class PurchaseContext(
    val customerId: String,
    val isAnonymous: Boolean,
    val environment: RevFoxEnvironment,
    val finishesTransactions: Boolean,
)

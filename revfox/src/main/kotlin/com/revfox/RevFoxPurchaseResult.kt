package com.revfox

public sealed interface RevFoxPurchaseResult {
    public data class Success(
        val transaction: RevFoxTransaction,
        val customer: RevFoxCustomer,
    ) : RevFoxPurchaseResult

    public data object UserCancelled : RevFoxPurchaseResult

    /**
     * The payment needs the customer to finish it elsewhere, such as cash at a
     * store. The purchase is reported once it completes, and arrives through
     * [RevFox.customerUpdates].
     */
    public data object Pending : RevFoxPurchaseResult
}

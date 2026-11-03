package com.revfox

/**
 * Every failure the SDK reports. Branch on [code]; [message] is for people.
 *
 * The remaining properties carry whatever detail the failure had and are
 * `null` (or empty) when it had none.
 */
public class RevFoxException internal constructor(
    public val code: RevFoxErrorCode,
    message: String,
    cause: Throwable? = null,
    /** The HTTP status the backend answered with, or `null` if it never answered. */
    public val httpStatus: Int? = null,
    /** The backend's own error code when it is not one of [RevFoxErrorCode]. */
    public val backendCode: String? = null,
    public val backendDetails: Map<String, String> = emptyMap(),
    /** Google Play's `BillingResponseCode` for store failures. */
    public val playResponseCode: Int? = null,
    public val playDebugMessage: String? = null,
    public val productId: String? = null,
    public val offerId: String? = null,
    public val orderId: String? = null,
) : Exception(message, cause)

/** The reason a [RevFoxException] was thrown. */
public enum class RevFoxErrorCode {
    NOT_INITIALIZED,
    ALREADY_INITIALIZED,
    ALREADY_ANONYMOUS,
    INVALID_API_KEY,
    INVALID_BASE_URL,
    INSECURE_URL,
    INVALID_CUSTOMER_ID,
    PACKAGE_NOT_FOUND,
    PRODUCT_NOT_FOUND,
    OFFER_NOT_FOUND,
    STORE_PRODUCTS_UNAVAILABLE,
    PRODUCT_ALREADY_PURCHASED,
    PURCHASE_FAILED,
    PURCHASE_IN_PROGRESS,
    PURCHASE_PENDING,
    PURCHASE_UNAVAILABLE,

    /** Google Play Billing is not available on this device or Google account. */
    PURCHASE_NOT_ALLOWED,

    /** The product is not sold to this customer, for example in their country. */
    PRODUCT_UNAVAILABLE,

    /** Google Play had a problem. Retrying later can succeed. */
    STORE_PROBLEM,

    /** The device's Play Store is too old for what was asked. */
    FEATURE_NOT_SUPPORTED,

    /**
     * Play refused the request as malformed, such as a replacement mode the
     * plan does not allow. A bug to fix, not something to show the customer.
     */
    INVALID_PURCHASE,

    /** The subscription named in [RevFoxSubscriptionReplacement] is not owned on this Google account. */
    OLD_SUBSCRIPTION_NOT_FOUND,
    NETWORK_FAILURE,
    INVALID_RESPONSE,

    /** The backend answered with an error that carried no recognisable body; see `httpStatus`. */
    HTTP_ERROR,
    RECEIPT_INVALID,
    RECEIPT_MALFORMED,
    RECEIPT_EXPIRED,
    TRANSACTION_NOT_FOUND,
    STORE_MISMATCH,
    PRODUCT_NOT_CONFIGURED,

    /** The backend sent an error code this SDK version does not know; see `backendCode`. */
    BACKEND_ERROR,
    ;

    /**
     * This code in snake_case, the form the backend's error codes take. Before
     * typed codes existed the SDK reported this string, except for [HTTP_ERROR]
     * (reported as `http_<status>`) and [BACKEND_ERROR] (reported as the
     * backend's own code).
     */
    public val wireName: String = name.lowercase()
}

package com.revfox

import java.net.URI

/**
 * How RevFox talks to your backend.
 *
 * @property apiKey The app's API key from the RevFox dashboard.
 * @property baseUrl Where your RevFox backend runs, such as
 *   `https://revfox.your-domain.com`.
 * @property customerId Your own id for the signed-in customer, when you know
 *   it at launch. Leave it `null` to start anonymously.
 * @property purchasesCompletedBy Whether RevFox acknowledges or consumes
 *   purchases ([PurchasesCompletedBy.REVFOX]) or your code does
 *   ([PurchasesCompletedBy.MY_APP]).
 * @property allowInsecure Permits an `http` [baseUrl]. Local development only.
 * @property environment Which entitlements this build reads. `null` picks
 *   [RevFoxEnvironment.SANDBOX] for debuggable builds and
 *   [RevFoxEnvironment.PRODUCTION] otherwise. Set it explicitly for a release
 *   build that license testers buy through.
 * @property consumableProductIds One-time products that can be bought again.
 *   Google Play does not say which products are consumable, so RevFox consumes
 *   exactly these and acknowledges every other purchase.
 * @property showInAppMessagesAutomatically Shows Play's in-app messages, such
 *   as a declined payment the customer can fix without leaving the app, the
 *   first time an activity resumes after [RevFox.initialize]. Turn it off to
 *   choose the moment yourself with [RevFox.showInAppMessages].
 */
public data class RevFoxConfiguration @JvmOverloads constructor(
    val apiKey: String,
    val baseUrl: String,
    val customerId: String? = null,
    val purchasesCompletedBy: PurchasesCompletedBy = PurchasesCompletedBy.REVFOX,
    val allowInsecure: Boolean = false,
    val environment: RevFoxEnvironment? = null,
    val consumableProductIds: Set<String> = emptySet(),
    val showInAppMessagesAutomatically: Boolean = true,
) {

    internal fun validate() {
        if (apiKey.isBlank()) {
            throw RevFoxException(RevFoxErrorCode.INVALID_API_KEY, "API key must not be empty.")
        }

        val uri = try {
            URI(baseUrl)
        } catch (e: Exception) {
            throw RevFoxException(RevFoxErrorCode.INVALID_BASE_URL, "baseUrl is not a valid URL.")
        }

        when (uri.scheme?.lowercase()) {
            "https" -> Unit
            "http" -> if (!allowInsecure) {
                throw RevFoxException(
                    RevFoxErrorCode.INSECURE_URL,
                    "http baseUrl requires allowInsecure = true (use only for local dev).",
                )
            }
            null -> throw RevFoxException(
                RevFoxErrorCode.INVALID_BASE_URL,
                "baseUrl must have a scheme (https or http).",
            )
            else -> throw RevFoxException(
                RevFoxErrorCode.INVALID_BASE_URL,
                "baseUrl scheme must be https (or http with allowInsecure).",
            )
        }

        if (uri.host.isNullOrEmpty()) {
            throw RevFoxException(RevFoxErrorCode.INVALID_BASE_URL, "baseUrl must have a host.")
        }

        if (customerId != null && customerId.isBlank()) {
            throw RevFoxException(
                RevFoxErrorCode.INVALID_CUSTOMER_ID,
                "customerId must not be empty or whitespace.",
            )
        }
    }
}

/** Who acknowledges or consumes purchases once Play has charged for them. */
public enum class PurchasesCompletedBy {
    /** RevFox acknowledges or consumes each purchase after the backend records it. */
    REVFOX,

    /** Your code does; report purchases with [RevFox.syncPurchase]. */
    MY_APP,
}

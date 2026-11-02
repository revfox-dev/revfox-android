package com.revfox

import kotlinx.serialization.Serializable

@Serializable
public data class RevFoxCustomer(
    val id: String,
    val isAnonymous: Boolean,
    val benefits: List<String>,
    val purchases: List<RevFoxOwnedPurchase>,
)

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
    val purchasedAtMillis: Long,
    val renewedAtMillis: Long?,
    val expiresAtMillis: Long?,
    val unsubscribedAtMillis: Long?,
    val billingIssueDetectedAtMillis: Long?,
)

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

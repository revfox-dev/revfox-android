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

package com.revfox

import com.revfox.internal.DateAsMillisSerializer
import kotlinx.serialization.Serializable
import java.util.Date

@Serializable
public data class RevFoxCustomer(
    val id: String,
    val isAnonymous: Boolean,
    val benefits: List<String>,
    val purchases: List<RevFoxPurchaseStatus>,
)

@Serializable
public data class RevFoxPurchaseStatus(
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
    val ownership: RevFoxOwnershipKind,
    @Serializable(DateAsMillisSerializer::class) val purchasedAt: Date,
    @Serializable(DateAsMillisSerializer::class) val renewedAt: Date?,
    @Serializable(DateAsMillisSerializer::class) val expiresAt: Date?,
    @Serializable(DateAsMillisSerializer::class) val unsubscribedAt: Date?,
    @Serializable(DateAsMillisSerializer::class) val billingIssueDetectedAt: Date?,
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

/** Kept for parity with the backend's vocabulary; Play has no family sharing. */
@Serializable
public enum class RevFoxOwnershipKind {
    PURCHASED,
    FAMILY_SHARED,
}

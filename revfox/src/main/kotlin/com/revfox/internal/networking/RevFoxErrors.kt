package com.revfox.internal.networking

import com.revfox.RevFoxErrorCode
import com.revfox.RevFoxException

/**
 * Codes that mean the payload itself will never be accepted, no matter how
 * often it is sent.
 *
 * The backend does not emit these yet, so today only a 422 reaches the same
 * conclusion.
 */
internal val PERMANENT_REJECTION_CODES = setOf(
    RevFoxErrorCode.RECEIPT_INVALID,
    RevFoxErrorCode.RECEIPT_MALFORMED,
    RevFoxErrorCode.RECEIPT_EXPIRED,
    RevFoxErrorCode.TRANSACTION_NOT_FOUND,
    RevFoxErrorCode.STORE_MISMATCH,
    RevFoxErrorCode.PRODUCT_NOT_CONFIGURED,
)

/**
 * Whether this purchase is worth completing, which is to say: throwing away.
 *
 * Completing is irreversible. Once a purchase is acknowledged (or consumed),
 * Play stops reporting it as uncompleted, so anything the backend has not
 * stored by then is gone — while the opposite mistake, refusing to complete something the
 * backend will never accept, only costs one retry per launch and shows up in
 * the log. (Play refunds a purchase nobody acknowledges within three days, so
 * a retry that never succeeds is not free either — but it is the backend's
 * failure to fix, not the SDK's to paper over.)
 *
 * A bare 4xx does not clear that bar. The backend answers
 * `400 play store service account credentials are required` when it has no
 * Play credentials configured — a server-side setup problem wearing a client
 * error's status code. Treating every 4xx as final would destroy every
 * purchase made against a half-configured install.
 *
 * So a rejection has to say so explicitly: either a `422`, or an error code
 * from [PERMANENT_REJECTION_CODES]. Anything else is retried.
 */
internal val RevFoxException.isPermanentRejection: Boolean
    get() {
        val status = httpStatus ?: return false
        if (status !in 400..499) return false
        return status == 422 || code in PERMANENT_REJECTION_CODES
    }

/** The two answers a `TRANSFER` gives that are not failures. */
internal enum class TransferRejection {
    /**
     * The backend holds no transaction with this id, so there is nothing to
     * move ownership of yet.
     */
    TRANSACTION_NOT_FOUND,

    /** The current customer already owns it. */
    ALREADY_OWNED,
}

/**
 * Both outcomes arrive as plain-text 400 bodies, so the message text is the
 * only signal available. The strings come from `errors.New` in the backend's
 * store; `TransferRejectionTest` pins them.
 */
internal val RevFoxException.transferRejection: TransferRejection?
    get() {
        if (httpStatus != 400) return null
        val text = message.orEmpty().lowercase()
        return when {
            "transaction not found" in text -> TransferRejection.TRANSACTION_NOT_FOUND
            "already belongs to customer" in text -> TransferRejection.ALREADY_OWNED
            else -> null
        }
    }

/**
 * The shape a failure takes when the backend never answered at all — no HTTP
 * status, so [isPermanentRejection] is false and the caller retries.
 */
internal fun networkFailure(underlying: Throwable): RevFoxException = RevFoxException(
    code = RevFoxErrorCode.NETWORK_FAILURE,
    message = "Could not reach the RevFox backend.",
    cause = underlying,
)

internal fun notInitialized(): RevFoxException =
    RevFoxException(RevFoxErrorCode.NOT_INITIALIZED, "Call RevFox.initialize first.")

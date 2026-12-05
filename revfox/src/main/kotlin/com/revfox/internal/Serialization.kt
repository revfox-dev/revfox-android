package com.revfox.internal

import kotlinx.serialization.json.Json
import java.security.MessageDigest
import kotlin.io.encoding.Base64

/** Storage format for everything the SDK writes to preferences. */
internal val storageJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun String.sha256(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * The account id Play gets for a customer: SHA-256 of the customer id in
 * standard base64, 44 characters. Play blocks purchases whose account id looks
 * like personal data and allows at most 64 characters, which a customer id
 * may not meet. The backend keeps the same hash for every customer to match
 * Play purchases back.
 */
internal fun String.obfuscatedAccountId(): String =
    Base64.encode(MessageDigest.getInstance("SHA-256").digest(toByteArray(Charsets.UTF_8)))

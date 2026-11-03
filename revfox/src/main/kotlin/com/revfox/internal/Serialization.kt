package com.revfox.internal

import kotlinx.serialization.json.Json
import java.security.MessageDigest

/** Storage format for everything the SDK writes to preferences. */
internal val storageJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun String.sha256(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

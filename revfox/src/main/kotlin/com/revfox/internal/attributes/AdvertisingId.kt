package com.revfox.internal.attributes

import android.content.Context
import com.revfox.internal.log

private const val ADVERTISING_ID_CLIENT = "com.google.android.gms.ads.identifier.AdvertisingIdClient"
private const val ZERO_ID = "00000000-0000-0000-0000-000000000000"

/**
 * The Google advertising ID, read through Google's ads identifier library when the app includes
 * it (`com.google.android.gms:play-services-ads-identifier`), so the SDK does not depend on it.
 * `null` without the library, when the user opted out of ad personalization, or on failure.
 * Blocks; call it off the main thread.
 */
internal fun readGoogleAdvertisingId(context: Context): String? = try {
    val client = Class.forName(ADVERTISING_ID_CLIENT)
    val info = client.getMethod("getAdvertisingIdInfo", Context::class.java).invoke(null, context)
    if (info == null) {
        null
    } else {
        val limited = info.javaClass.getMethod("isLimitAdTrackingEnabled").invoke(info) as? Boolean ?: true
        val id = info.javaClass.getMethod("getId").invoke(info) as? String
        if (limited || id.isNullOrBlank() || id == ZERO_ID) null else id
    }
} catch (e: ClassNotFoundException) {
    log.debug { "Google's ads identifier library is not in the app; the advertising ID is not collected" }
    null
} catch (e: Exception) {
    log.warn { "could not read the Google advertising ID: ${e.cause ?: e}" }
    null
}

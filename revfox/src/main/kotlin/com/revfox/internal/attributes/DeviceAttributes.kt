package com.revfox.internal.attributes

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.revfox.BuildConfig
import com.revfox.RevFox
import com.revfox.RevFoxPlatformInfo
import java.util.Locale
import java.util.TimeZone

/**
 * What the SDK reports about the device and app on its own. Only things the
 * platform hands over without asking the user — nothing here needs a
 * permission.
 */
internal fun interface DeviceAttributes {
    suspend fun collect(): Map<String, String>
}

internal class AndroidDeviceAttributes(
    context: Context,
    private val storefront: suspend () -> String?,
) : DeviceAttributes {

    private val context = context.applicationContext

    override suspend fun collect(): Map<String, String> {
        val attributes = mutableMapOf(
            AttributeKey.PLATFORM to "android",
            AttributeKey.OS_VERSION to osVersion(Build.VERSION.RELEASE.orEmpty(), Build.VERSION.SDK_INT),
            AttributeKey.DEVICE_MANUFACTURER to Build.MANUFACTURER.orEmpty(),
            AttributeKey.DEVICE_MODEL to Build.MODEL.orEmpty(),
            AttributeKey.LOCALE to Locale.getDefault().toString(),
            AttributeKey.TIMEZONE to TimeZone.getDefault().id,
            AttributeKey.INSTALL_SOURCE to installSource(),
        )
        attributes[AttributeKey.SDK_VERSION] = sdkVersion(RevFox.platformInfo, BuildConfig.SDK_VERSION)
        packageVersion()?.let { (name, code) ->
            name?.let { attributes[AttributeKey.APP_VERSION] = it }
            attributes[AttributeKey.APP_BUILD] = code.toString()
        }
        storefront()?.let { attributes[AttributeKey.STOREFRONT] = it }
        return attributes
    }

    @Suppress("DEPRECATION")
    private fun packageVersion(): Pair<String?, Long>? = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        info.versionName to code
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * Where this build came from: `play_store`, `debug` for a debuggable build
     * run from the IDE, or the installer's package name for anything else.
     */
    @Suppress("DEPRECATION")
    private fun installSource(): String {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return "debug"
        val installer = try {
            if (Build.VERSION.SDK_INT >= 30) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        } catch (e: Exception) {
            null
        }
        return when (installer) {
            null -> "unknown"
            "com.android.vending" -> "play_store"
            else -> installer
        }
    }
}

/**
 * The Android version with its API level, `14 (API 34)`, the form RevenueCat's
 * `$deviceVersion` is imported in. The release name alone does not tell
 * developer previews and point releases apart; the API level does.
 */
internal fun osVersion(release: String, apiLevel: Int): String = when {
    release.isBlank() -> if (apiLevel > 0) "API $apiLevel" else ""
    apiLevel > 0 -> "$release (API $apiLevel)"
    else -> release
}

/**
 * The SDK the app is built with: this one's version, or a wrapper's name and
 * version, `flutter 0.2.0`. A wrapper's release pins the version of this SDK
 * it ships, so its own version says which this is too.
 */
internal fun sdkVersion(platform: RevFoxPlatformInfo?, nativeVersion: String): String =
    platform?.let { "${it.flavor} ${it.version}" } ?: nativeVersion

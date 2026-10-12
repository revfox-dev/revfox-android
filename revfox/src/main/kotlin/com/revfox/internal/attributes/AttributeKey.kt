package com.revfox.internal.attributes

/**
 * Reserved customer attribute keys. The dashboard groups and labels these;
 * anything without a `$` is shown as a custom attribute.
 */
internal object AttributeKey {
    const val RESERVED_PREFIX = "$"

    // Collected by the SDK.
    const val ANONYMOUS = "\$anonymous"
    const val PLATFORM = "\$platform"
    const val OS_VERSION = "\$os_version"
    const val DEVICE_MODEL = "\$device_model"
    const val DEVICE_MANUFACTURER = "\$device_manufacturer"
    const val APP_VERSION = "\$app_version"
    const val APP_BUILD = "\$app_build"
    const val SDK_VERSION = "\$sdk_version"
    const val LOCALE = "\$locale"
    const val TIMEZONE = "\$timezone"
    const val STOREFRONT = "\$storefront"
    const val INSTALL_SOURCE = "\$install_source"

    // Handed over by the app. The SDK never collects these itself.
    const val PUSH_TOKEN = "\$push_token"
    const val EMAIL = "\$email"
    const val DISPLAY_NAME = "\$display_name"
    const val PHONE_NUMBER = "\$phone_number"
    const val GAID = "\$gaid"
    const val MEDIA_SOURCE = "\$media_source"
    const val CAMPAIGN = "\$campaign"
    const val AD_GROUP = "\$ad_group"
    const val AD = "\$ad"
    const val KEYWORD = "\$keyword"

    /**
     * App-set keys that describe this install rather than the person using it,
     * so they survive sign-out. Every other app-set key — including all custom
     * ones — belongs to the customer it was set for.
     */
    val DEVICE_SCOPED = setOf(PUSH_TOKEN, GAID, MEDIA_SOURCE, CAMPAIGN, AD_GROUP, AD, KEYWORD)
}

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
    const val IP = "\$ip"

    /** Sent once the app opts in with `collectDeviceIdentifiers()`; the others above are always sent. */
    val DEVICE_DETAILS = setOf(DEVICE_MODEL, OS_VERSION, DEVICE_MANUFACTURER)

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
    const val CREATIVE = "\$creative"

    // Identifiers in other tools, for their integrations.
    const val ADJUST_ID = "\$adjust_id"
    const val APPSFLYER_ID = "\$appsflyer_id"
    const val APPSTACK_ID = "\$appstack_id"
    const val FB_ANON_ID = "\$fb_anon_id"
    const val FIREBASE_APP_INSTANCE_ID = "\$firebase_app_instance_id"
    const val KOCHAVA_DEVICE_ID = "\$kochava_device_id"
    const val SINGULAR_DEVICE_ID = "\$singular_device_id"
    const val TENJIN_ID = "\$tenjin_id"
    const val AIRSHIP_CHANNEL_ID = "\$airship_channel_id"
    const val AMPLITUDE_DEVICE_ID = "\$amplitude_device_id"
    const val AMPLITUDE_USER_ID = "\$amplitude_user_id"
    const val MIXPANEL_DISTINCT_ID = "\$mixpanel_distinct_id"
    const val MPARTICLE_ID = "\$mparticle_id"
    const val ONESIGNAL_ID = "\$onesignal_id"
    const val ONESIGNAL_USER_ID = "\$onesignal_user_id"
    const val CLEVERTAP_ID = "\$clevertap_id"
    const val POSTHOG_USER_ID = "\$posthog_user_id"
    const val CUSTOMERIO_ID = "\$customerio_id"
    const val ITERABLE_USER_ID = "\$iterable_user_id"
    const val ITERABLE_CAMPAIGN_ID = "\$iterable_campaign_id"
    const val ITERABLE_TEMPLATE_ID = "\$iterable_template_id"
    const val BRAZE_ALIAS_NAME = "\$braze_alias_name"
    const val BRAZE_ALIAS_LABEL = "\$braze_alias_label"

    /**
     * App-set keys that describe this install rather than the person using it,
     * so they survive sign-out. Every other app-set key — including all custom
     * ones — belongs to the customer it was set for.
     */
    val DEVICE_SCOPED = setOf(
        PUSH_TOKEN, GAID, IP, MEDIA_SOURCE, CAMPAIGN, AD_GROUP, AD, KEYWORD, CREATIVE,
        ADJUST_ID, APPSFLYER_ID, APPSTACK_ID, FB_ANON_ID, FIREBASE_APP_INSTANCE_ID, KOCHAVA_DEVICE_ID, SINGULAR_DEVICE_ID, TENJIN_ID, AIRSHIP_CHANNEL_ID, AMPLITUDE_DEVICE_ID,
    )
}

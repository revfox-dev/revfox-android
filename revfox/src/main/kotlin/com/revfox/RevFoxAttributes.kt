package com.revfox

import com.revfox.internal.RevFoxEngine
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.log

/**
 * Attributes describe a customer on the dashboard. RevFox reports the device,
 * app and locale on its own; everything personal comes from the attribute
 * setters and is never collected without them. Values are saved straight away
 * and sent with the next customer sync, which starts immediately once RevFox
 * is initialized. Nothing is lost offline — unsent values go out on a later
 * launch or foreground. They can be set before [RevFox.initialize].
 *
 * Passing `null` to a setter clears the value. Personal values — email, name,
 * phone number, custom attributes, and the customer's IDs in analytics and
 * messaging tools — belong to the current customer and are dropped when
 * [RevFox.clearCustomer] signs them out or [RevFox.setCustomer] switches to someone else.
 * Push token, advertising and attribution values, including the install's IDs
 * in attribution tools, describe the install and are kept.
 */
public class RevFoxAttributes internal constructor(
    private val lock: Any,
    private val engineProvider: () -> RevFoxEngine?,
) {
    private val pending = linkedMapOf<String, String>()
    private var collectOnInitialize = false

    /**
     * Sets custom attributes. Keys starting with `$` are reserved for RevFox
     * and are ignored; use the dedicated setters for those.
     */
    public fun set(attributes: Map<String, String?>) {
        val accepted = attributes.filterKeys { key ->
            val reserved = key.startsWith(AttributeKey.RESERVED_PREFIX)
            if (reserved) log.warn { "ignoring reserved attribute key $key" }
            !reserved
        }
        setAttributeValues(accepted)
    }

    public fun setEmail(email: String?): Unit = setAttributeValues(mapOf(AttributeKey.EMAIL to email))

    /** The name shown as the customer's profile title. */
    public fun setDisplayName(displayName: String?): Unit =
        setAttributeValues(mapOf(AttributeKey.DISPLAY_NAME to displayName))

    /** In E.164 format, such as `+905551234567`. */
    public fun setPhoneNumber(phoneNumber: String?): Unit =
        setAttributeValues(mapOf(AttributeKey.PHONE_NUMBER to phoneNumber))

    /** The Firebase Cloud Messaging registration token. */
    public fun setPushToken(token: String?): Unit = setAttributeValues(mapOf(AttributeKey.PUSH_TOKEN to token))

    /**
     * Sends the device's identifiers, so the customer can be matched with
     * attribution and ad tools: the IP address the app connects from as
     * `$ip`, the device model, OS version and manufacturer (from then on, at
     * every launch), and the Google advertising ID as `$gaid`, read from
     * Google's ads identifier library when the app includes it
     * (`com.google.android.gms:play-services-ads-identifier`, which also adds
     * the `AD_ID` permission) and the user has not opted out of ad
     * personalization. Can be called before [RevFox.initialize].
     */
    public fun collectDeviceIdentifiers() {
        val engine = synchronized(lock) {
            engineProvider() ?: run {
                collectOnInitialize = true
                return
            }
        }
        engine.collectDeviceIdentifiers()
    }

    /**
     * Whether setting an install's ID in an attribution tool, such as
     * [setAdjustId] or [setAppsflyerId], also sends the advertising ID, as
     * [collectDeviceIdentifiers] does. Those tools match purchases to installs
     * by device ID. On by default.
     */
    @Volatile
    public var automaticDeviceIdentifierCollectionEnabled: Boolean = true

    private fun collectDeviceIdentifiersAutomatically() {
        if (automaticDeviceIdentifierCollectionEnabled) collectDeviceIdentifiers()
    }

    /**
     * The Google advertising id. Only set this when the user has not opted out
     * of ad personalization.
     */
    public fun setAdvertisingId(gaid: String?): Unit =
        setAttributeValues(mapOf(AttributeKey.GAID to gaid))

    /** The attribution network or channel, for example from AppsFlyer or Adjust. */
    public fun setMediaSource(mediaSource: String?): Unit =
        setAttributeValues(mapOf(AttributeKey.MEDIA_SOURCE to mediaSource))

    public fun setCampaign(campaign: String?): Unit = setAttributeValues(mapOf(AttributeKey.CAMPAIGN to campaign))

    /** The attribution ad group or ad set. */
    public fun setAdGroup(adGroup: String?): Unit = setAttributeValues(mapOf(AttributeKey.AD_GROUP to adGroup))

    /** The attribution ad or creative. */
    public fun setAd(ad: String?): Unit = setAttributeValues(mapOf(AttributeKey.AD to ad))

    /** The attribution keyword. */
    public fun setKeyword(keyword: String?): Unit = setAttributeValues(mapOf(AttributeKey.KEYWORD to keyword))

    /** The attribution creative. */
    public fun setCreative(creative: String?): Unit = setAttributeValues(mapOf(AttributeKey.CREATIVE to creative))

    /** The Adjust device ID (`Adjust.adid`). */
    public fun setAdjustId(adjustId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.ADJUST_ID to adjustId))
    }

    /** The AppsFlyer ID (`AppsFlyerLib.getAppsFlyerUID`). */
    public fun setAppsflyerId(appsflyerId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.APPSFLYER_ID to appsflyerId))
    }

    /** The Appstack ID. */
    public fun setAppstackId(appstackId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.APPSTACK_ID to appstackId))
    }

    /** The Facebook SDK's anonymous ID (`AppEvents.anonymousID`). */
    public fun setFbAnonymousId(fbAnonymousId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.FB_ANON_ID to fbAnonymousId))
    }

    /** The Firebase Analytics app instance ID. */
    public fun setFirebaseAppInstanceId(firebaseAppInstanceId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.FIREBASE_APP_INSTANCE_ID to firebaseAppInstanceId))
    }

    /** The Kochava device ID. */
    public fun setKochavaDeviceId(kochavaDeviceId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.KOCHAVA_DEVICE_ID to kochavaDeviceId))
    }

    /** The Singular device ID. */
    public fun setSingularDeviceId(singularDeviceId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.SINGULAR_DEVICE_ID to singularDeviceId))
    }

    /** The Tenjin analytics installation ID. */
    public fun setTenjinAnalyticsInstallationId(tenjinAnalyticsInstallationId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.TENJIN_ID to tenjinAnalyticsInstallationId))
    }

    /** The Airship channel ID. */
    public fun setAirshipChannelId(airshipChannelId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.AIRSHIP_CHANNEL_ID to airshipChannelId))
    }

    /** The Amplitude device ID. */
    public fun setAmplitudeDeviceId(amplitudeDeviceId: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.AMPLITUDE_DEVICE_ID to amplitudeDeviceId))
    }

    /** The Amplitude user ID. */
    public fun setAmplitudeUserId(amplitudeUserId: String?): Unit = setAttributeValues(mapOf(AttributeKey.AMPLITUDE_USER_ID to amplitudeUserId))

    /** The Mixpanel distinct ID. */
    public fun setMixpanelDistinctId(mixpanelDistinctId: String?): Unit = setAttributeValues(mapOf(AttributeKey.MIXPANEL_DISTINCT_ID to mixpanelDistinctId))

    /** The mParticle ID (MPID). */
    public fun setMparticleId(mparticleId: String?): Unit = setAttributeValues(mapOf(AttributeKey.MPARTICLE_ID to mparticleId))

    /** The OneSignal ID. */
    public fun setOnesignalId(onesignalId: String?): Unit = setAttributeValues(mapOf(AttributeKey.ONESIGNAL_ID to onesignalId))

    /** The OneSignal external user ID. */
    public fun setOnesignalUserId(onesignalUserId: String?): Unit = setAttributeValues(mapOf(AttributeKey.ONESIGNAL_USER_ID to onesignalUserId))

    /** The CleverTap ID. */
    public fun setCleverTapId(cleverTapId: String?): Unit = setAttributeValues(mapOf(AttributeKey.CLEVERTAP_ID to cleverTapId))

    /** The PostHog distinct ID. */
    public fun setPostHogUserId(postHogUserId: String?): Unit = setAttributeValues(mapOf(AttributeKey.POSTHOG_USER_ID to postHogUserId))

    /** The Customer.io ID. */
    public fun setCustomerioId(customerioId: String?): Unit = setAttributeValues(mapOf(AttributeKey.CUSTOMERIO_ID to customerioId))

    /** The Iterable user ID. */
    public fun setIterableUserId(iterableUserId: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_USER_ID to iterableUserId))

    /** The Iterable campaign that led to the purchase. */
    public fun setIterableCampaignId(iterableCampaignId: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_CAMPAIGN_ID to iterableCampaignId))

    /** The Iterable template that led to the purchase. */
    public fun setIterableTemplateId(iterableTemplateId: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_TEMPLATE_ID to iterableTemplateId))

    /** The Braze user alias name; set with `setBrazeAliasLabel`. */
    public fun setBrazeAliasName(brazeAliasName: String?): Unit = setAttributeValues(mapOf(AttributeKey.BRAZE_ALIAS_NAME to brazeAliasName))

    /** The Braze user alias label; set with `setBrazeAliasName`. */
    public fun setBrazeAliasLabel(brazeAliasLabel: String?): Unit = setAttributeValues(mapOf(AttributeKey.BRAZE_ALIAS_LABEL to brazeAliasLabel))

    private fun setAttributeValues(values: Map<String, String?>) {
        if (values.isEmpty()) return
        val engine = synchronized(lock) {
            engineProvider() ?: run {
                values.forEach { (key, value) -> pending[key] = value.orEmpty() }
                return
            }
        }
        engine.setAttributeValues(values)
    }

    internal class Pending(val values: Map<String, String>, val collectDeviceIdentifiers: Boolean)

    /** Called with the facade's lock held. */
    internal fun takePending(): Pending {
        val taken = Pending(pending.toMap(), collectOnInitialize)
        pending.clear()
        collectOnInitialize = false
        return taken
    }

    internal fun reset() {
        synchronized(lock) {
            pending.clear()
            collectOnInitialize = false
        }
        automaticDeviceIdentifierCollectionEnabled = true
    }
}

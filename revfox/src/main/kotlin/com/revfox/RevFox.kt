package com.revfox

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.Purchase
import com.revfox.internal.DependencyFactory
import com.revfox.internal.RevFoxEngine
import com.revfox.internal.androidDependencies
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.attributes.readGoogleAdvertisingId
import com.revfox.internal.log
import com.revfox.internal.networking.notInitialized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The SDK's entry point.
 *
 * ```kotlin
 * RevFox.initialize(context, RevFoxConfiguration(apiKey, baseUrl))
 * ```
 *
 * Attributes describe a customer on the dashboard. RevFox reports the device,
 * app and locale on its own; everything personal comes from the attribute
 * setters and is never collected without them. Values are saved straight away
 * and sent with the next customer sync, which starts immediately once RevFox
 * is initialized. Nothing is lost offline — unsent values go out on a later
 * launch or foreground. They can be set before [initialize].
 *
 * Passing `null` to a setter clears the value. Personal values — email, name,
 * phone number, custom attributes, and the customer's IDs in analytics and
 * messaging tools — belong to the current customer and are dropped when
 * [clearCustomer] signs them out or [setCustomer] switches to someone else.
 * Push token, advertising and attribution values, including the install's IDs
 * in attribution tools, describe the install and are kept.
 */
public object RevFox {
    private val lock = Any()

    @Volatile
    internal var engine: RevFoxEngine? = null

    @Volatile
    private var dependencyFactory: DependencyFactory = androidDependencies

    @Volatile
    private var scope: CoroutineScope = defaultScope()

    /** One thread, so disk writes land in the order they were made. */
    @Volatile
    private var ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val earlyAttributes = linkedMapOf<String, String>()
    private var collectIdentifiersOnInitialize = false
    private val customerState = MutableStateFlow<RevFoxCustomer?>(null)

    @Volatile
    internal var platformInfo: RevFoxPlatformInfo? = null

    /** Reads the Google advertising ID; replaced in tests. */
    @Volatile
    internal var advertisingIdReader: (Context) -> String? = ::readGoogleAdvertisingId

    /**
     * Names the wrapper this SDK runs under. Call it before [initialize];
     * apps using RevFox directly never need it.
     */
    @JvmStatic
    public fun setPlatformInfo(info: RevFoxPlatformInfo?) {
        platformInfo = info
    }

    /**
     * Minimum level the SDK logs at. Defaults to [RevFoxLogLevel.INFO]; set
     * [RevFoxLogLevel.DEBUG] while integrating to see every request and
     * response.
     */
    @JvmStatic
    public var logLevel: RevFoxLogLevel
        get() = log.level
        set(value) {
            log.level = value
        }

    /**
     * Routes SDK log output somewhere other than Logcat, such as your own
     * logger or crash reporter. Set `null` to restore the default.
     */
    @JvmStatic
    public var logHandler: RevFoxLogHandler?
        get() = log.handler
        set(value) {
            log.handler = value
        }

    /**
     * Configures the SDK. Call once, as early in launch as you can — typically
     * from `Application.onCreate`.
     *
     * @throws RevFoxException if already initialized, or if [configuration] is
     *   invalid.
     */
    public fun initialize(context: Context, configuration: RevFoxConfiguration) {
        if (isInitialized) throw alreadyInitialized()
        configuration.validate()

        val appContext = context.applicationContext
        val scope = scope
        val dependencies = dependencyFactory.create(appContext, configuration, scope)

        val engine = synchronized(lock) {
            if (engine != null) throw alreadyInitialized()
            RevFoxEngine(
                dependencies = dependencies,
                configuration = configuration,
                scope = scope,
                ioDispatcher = ioDispatcher,
                earlyAttributes = earlyAttributes.toMap(),
                collectDeviceIdentifiers = collectIdentifiersOnInitialize,
                customerState = customerState,
                readAdvertisingId = { advertisingIdReader(appContext) },
            ).also {
                engine = it
                earlyAttributes.clear()
                collectIdentifiersOnInitialize = false
            }
        }
        engine.start()
    }

    public val isInitialized: Boolean
        get() = engine != null

    /** The current customer's id, or `null` before [initialize]. */
    public val customerId: String?
        get() = engine?.customerId

    /**
     * The customer, now and every time it changes. `null` until one is known;
     * right after [initialize] it is the cached snapshot when there is one, so
     * a paywall can render before the network answers. Collecting can start
     * before [initialize].
     */
    public val customer: StateFlow<RevFoxCustomer?> = customerState.asStateFlow()

    /**
     * Tells RevFox which of your customers is using the app.
     *
     * Call this when someone signs in. If the app has been running anonymously
     * — because nobody had signed in yet when [initialize] ran — anything
     * bought during that time is carried over to the customer you name here.
     *
     * The change is only made once the backend has accepted it. If this
     * throws, RevFox is still running as whoever it was before, so calling it
     * again later carries the same purchases over; nothing is lost by a
     * failure.
     *
     * @return The customer as the backend sees them, including everything they
     *   are entitled to.
     * @throws RevFoxException if the id is empty, or if the backend could not be
     *   reached or refused the change.
     */
    public suspend fun setCustomer(id: String): RevFoxCustomer = requireEngine().setCustomer(id)

    /**
     * Signs the current customer out, leaving RevFox running anonymously
     * again.
     *
     * Anything the previous customer was entitled to stops being reported
     * immediately, so a paywall observing [customer] locks without waiting
     * for the network. Purchases made from here on belong to a new anonymous
     * customer until you call [setCustomer] again.
     *
     * @throws RevFoxException if nobody is signed in.
     */
    public fun clearCustomer(): Unit = requireEngine().clearCustomer()

    /**
     * Sets custom attributes. Keys starting with `$` are reserved for RevFox
     * and are ignored; use the dedicated setters for those.
     */
    public fun setAttributes(attributes: Map<String, String?>) {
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
     * personalization. Can be called before [initialize].
     */
    public fun collectDeviceIdentifiers() {
        val engine = synchronized(lock) {
            engine ?: run {
                collectIdentifiersOnInitialize = true
                return
            }
        }
        engine.collectDeviceIdentifiers()
    }

    /**
     * Whether setting an install's ID in an attribution tool, such as
     * [setAdjustID] or [setAppsflyerID], also sends the advertising ID, as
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
    public fun setAdvertisingIdentifier(gaid: String?): Unit =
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
    public fun setAdjustID(adjustID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.ADJUST_ID to adjustID))
    }

    /** The AppsFlyer ID (`AppsFlyerLib.getAppsFlyerUID`). */
    public fun setAppsflyerID(appsflyerID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.APPSFLYER_ID to appsflyerID))
    }

    /** The Appstack ID. */
    public fun setAppstackID(appstackID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.APPSTACK_ID to appstackID))
    }

    /** The Facebook SDK's anonymous ID (`AppEvents.anonymousID`). */
    public fun setFBAnonymousID(fbAnonymousID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.FB_ANON_ID to fbAnonymousID))
    }

    /** The Firebase Analytics app instance ID. */
    public fun setFirebaseAppInstanceID(firebaseAppInstanceID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.FIREBASE_APP_INSTANCE_ID to firebaseAppInstanceID))
    }

    /** The Kochava device ID. */
    public fun setKochavaDeviceID(kochavaDeviceID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.KOCHAVA_DEVICE_ID to kochavaDeviceID))
    }

    /** The Singular device ID. */
    public fun setSingularDeviceID(singularDeviceID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.SINGULAR_DEVICE_ID to singularDeviceID))
    }

    /** The Tenjin analytics installation ID. */
    public fun setTenjinAnalyticsInstallationID(tenjinAnalyticsInstallationID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.TENJIN_ID to tenjinAnalyticsInstallationID))
    }

    /** The Airship channel ID. */
    public fun setAirshipChannelID(airshipChannelID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.AIRSHIP_CHANNEL_ID to airshipChannelID))
    }

    /** The Amplitude device ID. */
    public fun setAmplitudeDeviceID(amplitudeDeviceID: String?) {
        collectDeviceIdentifiersAutomatically()
        setAttributeValues(mapOf(AttributeKey.AMPLITUDE_DEVICE_ID to amplitudeDeviceID))
    }

    /** The Amplitude user ID. */
    public fun setAmplitudeUserID(amplitudeUserID: String?): Unit = setAttributeValues(mapOf(AttributeKey.AMPLITUDE_USER_ID to amplitudeUserID))

    /** The Mixpanel distinct ID. */
    public fun setMixpanelDistinctID(mixpanelDistinctID: String?): Unit = setAttributeValues(mapOf(AttributeKey.MIXPANEL_DISTINCT_ID to mixpanelDistinctID))

    /** The mParticle ID (MPID). */
    public fun setMparticleID(mparticleID: String?): Unit = setAttributeValues(mapOf(AttributeKey.MPARTICLE_ID to mparticleID))

    /** The OneSignal ID. */
    public fun setOnesignalID(onesignalID: String?): Unit = setAttributeValues(mapOf(AttributeKey.ONESIGNAL_ID to onesignalID))

    /** The OneSignal external user ID. */
    public fun setOnesignalUserID(onesignalUserID: String?): Unit = setAttributeValues(mapOf(AttributeKey.ONESIGNAL_USER_ID to onesignalUserID))

    /** The CleverTap ID. */
    public fun setCleverTapID(cleverTapID: String?): Unit = setAttributeValues(mapOf(AttributeKey.CLEVERTAP_ID to cleverTapID))

    /** The PostHog distinct ID. */
    public fun setPostHogUserID(postHogUserID: String?): Unit = setAttributeValues(mapOf(AttributeKey.POSTHOG_USER_ID to postHogUserID))

    /** The Customer.io ID. */
    public fun setCustomerioID(customerioID: String?): Unit = setAttributeValues(mapOf(AttributeKey.CUSTOMERIO_ID to customerioID))

    /** The Iterable user ID. */
    public fun setIterableUserID(iterableUserID: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_USER_ID to iterableUserID))

    /** The Iterable campaign that led to the purchase. */
    public fun setIterableCampaignID(iterableCampaignID: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_CAMPAIGN_ID to iterableCampaignID))

    /** The Iterable template that led to the purchase. */
    public fun setIterableTemplateID(iterableTemplateID: String?): Unit = setAttributeValues(mapOf(AttributeKey.ITERABLE_TEMPLATE_ID to iterableTemplateID))

    /** The Braze user alias name; set with `setBrazeAliasLabel`. */
    public fun setBrazeAliasName(brazeAliasName: String?): Unit = setAttributeValues(mapOf(AttributeKey.BRAZE_ALIAS_NAME to brazeAliasName))

    /** The Braze user alias label; set with `setBrazeAliasName`. */
    public fun setBrazeAliasLabel(brazeAliasLabel: String?): Unit = setAttributeValues(mapOf(AttributeKey.BRAZE_ALIAS_LABEL to brazeAliasLabel))

    private fun setAttributeValues(values: Map<String, String?>) {
        if (values.isEmpty()) return
        val engine = synchronized(lock) {
            engine ?: run {
                values.forEach { (key, value) -> earlyAttributes[key] = value.orEmpty() }
                return
            }
        }
        engine.setAttributeValues(values)
    }

    /**
     * Resolves a package configured on the RevFox dashboard into the products
     * Google Play can actually sell right now.
     *
     * The backend answers with the store product ids attached to the package;
     * the metadata (title, price, offers) always comes from Play, so a paywall
     * never shows a price the store disagrees with. Each product remembers the
     * package, so buying it reports that package without the app passing it
     * along.
     */
    public suspend fun fetchPackage(id: String): RevFoxPackage = requireEngine().fetchPackage(id)

    /**
     * Fetches products from Google Play. Ids the store does not know about
     * are dropped, so the result can be shorter than [ids] — order follows
     * [ids].
     *
     * A subscription id may name one base plan, `productId:basePlanId`, or the
     * whole subscription, which returns every base plan it has.
     */
    public suspend fun fetchProducts(ids: List<String>): List<RevFoxProduct> = requireEngine().fetchProducts(ids)

    /**
     * Buys a product and reports it to the backend.
     *
     * Google Play is the authority on whether a purchase happened. Once it
     * approves one, this returns [RevFoxPurchaseResult.Success] even if the
     * backend could not be reached — the customer that comes back is then
     * derived from what the device can prove, and the purchase stays
     * unacknowledged so a later launch can report it. A purchase is never
     * reported as failed because of a network problem.
     *
     * @param activity The activity Play shows its purchase sheet over.
     * @param product A product from [fetchProducts] or [fetchPackage].
     * @param offer One of the product's offers. Defaults to its
     *   [RevFoxProduct.introductoryOffer], when the customer is eligible for
     *   one.
     * @param obfuscatedAccountId Ties the purchase to your own account
     *   identifier. Defaults to the current customer id when that id is one
     *   this SDK generated, since those are UUIDs precisely so they can be used
     *   here. Must not contain personal data.
     * @throws RevFoxException when the store fails, or when the backend refuses
     *   the purchase outright.
     */
    public suspend fun purchase(
        activity: Activity,
        product: RevFoxProduct,
        offer: RevFoxOffer? = null,
        obfuscatedAccountId: String? = null,
    ): RevFoxPurchaseResult = requireEngine().purchase(activity, product, offer, obfuscatedAccountId)

    /**
     * Reports a purchase your own code obtained from Play Billing.
     *
     * This is the observer-mode entry point, for apps that keep their existing
     * purchase flow and want RevFox to verify and record the result. It never
     * acknowledges or consumes the purchase — that stays your call.
     *
     * @return The customer as the backend sees them after the purchase is
     *   recorded.
     */
    public suspend fun submitTransaction(purchase: Purchase): RevFoxCustomer =
        requireEngine().submitTransaction(purchase)

    /**
     * Re-attaches purchases the customer already owns to this install.
     *
     * Wire your "Restore Purchases" button to this: it is for someone who
     * bought on another device, or reinstalled, and whose purchases are
     * recorded against a customer id this install has never seen.
     *
     * Works in both integration modes, and never acknowledges or consumes a
     * purchase.
     *
     * @return The customer as the backend sees them once every purchase that
     *   could be linked has been. A customer with no purchases means Play
     *   reported nothing to restore, which is an answer rather than a failure.
     * @throws RevFoxException when nothing could be linked at all, or when the
     *   purchases were linked but the resulting customer could not be read
     *   back. Calling it again is safe in both cases.
     */
    public suspend fun restorePurchases(): RevFoxCustomer = requireEngine().restorePurchases()

    internal fun resetForTesting(factory: DependencyFactory, scope: CoroutineScope, ioDispatcher: CoroutineDispatcher) {
        synchronized(lock) {
            engine?.close()
            engine = null
            dependencyFactory = factory
            this.scope = scope
            this.ioDispatcher = ioDispatcher
            earlyAttributes.clear()
            collectIdentifiersOnInitialize = false
            customerState.value = null
            platformInfo = null
            advertisingIdReader = ::readGoogleAdvertisingId
            automaticDeviceIdentifierCollectionEnabled = true
        }
    }

    private fun requireEngine(): RevFoxEngine = engine ?: throw notInitialized()

    private fun alreadyInitialized() = RevFoxException(RevFoxErrorCode.ALREADY_INITIALIZED, "RevFox is already initialized.")

    private fun defaultScope(): CoroutineScope {
        // Work the SDK starts on its own must never take the host app down.
        val handler = CoroutineExceptionHandler { _, e -> log.error { "unexpected failure: $e" } }
        return CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    }
}

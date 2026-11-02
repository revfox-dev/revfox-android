package com.revfox

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.Purchase
import com.revfox.internal.Dependencies
import com.revfox.internal.DependencyFactory
import com.revfox.internal.androidDependencies
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.attributes.AttributeStore
import com.revfox.internal.attributes.readGoogleAdvertisingId
import com.revfox.internal.billing.StoreProductType
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.billing.offersFor
import com.revfox.internal.billing.toPublic
import com.revfox.internal.log
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.toPublic
import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.purchases.PurchaseContext
import com.revfox.internal.purchases.PurchaseLinker
import com.revfox.internal.purchases.PurchaseObserver
import com.revfox.internal.purchases.PurchaseRestorer
import com.revfox.internal.purchases.PurchaseSubmitter
import com.revfox.internal.purchases.toLocalTransaction
import com.revfox.internal.sha256
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.CustomerCache
import com.revfox.internal.storage.CustomerIdentityStore
import com.revfox.internal.storage.CustomerIdentityStore.Identity
import com.revfox.internal.storage.CustomerIdentityStore.Transition
import com.revfox.internal.storage.PurchaseLedger
import com.revfox.internal.storage.StorageKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * The SDK's entry point. Use [shared]:
 *
 * ```kotlin
 * RevFox.shared.initialize(context, RevFoxConfiguration(apiKey, baseUrl))
 * ```
 */
public class RevFox internal constructor(
    private val dependencyFactory: DependencyFactory,
    private val scope: CoroutineScope,
) {

    public companion object {
        @Volatile
        internal var platformInfo: RevFoxPlatformInfo? = null

        /**
         * Names the wrapper this SDK runs under. Call it before [initialize];
         * apps using RevFox directly never need it.
         */
        @JvmStatic
        public fun setPlatformInfo(info: RevFoxPlatformInfo?) {
            platformInfo = info
        }

        @JvmStatic
        public val shared: RevFox by lazy {
            // Work the SDK starts on its own must never take the host app down.
            val handler = CoroutineExceptionHandler { _, e -> log.error { "unexpected failure: $e" } }
            RevFox(androidDependencies, CoroutineScope(SupervisorJob() + Dispatchers.IO + handler))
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
    }

    private val customerState = MutableStateFlow<RevFoxCustomer?>(null)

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

        appContext = context.applicationContext
        val dependencies = dependencyFactory.create(context.applicationContext, configuration, scope)
        val components = Components(dependencies, configuration, ::currentContext, ::apply)

        synchronized(lock) {
            if (this.components != null) throw alreadyInitialized()
            this.configuration = configuration
            this.components = components
            // Values the app set before this point, as an earlier launch's
            // would have been: owned by whoever the install turns out to be.
            for ((key, value) in earlyAttributes) components.attributeStore.set(value, key, customerId = null)
            earlyAttributes.clear()
        }

        // An API key identifies an app, not a rotatable secret. A different key
        // means a different app, so nothing cached for the previous one applies.
        val hash = configuration.apiKey.sha256()
        if (dependencies.store.read(StorageKeys.API_KEY_HASH) != hash) {
            wipeCache(components)
            dependencies.store.write(StorageKeys.API_KEY_HASH, hash)
        }

        val transition = components.identityStore.resolve(configuration.customerId)
        persist(transition)

        components.customerCache.read()?.let(::emitCustomer)

        syncCustomer(transition)
        startObservingTransactions(components)
        dependencies.foreground.observe { refreshCustomer() }
        if (collectIdentifiersOnInitialize) collectDeviceIdentifiers()
    }

    public val isInitialized: Boolean
        get() = synchronized(lock) { configuration != null }

    public val currentCustomerId: String?
        get() = synchronized(lock) { identity?.id }

    public val currentCustomer: RevFoxCustomer?
        get() = customerState.value

    /**
     * The customer, now and every time it changes. Starts with the cached
     * snapshot when there is one, so a paywall can render before the network
     * answers.
     */
    public val customerUpdates: Flow<RevFoxCustomer> = customerState.filterNotNull()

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
    public suspend fun setCustomer(id: String): RevFoxCustomer {
        val components = requireComponents()

        val trimmed = id.trim()
        if (trimmed.isEmpty()) {
            throw RevFoxException(RevFoxErrorCode.INVALID_CUSTOMER_ID, "A customer id cannot be empty.")
        }

        val current = currentIdentity() ?: throw notInitialized()
        val transition = components.identityStore.identified(trimmed, from = current)

        if (transition is Transition.Unchanged) {
            currentCustomer?.let { return it }
            val customer = requestCustomer(transition)
            apply(customer)
            return customer
        }

        // Deliberately before `persist`: until the backend has taken the
        // change, staying as we are is what lets a later call carry the same
        // purchases over. Writing the new id down first would strand them.
        val customer = requestCustomer(transition)

        persist(transition)
        apply(customer)
        return carryOverPurchases(transition.identity) ?: customer
    }

    /**
     * Signs the current customer out, leaving RevFox running anonymously
     * again.
     *
     * Anything the previous customer was entitled to stops being reported
     * immediately, so a paywall observing [customerUpdates] locks without
     * waiting for the network. Purchases made from here on belong to a new
     * anonymous customer until you call [setCustomer] again.
     *
     * @throws RevFoxException if nobody is signed in.
     */
    public fun clearCustomer() {
        val components = requireComponents()
        val current = currentIdentity() ?: throw notInitialized()

        if (current.isAnonymous) {
            // Minting a second anonymous identity would orphan whatever the
            // first one bought, with nothing left pointing at it.
            throw RevFoxException(RevFoxErrorCode.ALREADY_ANONYMOUS, "There is no signed-in customer to clear.")
        }

        val transition = components.identityStore.signedOut()
        persist(transition)
        // Replaces the cached snapshot as well as feeding the update stream, so
        // nothing is left describing the customer who just signed out.
        apply(
            RevFoxCustomer(
                id = transition.identity.id,
                isAnonymous = true,
                benefits = emptyList(),
                purchases = emptyList(),
            ),
        )
    }

    //
    // Attributes describe a customer on the dashboard. RevFox reports the
    // device, app and locale on its own; everything personal comes from these
    // setters and is never collected without them.
    //
    // Values are saved straight away and sent with the next customer sync,
    // which starts immediately once RevFox is initialized. Nothing is lost
    // offline — unsent values go out on a later launch or foreground. They can
    // be set before `initialize`.
    //
    // Passing `null` clears a value. Personal values — email, name, phone
    // number and custom attributes — belong to the current customer and are
    // dropped when `clearCustomer` signs them out or `setCustomer` switches to
    // someone else. Push token, advertising and attribution values describe
    // the install and are kept.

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
        val components = synchronized(lock) { components }
        val context = appContext
        if (components == null || context == null) {
            collectIdentifiersOnInitialize = true
            return
        }
        components.dependencies.store.write(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED, "true")
        val reader = advertisingIdReader
        scope.launch {
            // The backend fills in the address the request comes from.
            val values = mutableMapOf<String, String?>(AttributeKey.IP to "true")
            reader(context)?.let { gaid -> values[AttributeKey.GAID] = gaid }
            setAttributeValues(values)
        }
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

    // The customer's or install's ID in other tools, so their integrations can
    // send purchase events to the right person. IDs of the install in
    // attribution tools (Adjust, AppsFlyer, Firebase, ...) are kept on sign-out;
    // IDs of the user in analytics and messaging tools belong to the customer.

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

    /** `null` is stored as an empty string, which is how the backend clears a value. */
    private fun setAttributeValues(values: Map<String, String?>) {
        if (values.isEmpty()) return
        val components = synchronized(lock) {
            components ?: run {
                values.forEach { (key, value) -> earlyAttributes[key] = value.orEmpty() }
                return
            }
        }
        val customerId = currentCustomerId
        values.forEach { (key, value) -> components.attributeStore.set(value.orEmpty(), key, customerId) }
        syncAttributes()
    }

    /**
     * Resolves a package configured on the RevFox dashboard into the products
     * Google Play can actually sell right now.
     *
     * The backend answers with the store product ids attached to the package;
     * the metadata (title, price, offers) always comes from Play, so a paywall
     * never shows a price the store disagrees with.
     */
    public suspend fun fetchPackage(id: String): RevFoxPackage {
        val components = requireComponents()
        val response = components.dependencies.backendClient.sendPackagesEvent(listOf(id))
        // Learning what each product unlocks here is what lets a purchase made
        // later without a reachable backend still report the right benefits.
        response.benefitsByProduct?.let(components.benefitMap::merge)

        val pkg = response.packages.orEmpty().firstOrNull { it.packageIdentifier == id }
            ?: throw RevFoxException(RevFoxErrorCode.PACKAGE_NOT_FOUND, "No package \"$id\" is configured for this app and store.")

        // Each product remembers the package it was shown in, so buying it
        // reports that package without the app passing it along.
        return RevFoxPackage(
            id = pkg.packageIdentifier,
            displayName = pkg.packageDisplayName,
            products = fetchProducts(pkg.storeIds.orEmpty()).map { it.copy(packageId = pkg.packageIdentifier) },
        )
    }

    /**
     * Fetches products from Google Play. Ids the store does not know about
     * are dropped, so the result can be shorter than [ids] — order follows
     * [ids].
     *
     * A subscription id may name one base plan, `productId:basePlanId`, or the
     * whole subscription, which returns every base plan it has.
     */
    public suspend fun fetchProducts(ids: List<String>): List<RevFoxProduct> {
        val components = requireComponents()
        if (ids.isEmpty()) return emptyList()

        val details = components.dependencies.storeClient.productDetails(ids.map { it.substringBefore(':') })
        val products = details.flatMap { it.toPublic(components.configuration.consumableProductIds) }

        return ids.flatMap { id ->
            if (':' in id) {
                products.filter { it.id == id }
            } else {
                products.filter { it.id == id || it.subscriptionGroupId == id }
            }
        }.distinctBy { it.id }
    }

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
    ): RevFoxPurchaseResult {
        val components = requireComponents()
        val context = currentContext() ?: throw notInitialized()

        if (!context.completesPurchases) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_UNAVAILABLE,
                "purchase() drives Play Billing itself, which conflicts with " +
                    "transactionFinisher = MANUAL. Run your own purchase flow and report " +
                    "the result with submitTransaction().",
            )
        }

        val store = components.dependencies.storeClient
        val playId = product.id.substringBefore(':')
        val details = store.productDetails(listOf(playId)).firstOrNull { it.productId == playId }
            ?: throw RevFoxException(
                RevFoxErrorCode.PRODUCT_NOT_FOUND,
                "Google Play does not know a product \"${product.id}\".",
                productId = product.id,
            )

        val offerToken = when (details.type) {
            StoreProductType.INAPP -> null
            StoreProductType.SUBS -> {
                val basePlanId = product.id.substringAfter(':', missingDelimiterValue = "")
                val basePlan = details.subscriptionOffers.firstOrNull { it.basePlanId == basePlanId && it.offerId == null }
                    ?: throw RevFoxException(
                        RevFoxErrorCode.PRODUCT_NOT_FOUND,
                        "Google Play does not know a base plan \"${product.id}\".",
                        productId = product.id,
                    )
                val offers = details.offersFor(basePlanId)
                val chosen = if (offer != null) {
                    offers.firstOrNull { it.offerId == offer.id }
                        ?: throw RevFoxException(
                            RevFoxErrorCode.OFFER_NOT_FOUND,
                            "The customer is not eligible for offer \"${offer.id}\" on \"${product.id}\".",
                            productId = product.id,
                            offerId = offer.id,
                        )
                } else {
                    offers.firstOrNull() ?: basePlan
                }
                chosen.offerToken
            }
        }

        // An anonymous id is generated as a bare UUID so it can travel to Play
        // here, which is what lets a purchase be matched back to this install.
        val accountId = obfuscatedAccountId ?: context.customerId.takeIf { context.isAnonymous }

        return when (val result = store.launchPurchase(activity, details, offerToken, accountId)) {
            StorePurchaseFlowResult.Cancelled -> RevFoxPurchaseResult.UserCancelled

            is StorePurchaseFlowResult.Failed -> throw RevFoxException(
                result.error.code,
                result.error.message.orEmpty(),
                cause = result.error.cause,
                httpStatus = result.error.httpStatus,
                playResponseCode = result.error.playResponseCode,
                playDebugMessage = result.error.playDebugMessage,
                productId = product.id,
            )

            is StorePurchaseFlowResult.Purchased -> {
                val purchase = result.purchases.firstOrNull { it.playProductId == playId }
                    ?: throw RevFoxException(
                        RevFoxErrorCode.PURCHASE_FAILED,
                        "Google Play finished without a purchase for \"${product.id}\".",
                        productId = product.id,
                    )
                if (purchase.isPending) {
                    // A payment that needs the customer to act. The purchase
                    // arrives later through the update listener, and is
                    // reported with its package then.
                    components.submitter.notePendingPurchase(purchase, context.customerId, product.packageId)
                    RevFoxPurchaseResult.Pending
                } else {
                    record(purchase.copy(productId = product.id), context, components, presentedPackageId = product.packageId)
                }
            }
        }
    }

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
    public suspend fun submitTransaction(purchase: Purchase): RevFoxCustomer {
        val components = requireComponents()
        val context = currentContext() ?: throw notInitialized()

        val storePurchase = StorePurchase.from(purchase)
        if (storePurchase.isPending) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_PENDING,
                "The purchase is awaiting payment. Submit it once its state is PURCHASED.",
                orderId = storePurchase.orderId,
            )
        }

        val outcome = components.submitter.submit(
            storePurchase,
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            // Deliberately never finishes here, in either mode. The caller
            // already owns this purchase's lifecycle.
            completesPurchases = false,
        )

        return when (outcome) {
            is PurchaseSubmitter.Outcome.Recorded -> outcome.customer.also(::apply)
            is PurchaseSubmitter.Outcome.Unconfirmed -> outcome.customer.also(::apply)
            is PurchaseSubmitter.Outcome.Rejected -> throw outcome.error
            is PurchaseSubmitter.Outcome.Deferred -> throw outcome.error
            PurchaseSubmitter.Outcome.AlreadyRecorded ->
                currentCustomer ?: offlineCustomer(context, components, including = storePurchase)
        }
    }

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
    public suspend fun restorePurchases(): RevFoxCustomer {
        val components = requireComponents()
        return components.restorer.restore().also(::apply)
    }

    private suspend fun record(
        purchase: StorePurchase,
        context: PurchaseContext,
        components: Components,
        presentedPackageId: String?,
    ): RevFoxPurchaseResult {
        val outcome = components.submitter.submit(
            purchase,
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            completesPurchases = context.completesPurchases,
            presentedPackageId = presentedPackageId,
        )

        return when (outcome) {
            is PurchaseSubmitter.Outcome.Recorded -> {
                apply(outcome.customer)
                RevFoxPurchaseResult.Success(outcome.purchase, outcome.customer)
            }

            is PurchaseSubmitter.Outcome.Unconfirmed -> {
                apply(outcome.customer)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context, components), outcome.customer)
            }

            // The backend looked at this purchase and refused it. Reporting
            // success would grant access the server will never agree to.
            is PurchaseSubmitter.Outcome.Rejected -> throw outcome.error

            is PurchaseSubmitter.Outcome.Deferred -> {
                val customer = offlineCustomer(context, components, including = purchase)
                apply(customer)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context, components), customer)
            }

            PurchaseSubmitter.Outcome.AlreadyRecorded -> {
                val customer = currentCustomer ?: offlineCustomer(context, components, including = purchase)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context, components), customer)
            }
        }
    }

    private fun localTransaction(purchase: StorePurchase, context: PurchaseContext, components: Components) =
        purchase.toLocalTransaction(
            customerId = context.customerId,
            environment = context.environment,
            benefits = components.benefitMap.benefits(purchase.productId),
        )

    private fun offlineCustomer(
        context: PurchaseContext,
        components: Components,
        including: StorePurchase,
    ): RevFoxCustomer = components.offlineCustomerBuilder.build(
        customerId = context.customerId,
        isAnonymous = context.isAnonymous,
        environment = context.environment,
        cached = components.customerCache.read(),
        // Only what was just bought is known to be this customer's; the Play
        // account may hold someone else's purchases as well.
        owned = emptyList(),
        including = including,
    )

    /** Everything built at [initialize]. */
    private class Components(
        val dependencies: Dependencies,
        val configuration: RevFoxConfiguration,
        context: () -> PurchaseContext?,
        onCustomer: (RevFoxCustomer) -> Unit,
    ) {
        val identityStore = CustomerIdentityStore(dependencies.store)
        val attributeStore = AttributeStore(dependencies.store)
        val customerCache = CustomerCache(dependencies.store)
        val purchaseLedger = PurchaseLedger(dependencies.store)
        val benefitMap = BenefitMap(dependencies.store)
        val offlineCustomerBuilder = OfflineCustomerBuilder(benefitMap)
        val submitter = PurchaseSubmitter(
            backendClient = dependencies.backendClient,
            ledger = purchaseLedger,
            benefitMap = benefitMap,
            store = dependencies.storeClient,
            consumableProductIds = configuration.consumableProductIds,
        )
        val observer = PurchaseObserver(
            store = dependencies.storeClient,
            submitter = submitter,
            context = context,
            onCustomer = onCustomer,
        )
        val restorer = PurchaseRestorer(
            store = dependencies.storeClient,
            linker = PurchaseLinker(dependencies.backendClient, submitter),
            backendClient = dependencies.backendClient,
            ledger = purchaseLedger,
            context = context,
        )
    }

    private val lock = Any()
    private var configuration: RevFoxConfiguration? = null
    private var components: Components? = null
    private var identity: Identity? = null
    private val earlyAttributes = linkedMapOf<String, String>()
    @Volatile private var appContext: Context? = null
    @Volatile private var collectIdentifiersOnInitialize = false

    /** Reads the Google advertising ID; replaced in tests. */
    internal var advertisingIdReader: (Context) -> String? = ::readGoogleAdvertisingId
    private var isSyncingAttributes = false
    private var attributeSyncQueued = false

    private fun requireComponents(): Components =
        synchronized(lock) { components } ?: throw notInitialized()

    private fun currentIdentity(): Identity? = synchronized(lock) { identity }

    /**
     * Snapshot of everything the purchase paths need about the current run.
     * `null` before [initialize] resolves an identity.
     */
    private fun currentContext(): PurchaseContext? = synchronized(lock) {
        val identity = identity ?: return null
        val configuration = configuration ?: return null
        val components = components ?: return null
        PurchaseContext(
            customerId = identity.id,
            isAnonymous = identity.isAnonymous,
            environment = components.dependencies.environment,
            completesPurchases = configuration.transactionFinisher == RevFoxTransactionFinisher.AUTOMATIC,
        )
    }

    private fun persist(transition: Transition) {
        val components = requireComponents()
        val identity = transition.identity
        val store = components.dependencies.store

        if (transition.discardsCachedCustomer) components.customerCache.clear()

        components.identityStore.persist(identity)
        components.attributeStore.adopt(identity.id, transition.previousId)

        // Remembered until it succeeds, so purchases an anonymous session made
        // cannot be stranded by a sign-in that happened offline.
        when (transition) {
            is Transition.Merged -> store.write(StorageKeys.CARRY_OVER_FROM, transition.previousId)
            is Transition.Replaced -> store.delete(StorageKeys.CARRY_OVER_FROM)
            is Transition.Unchanged -> Unit
        }

        synchronized(lock) {
            this.identity = identity
        }
        if (transition.discardsCachedCustomer) customerState.value = null
    }

    /**
     * Tells the backend who this install is running as, and returns the
     * customer it answers with.
     */
    private suspend fun requestCustomer(transition: Transition): RevFoxCustomer {
        val components = requireComponents()
        val identity = transition.identity
        val attributes = pendingAttributes(transition, components)
        val response = try {
            components.dependencies.backendClient.sendCustomerEvent(
                customerId = identity.id,
                environment = components.dependencies.environment,
                attributes = attributes.ifEmpty { null },
            )
        } catch (e: RevFoxException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Every failure the public API reports is a RevFoxException.
            throw networkFailure(e)
        }
        components.attributeStore.markSynced(attributes, identity.id)
        return response.toPublic(identity.isAnonymous)
    }

    /** The attributes the backend has not yet accepted for this customer. */
    private suspend fun pendingAttributes(transition: Transition, components: Components): Map<String, String> {
        val identity = transition.identity
        val optedIn = components.dependencies.store.read(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED) != null
        val collected = components.dependencies.deviceAttributes.collect()
            .filterKeys { optedIn || it !in AttributeKey.DEVICE_DETAILS } +
            (AttributeKey.ANONYMOUS to identity.isAnonymous.toString())
        return components.attributeStore.pending(collected, identity.id, transition.previousId)
    }

    /**
     * Moves what an anonymous session bought onto the customer it became, and
     * returns the customer read back afterwards — or `null` when nothing moved.
     */
    private suspend fun carryOverPurchases(identity: Identity): RevFoxCustomer? {
        val components = requireComponents()
        val store = components.dependencies.store
        val previousId = store.read(StorageKeys.CARRY_OVER_FROM) ?: return null
        val context = currentContext()?.takeIf { it.customerId == identity.id } ?: return null

        val result = try {
            components.restorer.carryOver(previousId, context)
        } catch (e: RevFoxException) {
            log.error { "could not carry purchases over from $previousId: ${e.code} ${e.message}" }
            return null
        }
        if (result.isComplete) store.delete(StorageKeys.CARRY_OVER_FROM)
        if (result.linked == 0) return null

        return try {
            requestCustomer(Transition.Unchanged(identity)).also { apply(it, identity) }
        } catch (e: RevFoxException) {
            log.error { "could not read the customer back after carrying purchases over: ${e.code}" }
            null
        }
    }

    /**
     * Sends attributes the app just set. Calls that arrive while a send is in
     * flight are folded into one more send once it lands, so a burst of
     * setters costs at most two requests.
     */
    private fun syncAttributes() {
        if (!isInitialized) return
        val starts = synchronized(lock) {
            if (isSyncingAttributes) {
                attributeSyncQueued = true
                false
            } else {
                isSyncingAttributes = true
                true
            }
        }
        if (!starts) return

        scope.launch {
            do {
                val identity = currentIdentity() ?: continue
                val transition = Transition.Unchanged(identity)
                if (pendingAttributes(transition, requireComponents()).isEmpty()) continue
                try {
                    apply(requestCustomer(transition), identity)
                } catch (e: RevFoxException) {
                    // Still pending; the next launch or foreground sends it.
                    log.warn { "attribute sync failed: ${e.code} ${e.message}" }
                }
            } while (
                synchronized(lock) {
                    if (attributeSyncQueued) {
                        attributeSyncQueued = false
                        true
                    } else {
                        isSyncingAttributes = false
                        false
                    }
                }
            )
        }
    }

    private fun syncCustomer(transition: Transition) {
        scope.launch {
            try {
                apply(requestCustomer(transition), transition.identity)
            } catch (e: RevFoxException) {
                // Offline or backend failure is not fatal — the cached snapshot
                // stays in place and the backend catches up on a later sync.
                log.error { "customer sync failed: ${e.code} ${e.message}" }
                return@launch
            }
            carryOverPurchases(transition.identity)
        }
    }

    /**
     * Re-reads the customer every time the app comes back to the foreground.
     *
     * Renewals, expiries, refunds and purchases made on another device all land
     * on the backend while this process is asleep. Without this, the snapshot
     * cached at launch is the only thing a paywall ever sees.
     */
    private fun refreshCustomer() {
        val identity = currentIdentity() ?: return
        syncCustomer(Transition.Unchanged(identity))
    }

    /**
     * Begins watching the store and replays anything an earlier run could not
     * report. Both run for the life of the process.
     */
    private fun startObservingTransactions(components: Components) {
        components.observer.start(scope)
        scope.launch { components.observer.replayUncompleted() }
    }

    private fun apply(customer: RevFoxCustomer) {
        requireComponents().customerCache.write(customer)
        emitCustomer(customer)
    }

    /**
     * Applies a customer only while it still describes who we are.
     *
     * The launch sync runs detached and can finish after [setCustomer] has
     * already moved on. Applying its answer then would put the previous
     * customer's entitlements back.
     */
    private fun apply(customer: RevFoxCustomer, identity: Identity) {
        val currentId = currentIdentity()?.id
        if (currentId != identity.id) {
            log.info { "discarding a customer for ${identity.id}; the current customer is now ${currentId ?: "none"}" }
            return
        }
        apply(customer)
    }

    private fun emitCustomer(customer: RevFoxCustomer) {
        customerState.value = customer
    }

    private fun wipeCache(components: Components) {
        val dependencies = components.dependencies
        components.customerCache.clear()
        components.purchaseLedger.clear()
        components.benefitMap.clear()
        dependencies.store.delete(StorageKeys.API_KEY_HASH)
        dependencies.store.delete(StorageKeys.CARRY_OVER_FROM)
        components.identityStore.clear()
        // Only what was sent. Values the app set — possibly before
        // `initialize`, on a first launch — still apply.
        components.attributeStore.resetSync()

        synchronized(lock) { identity = null }
        customerState.value = null
    }

    private fun notInitialized() = RevFoxException(RevFoxErrorCode.NOT_INITIALIZED, "Call RevFox.shared.initialize first.")

    private fun alreadyInitialized() = RevFoxException(RevFoxErrorCode.ALREADY_INITIALIZED, "RevFox is already initialized.")

}

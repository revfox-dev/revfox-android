package com.revfox

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.Purchase
import com.revfox.internal.DependencyFactory
import com.revfox.internal.RevFoxEngine
import com.revfox.internal.androidDependencies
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
 * Describe the customer with [attributes].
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

    public val attributes: RevFoxAttributes = RevFoxAttributes(lock) { engine }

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
            val pending = attributes.takePending()
            RevFoxEngine(
                dependencies = dependencies,
                configuration = configuration,
                scope = scope,
                ioDispatcher = ioDispatcher,
                earlyAttributes = pending.values,
                collectDeviceIdentifiers = pending.collectDeviceIdentifiers,
                customerState = customerState,
                readAdvertisingId = { advertisingIdReader(appContext) },
            ).also {
                engine = it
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
     * Resolves a package configured on the RevFox dashboard into the products
     * Google Play can actually sell right now.
     *
     * The backend answers with the store ids attached to the package; the
     * metadata (title, price, offers) always comes from Play, so a paywall
     * never shows a price the store disagrees with. A subscription lists only
     * the base plans the package names. Each product and base plan remembers
     * the package, so buying it reports that package without the app passing
     * it along.
     */
    public suspend fun fetchPackage(id: String): RevFoxPackage = requireEngine().fetchPackage(id)

    /**
     * Fetches products from Google Play, one per Play product id, in the order
     * of [ids]. Ids the store does not know about are dropped.
     *
     * A subscription id may name the whole subscription, which returns every
     * base plan, or one base plan as `productId:basePlanId`, which returns the
     * subscription with only the base plans named.
     */
    public suspend fun fetchProducts(ids: List<String>): List<RevFoxProduct> = requireEngine().fetchProducts(ids)

    /**
     * Buys a one-time product and reports it to the backend.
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
     * @param obfuscatedAccountId Ties the purchase to your own account
     *   identifier. Defaults to the current customer id when that id is one
     *   this SDK generated, since those are UUIDs precisely so they can be used
     *   here. Must not contain personal data.
     * @throws RevFoxException when the store fails, or when the backend refuses
     *   the purchase outright.
     */
    public suspend fun purchase(
        activity: Activity,
        product: RevFoxProduct.OneTime,
        obfuscatedAccountId: String? = null,
    ): RevFoxPurchaseResult = requireEngine().purchase(activity, product, obfuscatedAccountId)

    /**
     * Subscribes to a base plan and reports it to the backend. Reports the
     * same way as buying a one-time product.
     *
     * @param activity The activity Play shows its purchase sheet over.
     * @param basePlan A base plan of a product from [fetchProducts] or
     *   [fetchPackage].
     * @param offer One of [RevFoxBasePlan.offers]. Defaults to the first
     *   eligible offer Play currently lists for the base plan, or the base plan
     *   alone when there is none.
     * @param obfuscatedAccountId As for the one-time purchase.
     * @throws RevFoxException with [RevFoxErrorCode.OFFER_NOT_FOUND] when the
     *   customer is not eligible for [offer]; when the store fails; or when the
     *   backend refuses the purchase outright.
     */
    public suspend fun purchase(
        activity: Activity,
        basePlan: RevFoxBasePlan,
        offer: RevFoxOffer? = null,
        obfuscatedAccountId: String? = null,
    ): RevFoxPurchaseResult = requireEngine().purchase(activity, basePlan, offer, obfuscatedAccountId)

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
    public suspend fun syncPurchase(purchase: Purchase): RevFoxCustomer =
        requireEngine().syncPurchase(purchase)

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
            attributes.reset()
            customerState.value = null
            platformInfo = null
            advertisingIdReader = ::readGoogleAdvertisingId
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

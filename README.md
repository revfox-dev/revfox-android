# RevFox

Open-source in-app purchase and subscription infrastructure for Android.

RevFox wraps Google Play Billing, reports purchases to a RevFox backend **you** run,
and tells you what each customer is entitled to. There is no vendor in the middle: you
point the SDK at your own server with one URL, and the data stays yours.

It is headless by design — no paywall UI, no activities. You get products, entitlements
and a stream of customer updates, and you build whatever screen you want on top.

## Highlights

- **Play Billing 8, coroutines throughout** — `suspend` functions and a `StateFlow` of the customer.
- **Managed or observer mode** — let RevFox drive the purchase, or keep your own Billing code and hand it the result.
- **Works offline** — entitlements are served from cache, and unreported purchases are retried from Play's own unacknowledged-purchase list.
- **Anonymous customers** — someone can buy before they ever sign up, and their purchases follow them into the account they create.
- **Self-hosted** — `baseUrl` is part of the public configuration, not a build-time secret.

## Requirements

- Android 6.0 (API 23)+
- Kotlin 2.x
- A running [RevFox backend](https://github.com/revfox-dev/revfox) with Play service account credentials configured

## Installation

From Maven Central:

```kotlin
// build.gradle.kts
dependencies {
    implementation("dev.revfox:revfox-android:0.1.1")
}
```

Or via [JitPack](https://jitpack.io):

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven("https://jitpack.io")
    }
}

// build.gradle.kts
dependencies {
    implementation("com.github.revfox-dev:revfox-android:0.1.1")
}
```

Use one, not both: Gradle treats the two group IDs as different libraries, so an app with
both fails with duplicate classes.

## Quick start

Configure once, from `Application.onCreate`:

```kotlin
import com.revfox.RevFox
import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxLogLevel

if (BuildConfig.DEBUG) {
    RevFox.logLevel = RevFoxLogLevel.DEBUG  // log every request and response; default is INFO
}

RevFox.initialize(
    context,
    RevFoxConfiguration(
        apiKey = "your-api-key",
        baseUrl = "https://revfox.your-domain.com",
    ),
)
```

`initialize` throws a `RevFoxException` for an invalid configuration, or with
`RevFoxErrorCode.ALREADY_INITIALIZED` when called twice.

Fetch what you sell, and sell it:

```kotlin
val pkg = RevFox.fetchPackages().current ?: RevFox.fetchPackage("default")
val product = pkg.monthly as RevFoxProduct.Subscription
val basePlan = product.basePlans.first()

when (val result = RevFox.purchase(activity, basePlan, basePlan.offers.firstOrNull())) {
    is RevFoxPurchaseResult.Success -> unlock(result.customer.benefits)
    RevFoxPurchaseResult.UserCancelled -> Unit
    RevFoxPurchaseResult.Pending -> showPendingMessage()
}
```

React to what the customer is entitled to, from anywhere. `RevFox.customer` is a
`StateFlow<RevFoxCustomer?>`; it is `null` until a customer is known and starts with the cached
one after `initialize`:

```kotlin
RevFox.customer.filterNotNull().collect { customer ->
    isPro = "pro" in customer.benefits
}
```

RevFox reads the customer again each time the app returns to the foreground, so renewals,
expiries, refunds and purchases made on other devices show up without polling.

## Identity

```kotlin
// When someone signs in. Anything bought anonymously moves to them.
val customer = RevFox.setCustomer("user_123")

// When they sign out. Benefits stop being reported at once.
RevFox.clearCustomer()
```

`setCustomer` switches only once the backend has accepted it; if it throws, calling it again
later carries the same purchases over. `clearCustomer` throws `RevFoxErrorCode.ALREADY_ANONYMOUS`
when nobody is signed in. `RevFox.customerId` is the id in use, or `null` before `initialize`.

## Attributes

Device, app version, locale and Play country are reported automatically. Anything personal is
only sent when you set it; `null` clears a value. Setters can be called before `initialize`.

```kotlin
RevFox.attributes.setEmail("ada@example.com")
RevFox.attributes.setDisplayName("Ada Lovelace")
RevFox.attributes.setPushToken(fcmToken)
RevFox.attributes.set(mapOf("plan" to "team"))

RevFox.attributes.setMediaSource("Meta")
RevFox.attributes.setAdjustId(adjustId)
```

## Products, base plans and offers

`fetchPackages()` returns every package you set up in the dashboard and the current one;
`fetchPackage(id)` resolves one package; `fetchProducts(ids)` fetches Play product ids directly.
Titles, prices and offers always come from Play. A package's `monthly`, `annual` and the other
type shorthands, or `product(type)` and `product(identifier)`, return the product linked to that
type, with only its base plans.

- `RevFoxProduct.OneTime` has a `price` and `isConsumable`.
- `RevFoxProduct.Subscription` has `basePlans`.
- `RevFoxBasePlan` has `id`, `storeId` (`productId:basePlanId`), `price`, `billingPeriod`,
  `isPrepaid` and `offers`.
- `RevFoxOffer` has `id`, `tags` and `phases`; each `RevFoxPricingPhase` has `price`,
  `billingPeriod`, `cycleCount` and `recurrence`.

```kotlin
val products = RevFox.fetchProducts(listOf("pro", "lifetime"))

for (product in products) {
    when (product) {
        is RevFoxProduct.OneTime -> println("${product.title} ${product.price.formatted}")
        is RevFoxProduct.Subscription -> product.basePlans.forEach { plan ->
            println("${plan.storeId} ${plan.price.formatted}")
            plan.offers.forEach { offer -> println("  offer ${offer.id}: ${offer.phases.size} phase(s)") }
        }
    }
}
```

## Purchase

```kotlin
RevFox.purchase(activity, oneTimeProduct)
RevFox.purchase(activity, basePlan)          // applies basePlan.defaultOffer, if any
RevFox.purchase(activity, basePlan, offer)   // applies that offer
RevFox.purchase(activity, basePlan, null)    // same as omitting the offer
```

Once Play approves a purchase, `purchase` returns `Success` even if the backend could not be
reached; the purchase stays unacknowledged and the next launch reports it. A purchase is never
reported as failed because of the network. `RevFoxPurchaseResult.Pending` means the payment
completes elsewhere; the result arrives through `RevFox.customer`.
`obfuscatedAccountId` defaults to the customer id hashed (base64 of SHA-256, the value RevenueCat
also sends), which lets the backend match Play notifications to the customer. A value you pass is
sent as is and must not contain personal data. The default is left out for a plan change and for a
subscription the Google account already owns, because Play rejects a different account id there.
`isPersonalizedPrice = true` makes Play show the EU disclosure for a price personalised by
automated decision-making.

### Change plan

Pass the subscription being replaced to upgrade, downgrade or switch base plan. Without it Play
starts a second subscription and bills for both.

```kotlin
RevFox.purchase(
    activity,
    yearly,
    replacing = RevFoxSubscriptionReplacement("pro:monthly", RevFoxReplacementMode.WITH_TIME_PRORATION),
)
```

The old subscription must be owned by the device's Google account, or `purchase` throws
`OLD_SUBSCRIPTION_NOT_FOUND`. With `DEFERRED` the purchase succeeds now and the new plan takes
effect at the next renewal. A mode Play does not allow for the change throws `INVALID_PURCHASE`.

### In-app messages

RevFox shows Google Play's in-app messages, such as a declined payment the customer can fix
without leaving the app, the first time an activity resumes after `initialize`. Fixing a payment
refreshes `RevFox.customer`. Set `showInAppMessagesAutomatically = false` in the configuration
and call `RevFox.showInAppMessages(activity)` to choose the moment yourself.

## Restore

```kotlin
val customer = RevFox.restorePurchases()
```

Links the purchases Play reports for the device's Google account to the current customer. A
customer with no purchases means there was nothing to restore. Calling it again is safe. It never
acknowledges or consumes a purchase.

## How Play maps onto RevFox

- **Product ids.** A Play subscription is one `RevFoxProduct.Subscription` with a `RevFoxBasePlan`
  per base plan. A base plan's `storeId` is `productId:basePlanId`, the id the backend reports
  purchases under. `fetchProducts(listOf("pro"))` returns every base plan of `pro`;
  `fetchProducts(listOf("pro:monthly"))` returns the subscription with only that base plan.
- **Offers.** Play only lists the offers a customer is eligible for. With no offer passed,
  `purchase` applies the base plan's `defaultOffer`: the eligible offer with the longest free
  trial, then the one that costs least before the base price. With none, the base plan applies
  alone. Tag an offer `revfox-ignore` in Play Console to keep it out. Passing an offer
  the customer is not eligible for throws `RevFoxErrorCode.OFFER_NOT_FOUND`.
- **Consumables.** Play does not say which one-time products can be bought again, so list them
  in `RevFoxConfiguration.consumableProductIds`. RevFox consumes those and acknowledges
  everything else.
- **Environment.** Debuggable builds read sandbox entitlements and release builds read
  production. Set `RevFoxConfiguration.environment` for a release build that license testers
  buy through.

## Observer mode

Set `purchasesCompletedBy = PurchasesCompletedBy.MY_APP`, keep your own `BillingClient`,
and report each purchase once its state is `PURCHASED`:

```kotlin
RevFox.syncPurchase(purchase)
```

`syncPurchase` returns the updated `RevFoxCustomer`. RevFox then never acknowledges or consumes
anything; that stays your code's job. With the default `PurchasesCompletedBy.REVFOX`, RevFox
does it after the backend records the purchase.

## Errors

Every failure is a `RevFoxException`. Branch on `code`, a `RevFoxErrorCode`; `message` is for
people. `HTTP_ERROR` carries `httpStatus`, and `BACKEND_ERROR` carries `backendCode` and
`backendDetails`. Store failures carry `playResponseCode` and `playDebugMessage`, and Play's
response codes map to the codes below, which match the iOS SDK's where the stores have an
equivalent. Some failures also carry `productId`, `offerId` and `orderId`.

```kotlin
try {
    RevFox.purchase(activity, basePlan)
} catch (e: RevFoxException) {
    when (e.code) {
        RevFoxErrorCode.PRODUCT_ALREADY_PURCHASED -> restore()
        else -> showError(e.message)
    }
}
```

| Code | Meaning |
|---|---|
| `NOT_INITIALIZED` | An SDK call was made before `initialize`. |
| `ALREADY_INITIALIZED` | `initialize` was called twice. |
| `ALREADY_ANONYMOUS` | `clearCustomer` was called with nobody signed in. |
| `INVALID_API_KEY` | The API key is empty. |
| `INVALID_BASE_URL` | `baseUrl` is not a valid URL with a scheme and host. |
| `INSECURE_URL` | `baseUrl` is `http` without `allowInsecure = true`. |
| `INVALID_CUSTOMER_ID` | A customer id is empty or blank. |
| `PACKAGE_NOT_FOUND` | No such package is configured for this app and store. |
| `PRODUCT_NOT_FOUND` | Google Play does not know the product. |
| `OFFER_NOT_FOUND` | The customer is not eligible for the offer passed to `purchase`. |
| `STORE_PRODUCTS_UNAVAILABLE` | Google Play could not return the products, for a reason with no code of its own. |
| `PRODUCT_ALREADY_PURCHASED` | The customer already owns this product (`ITEM_ALREADY_OWNED`). |
| `PURCHASE_FAILED` | Google Play failed the purchase, for a reason with no code of its own. |
| `PURCHASE_NOT_ALLOWED` | Play Billing is not available on this device or Google account (`BILLING_UNAVAILABLE`). |
| `PRODUCT_UNAVAILABLE` | The product is not sold to this customer, for example in their country (`ITEM_UNAVAILABLE`). |
| `STORE_PROBLEM` | Google Play had a problem; try again later (`ERROR`, `SERVICE_UNAVAILABLE`, `SERVICE_DISCONNECTED`, `SERVICE_TIMEOUT`). |
| `FEATURE_NOT_SUPPORTED` | The device's Play Store is too old for the request. |
| `INVALID_PURCHASE` | Play refused the request as malformed, such as a replacement mode the plan does not allow; a bug, not a customer message (`DEVELOPER_ERROR`). |
| `OLD_SUBSCRIPTION_NOT_FOUND` | The subscription passed as `replacing` is not owned on this Google account. |
| `PURCHASE_IN_PROGRESS` | Another purchase is already open. |
| `PURCHASE_PENDING` | `syncPurchase` got a purchase that is not paid yet. |
| `PURCHASE_UNAVAILABLE` | `purchase` was called with `PurchasesCompletedBy.MY_APP`; use your own flow and `syncPurchase`. |
| `NETWORK_FAILURE` | The backend, or Google Play (`NETWORK_ERROR`), could not be reached. |
| `INVALID_RESPONSE` | The backend answered with something the SDK cannot read. |
| `HTTP_ERROR` | The backend answered with an error and no recognisable body; see `httpStatus`. |
| `RECEIPT_INVALID` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `RECEIPT_MALFORMED` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `RECEIPT_EXPIRED` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `TRANSACTION_NOT_FOUND` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `STORE_MISMATCH` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `PRODUCT_NOT_CONFIGURED` | Reserved backend code for a permanent purchase rejection; the backend does not send it yet. |
| `BACKEND_ERROR` | The backend sent a code this SDK version does not know; see `backendCode`. |

## Logging

```kotlin
RevFox.logLevel = RevFoxLogLevel.DEBUG  // VERBOSE, DEBUG, INFO (default), WARN, ERROR
RevFox.logHandler = RevFoxLogHandler { level, message -> Timber.tag("RevFox").d("$level $message") }
```

By default, messages go to Logcat under the `RevFox` tag. Set `logHandler = null` to restore that.

## Privacy

For Google Play's Data safety form: the SDK always sends purchase history (Financial info → Purchase
history), the customer ID (Personal info → User IDs) and app details such as app version and locale
(App info and performance → Other), to your RevFox backend over HTTPS, for app functionality. The
device model and OS version, and the IP address the app connects from, are only collected after
`RevFox.attributes.collectDeviceIdentifiers()`.

Data you hand over with setters is yours to declare:

| Setter | Data safety category |
|---|---|
| `setEmail` | Personal info → Email address |
| `setDisplayName` | Personal info → Name |
| `setPhoneNumber` | Personal info → Phone number |
| `setPushToken` | Device or other IDs |
| `setAdvertisingId` (GAID) | Device or other IDs; needs the `AD_ID` permission in your app |
| `RevFox.attributes.collectDeviceIdentifiers()` | Device or other IDs: reads the Google advertising ID when your app includes `com.google.android.gms:play-services-ads-identifier` (which adds `AD_ID`) and the user has not opted out of ad personalization |
| An attribution tool's install ID (`setAdjustId`, `setAppsflyerId`, …) | Also collects the advertising ID as above, unless `automaticDeviceIdentifierCollectionEnabled` is `false` |
| `setMediaSource`, `setCampaign`, `setAdGroup`, `setAd`, `setKeyword`, `setCreative` | App activity → Other actions |
| Integration IDs (`setAdjustId`, `setAppsflyerId`, `setAmplitudeUserId`, …) | Device or other IDs |
| `set` | whatever the custom values are |

## Documentation

The full guide, covering configuration, purchases, identity, restoring, observer mode,
attributes and errors, is at [revfox.dev/docs-android.html](https://revfox.dev/docs-android.html). The
[RevFox docs](https://revfox.dev/docs.html) cover the server, webhooks and the server API.

Questions and bug reports are welcome in [GitHub issues](https://github.com/revfox-dev/revfox-android/issues).

## License

MIT, copyright (c) 2026 The RevFox Authors, listed in [AUTHORS](AUTHORS). See [LICENSE](LICENSE).

Contributions are welcome under the MIT license; see [CONTRIBUTING.md](CONTRIBUTING.md).

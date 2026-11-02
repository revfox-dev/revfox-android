# RevFox

Open-source in-app purchase and subscription infrastructure for Android.

RevFox wraps Google Play Billing, reports purchases to a RevFox backend **you** run,
and tells you what each customer is entitled to. There is no vendor in the middle: you
point the SDK at your own server with one URL, and the data stays yours.

It is headless by design — no paywall UI, no activities. You get products, entitlements
and a stream of customer updates, and you build whatever screen you want on top.

## Highlights

- **Play Billing 8, coroutines throughout** — `suspend` functions and a `Flow` of customer updates.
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
    implementation("dev.revfox:revfox-android:0.1.0")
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
    implementation("com.github.revfox-dev:revfox-android:0.1.0")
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

RevFox.shared.initialize(
    context,
    RevFoxConfiguration(
        apiKey = "your-api-key",
        baseUrl = "https://revfox.your-domain.com",
    ),
)
```

Fetch what you sell, and sell it:

```kotlin
val products = RevFox.shared.fetchProducts(listOf("pro"))
val result = RevFox.shared.purchase(activity, products[0])
```

React to what the customer is entitled to, from anywhere:

```kotlin
RevFox.shared.customerUpdates.collect { customer ->
    isPro = "pro" in customer.benefits
}
```

And when they sign in, carry their purchases over:

```kotlin
RevFox.shared.setCustomer("user_123")
```

Describe the customer on the dashboard. Device, app version, locale and Play country are
reported automatically; anything personal is only sent when you set it:

```kotlin
RevFox.shared.setEmail("ada@example.com")
RevFox.shared.setPushToken(fcmToken)
RevFox.shared.setAttributes(mapOf("plan" to "team"))
```

## How Play maps onto RevFox

- **Product ids.** A Play subscription is sold through its base plans, so each base plan is
  its own `RevFoxProduct` with the id `productId:basePlanId` — the same id the backend
  reports purchases under. `fetchProducts(listOf("pro"))` returns every base plan of `pro`;
  `fetchProducts(listOf("pro:monthly"))` returns just that one. One-time products keep their
  plain id.
- **Offers.** Play only lists the offers a customer is eligible for. The first one on a base
  plan is its `introductoryOffer` and is applied by `purchase` unless you pass another; tag an
  offer `revfox-ignore` in Play Console to keep it out of both.
- **Consumables.** Play does not say which one-time products can be bought again, so list them
  in `RevFoxConfiguration.consumableProductIds`. RevFox consumes those and acknowledges
  everything else.
- **Environment.** Debuggable builds read sandbox entitlements and release builds read
  production. Set `RevFoxConfiguration.environment` for a release build that license testers
  buy through.

## Observer mode

Set `transactionFinisher = RevFoxTransactionFinisher.MANUAL`, keep your own `BillingClient`,
and report each purchase once its state is `PURCHASED`:

```kotlin
RevFox.shared.submitTransaction(purchase)
```

RevFox then never acknowledges or consumes anything; that stays your code's job.

## Privacy

For Google Play's Data safety form: the SDK always sends purchase history (Financial info → Purchase
history), the customer ID (Personal info → User IDs) and app details such as app version and locale
(App info and performance → Other), to your RevFox backend over HTTPS, for app functionality. The
device model and OS version, and the IP address the app connects from, are only collected after
`collectDeviceIdentifiers()`.

Data you hand over with setters is yours to declare:

| Setter | Data safety category |
|---|---|
| `setEmail` | Personal info → Email address |
| `setDisplayName` | Personal info → Name |
| `setPhoneNumber` | Personal info → Phone number |
| `setPushToken` | Device or other IDs |
| `setAdvertisingIdentifier` (GAID) | Device or other IDs; needs the `AD_ID` permission in your app |
| `collectDeviceIdentifiers()` | Device or other IDs: reads the Google advertising ID when your app includes `com.google.android.gms:play-services-ads-identifier` (which adds `AD_ID`) and the user has not opted out of ad personalization |
| An attribution tool's install ID (`setAdjustID`, `setAppsflyerID`, …) | Also collects the advertising ID as above, unless `automaticDeviceIdentifierCollectionEnabled` is `false` |
| `setMediaSource`, `setCampaign`, `setAdGroup`, `setAd`, `setKeyword`, `setCreative` | App activity → Other actions |
| Integration IDs (`setAdjustID`, `setAppsflyerID`, `setAmplitudeUserID`, …) | Device or other IDs |
| `setAttributes` | whatever the custom values are |

## Documentation

The full guide, covering configuration, purchases, identity, restoring, observer mode,
attributes and errors, is at [revfox.dev/docs-android.html](https://revfox.dev/docs-android.html). The
[RevFox docs](https://revfox.dev/docs.html) cover the server, webhooks and the server API.

Questions and bug reports are welcome in [GitHub issues](https://github.com/revfox-dev/revfox-android/issues).

## License

MIT, copyright (c) 2026 The RevFox Authors, listed in [AUTHORS](AUTHORS). See [LICENSE](LICENSE).

Contributions are welcome under the MIT license; see [CONTRIBUTING.md](CONTRIBUTING.md).

# RevFox Example

A Jetpack Compose harness for exercising the SDK against a RevFox backend. It depends on
the `:revfox` module directly, so any local SDK change is picked up on the next build. It
mirrors the iOS example screen for screen.

## Run the app

Open the repository root in Android Studio and run the **sample** configuration, or:

```bash
./gradlew :sample:installDebug
```

Pick a log level, fill in the base URL, API key and (optionally) a customer ID, then tap
**Initialize**. The Status and Customer sections show what the SDK resolved and what the
backend returned. `initialize` runs once per process, so use **Reset local state** and
relaunch the app to replay a first launch.

The fields can be prefilled from `~/.gradle/gradle.properties`:

```properties
revfox.apiKey=your-api-key
revfox.baseUrl=http://10.0.2.2:8081
```

`10.0.2.2` is the development machine as seen from the emulator; on a phone use the
machine's LAN address. Plain http is allowed by the manifest, and the sample passes
`allowInsecure = true`.

## Products

Google Play only returns products to the app that owns them. To fetch and buy your own
products, build the sample as your Play Console app:

```properties
revfox.applicationId=com.your.app
# Only if Play complains about the version: one at or above what you uploaded.
revfox.versionCode=42
```

Your app needs a build on a testing track, and the Google account on the device must be a
license tester. Until then, **Fetch package** loads zero products.

Play also refuses purchases from a debug-signed build (`responseCode 5: Please ensure the
app is signed correctly`). Sign the sample with your upload key instead:

```properties
revfox.signing.storeFile=/path/to/upload-keystore.jks
revfox.signing.storePassword=…
revfox.signing.keyAlias=upload
revfox.signing.keyPassword=…
```

Uninstall the previous build first: Android will not update an app with one signed by a
different key.

## Driving it from the command line

Intent extras let the flows be replayed without tapping:

| Extra | Effect |
| --- | --- |
| `REVFOX_BASE_URL` | Overrides the base URL field |
| `REVFOX_API_KEY` | Overrides the API key field |
| `REVFOX_CUSTOMER_ID` | Initializes as this customer instead of anonymously |
| `REVFOX_PACKAGE_ID` | Overrides the package identifier field |
| `REVFOX_LOG_LEVEL` | `VERBOSE`, `DEBUG`, `INFO`, `WARN` or `ERROR` |
| `REVFOX_RESET` | Clears stored SDK state before initializing |
| `REVFOX_AUTO_INITIALIZE` | Initializes on launch |
| `REVFOX_AUTO_FETCH_PACKAGE` | Fetches the package after initializing |
| `REVFOX_AUTO_PURCHASE` | Buys this product id from the fetched package |

```bash
adb shell am start -n com.revfox.sample/.MainActivity \
  -e REVFOX_API_KEY your-api-key \
  -e REVFOX_RESET 1 -e REVFOX_AUTO_INITIALIZE 1 -e REVFOX_AUTO_FETCH_PACKAGE 1
```

Harness events are logged under the `RevFoxExample` tag, and SDK requests, raw response
bodies and failures under `RevFox`:

```bash
adb logcat -s RevFoxExample RevFox
```

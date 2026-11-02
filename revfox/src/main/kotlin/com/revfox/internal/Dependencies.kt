package com.revfox.internal

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxEnvironment
import com.revfox.internal.attributes.AndroidDeviceAttributes
import com.revfox.internal.attributes.DeviceAttributes
import com.revfox.internal.billing.PlayStoreClient
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.networking.BackendClient
import com.revfox.internal.networking.HttpBackendClient
import com.revfox.internal.storage.BenefitMapStore
import com.revfox.internal.storage.CustomerCache
import com.revfox.internal.storage.KeyValueStore
import com.revfox.internal.storage.PreferencesBenefitMapStore
import com.revfox.internal.storage.PreferencesCustomerCache
import com.revfox.internal.storage.PreferencesTransactionLedger
import com.revfox.internal.storage.SharedPreferencesStore
import com.revfox.internal.storage.TransactionLedger
import kotlinx.coroutines.CoroutineScope

/**
 * Everything `RevFox` talks to outside its own process state. Built once, at
 * `initialize`, because most of it needs a `Context`; tests build their own.
 */
internal class Dependencies(
    val store: KeyValueStore,
    val backendClient: BackendClient,
    val storeClient: StoreClient,
    val deviceAttributes: DeviceAttributes,
    val environment: RevFoxEnvironment,
    val foreground: ForegroundSignal,
    val customerCache: CustomerCache = PreferencesCustomerCache(store),
    val transactionLedger: TransactionLedger = PreferencesTransactionLedger(store),
    val benefitMap: BenefitMapStore = PreferencesBenefitMapStore(store),
)

internal fun interface DependencyFactory {
    fun create(context: Context, configuration: RevFoxConfiguration, scope: CoroutineScope): Dependencies
}

internal val androidDependencies = DependencyFactory { context, configuration, scope ->
    val storeClient = PlayStoreClient(context, scope)
    Dependencies(
        store = SharedPreferencesStore(context),
        backendClient = HttpBackendClient(configuration),
        storeClient = storeClient,
        deviceAttributes = AndroidDeviceAttributes(context, storeClient::countryCode),
        environment = configuration.environment ?: defaultEnvironment(context),
        foreground = ProcessForegroundSignal(),
    )
}

/**
 * A debuggable build is one being developed, whose purchases are made by
 * license testers and land in sandbox. Anything else reads production.
 */
private fun defaultEnvironment(context: Context): RevFoxEnvironment =
    if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
        RevFoxEnvironment.SANDBOX
    } else {
        RevFoxEnvironment.PRODUCTION
    }

/** Calls back every time the app returns to the foreground. */
internal fun interface ForegroundSignal {
    fun observe(onForeground: () -> Unit)
}

internal class ProcessForegroundSignal : ForegroundSignal {
    override fun observe(onForeground: () -> Unit) {
        Handler(Looper.getMainLooper()).post {
            var registered = false
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    // Adding an observer replays the current state at once. That
                    // is the launch itself, which already syncs on its own.
                    if (registered) onForeground()
                }
            })
            registered = true
        }
    }
}

package com.revfox.internal

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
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
import com.revfox.internal.storage.KeyValueStore
import com.revfox.internal.storage.SharedPreferencesStore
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
    val activities: ActivitySignal,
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
        activities = ApplicationActivitySignal(context.applicationContext as? Application),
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

/** Calls back once, with the first activity to resume from now on. */
internal fun interface ActivitySignal {
    fun nextResumed(onResumed: (Activity) -> Unit)
}

internal class ApplicationActivitySignal(private val application: Application?) : ActivitySignal {
    override fun nextResumed(onResumed: (Activity) -> Unit) {
        val application = application ?: return
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                application.unregisterActivityLifecycleCallbacks(this)
                onResumed(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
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

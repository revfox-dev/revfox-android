package com.revfox.sample

import android.app.Activity
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.revfox.RevFoxBasePlan
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxLogLevel
import com.revfox.RevFoxOffer
import com.revfox.RevFoxPeriod
import com.revfox.RevFoxProduct
import kotlinx.coroutines.launch
import java.text.DateFormat

/**
 * A harness for exercising the SDK against a RevFox backend. Mirrors the iOS
 * example screen for screen.
 */
class MainActivity : ComponentActivity() {

    private val model: ExampleViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                ExampleScreen(model)
            }
        }

        if (savedInstanceState == null) runLaunchActions()
    }

    /**
     * Lets the harness be driven from `adb shell am start -e KEY value`, so the
     * flows can be exercised without tapping through the UI. See the README.
     */
    private fun runLaunchActions() {
        val launch = LaunchOptions(intent?.extras)
        launch["REVFOX_BASE_URL"]?.let { model.baseUrl = it }
        launch["REVFOX_API_KEY"]?.let { model.apiKey = it }
        launch["REVFOX_CUSTOMER_ID"]?.let { model.customerId = it }
        launch["REVFOX_PACKAGE_ID"]?.let { model.packageId = it }
        launch["REVFOX_LOG_LEVEL"]?.let { name ->
            RevFoxLogLevel.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?.let(model::changeLogLevel)
        }

        lifecycleScope.launch {
            if (launch["REVFOX_RESET"] != null) model.resetLocalState()
            if (launch["REVFOX_AUTO_INITIALIZE"] != null) model.initialize()
            if (launch["REVFOX_AUTO_FETCH_PACKAGE"] != null) model.fetchPackage()
            launch["REVFOX_AUTO_PURCHASE"]?.let { storeId ->
                val products = model.revFoxPackage?.products.orEmpty()
                val oneTime = products.filterIsInstance<RevFoxProduct.OneTime>().firstOrNull { it.id == storeId }
                val basePlan = products.filterIsInstance<RevFoxProduct.Subscription>()
                    .flatMap { it.basePlans }
                    .firstOrNull { it.storeId == storeId }
                when {
                    oneTime != null -> model.purchase(this@MainActivity, oneTime)
                    basePlan != null -> model.purchase(this@MainActivity, basePlan)
                    else -> Log.w(TAG, "auto purchase: no product or base plan $storeId in the loaded package")
                }
            }
        }
    }
}

private class LaunchOptions(private val extras: Bundle?) {
    /** Any extra, of any type, as text. Empty counts as unset. */
    @Suppress("DEPRECATION")
    operator fun get(key: String): String? =
        extras?.get(key)?.toString()?.takeIf { it.isNotEmpty() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExampleScreen(model: ExampleViewModel) {
    Scaffold(topBar = { TopAppBar(title = { Text("RevFox Example") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            configuration(model)
            actions(model)
            status(model)
            packageSection(model)
            products(model)
            restore(model)
            customer(model)
        }
    }
}

private fun LazyListScope.configuration(model: ExampleViewModel) = item {
    Section("Configuration") {
        Picker("Log level", RevFoxLogLevel.entries, model.logLevel, { it.name }, model::changeLogLevel)
        Picker(
            "Environment",
            listOf(null) + RevFoxEnvironment.entries,
            model.environment,
            { it?.name ?: "AUTO (from build type)" },
        ) { model.environment = it }
        Field("Base URL", model.baseUrl, KeyboardType.Uri) { model.baseUrl = it }
        Field("API key", model.apiKey) { model.apiKey = it }
        Field("Customer ID", model.customerId, placeholder = "anonymous") { model.customerId = it }
    }
}

private fun LazyListScope.actions(model: ExampleViewModel) = item {
    Section(
        footer = "Reset clears the stored anonymous ID, API key hash and cached customer. " +
            "Relaunch the app afterwards — initialize only runs once per process.",
    ) {
        Button(onClick = model::initialize, modifier = Modifier.fillMaxWidth()) { Text("Initialize") }
        OutlinedButton(
            onClick = model::resetLocalState,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text("Reset local state") }
    }
}

private fun LazyListScope.status(model: ExampleViewModel) = item {
    Section("Status") {
        Mono(model.status)
        Labeled("isInitialized", model.isInitialized.toString())
        Labeled("currentCustomerId", model.currentCustomerId ?: "—")
    }
}

private fun LazyListScope.packageSection(model: ExampleViewModel) = item {
    val scope = rememberCoroutineScope()
    Section("Package") {
        Field("Identifier", model.packageId, placeholder = "pro") { model.packageId = it }
        Button(onClick = { scope.launch { model.fetchPackage() } }, modifier = Modifier.fillMaxWidth()) {
            Text("Fetch package")
        }
        Mono(model.packageStatus)
    }
}

private fun LazyListScope.products(model: ExampleViewModel) {
    val pkg = model.revFoxPackage ?: return
    item { Header("Products in ${pkg.displayName ?: pkg.id}") }
    items(pkg.products, key = { it.id }) { product -> ProductRow(model, product) }
    item {
        Section("Purchase") { Mono(model.purchaseStatus) }
    }
}

@Composable
private fun ProductRow(model: ExampleViewModel, product: RevFoxProduct) {
    val scope = rememberCoroutineScope()
    val activity = LocalContext.current as Activity
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(product.title, fontWeight = FontWeight.Bold)
            Caption(product.id)
            if (product.description.isNotEmpty()) Caption(product.description)
            when (product) {
                is RevFoxProduct.OneTime -> Button(
                    onClick = { scope.launch { model.purchase(activity, product) } },
                    enabled = model.purchasingProductId == null,
                ) { Text("Buy ${product.price.formatted}") }
                is RevFoxProduct.Subscription -> product.basePlans.forEach { basePlan ->
                    BasePlanRow(model, basePlan)
                }
            }
        }
    }
}

@Composable
private fun BasePlanRow(model: ExampleViewModel, basePlan: RevFoxBasePlan) {
    val scope = rememberCoroutineScope()
    val activity = LocalContext.current as Activity
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text(basePlan.id, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text("${basePlan.price.formatted} / ${basePlan.billingPeriod.describe()}")
        }
        Caption(basePlan.storeId + if (basePlan.isPrepaid) " · prepaid" else "")
        Button(
            onClick = { scope.launch { model.purchase(activity, basePlan) } },
            enabled = model.purchasingProductId == null,
        ) {
            val first = basePlan.offers.firstOrNull()
            Text(if (first == null) "Buy ${basePlan.price.formatted}" else "Buy (first eligible offer: ${first.id})")
        }
        basePlan.offers.forEach { offer ->
            Caption("offer ${offer.id}${offer.tags.takeIf { it.isNotEmpty() }?.joinToString(prefix = " [", postfix = "]").orEmpty()}")
            Caption(offer.describe())
            Button(
                onClick = { scope.launch { model.purchase(activity, basePlan, offer) } },
                enabled = model.purchasingProductId == null,
            ) { Text("Buy with ${offer.id}") }
        }
    }
}

private fun RevFoxPeriod.describe() = "$count ${unit.name.lowercase()}"

private fun RevFoxOffer.describe() = phases.joinToString(" → ") { phase ->
    "${phase.price.formatted} per ${phase.billingPeriod.describe()} · ${phase.recurrence.name.lowercase()}" +
        if (phase.cycleCount > 0) " ×${phase.cycleCount}" else ""
}

private fun LazyListScope.restore(model: ExampleViewModel) = item {
    Section("Restore") {
        Button(onClick = model::restore, modifier = Modifier.fillMaxWidth()) { Text("Restore purchases") }
        Mono(model.restoreStatus)
    }
}

private fun LazyListScope.customer(model: ExampleViewModel) {
    val customer = model.customer ?: return
    item {
        Section("Customer") {
            Labeled("id", customer.id)
            Labeled("isAnonymous", customer.isAnonymous.toString())
            Labeled("benefits", customer.benefits.orDash())
        }
    }
    item { Header("Purchases (${customer.purchases.size})") }
    items(customer.purchases, key = { it.id }) { purchase ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(purchase.productId, fontWeight = FontWeight.Bold)
                Caption("${purchase.store} · active: ${purchase.isActive} · renews: ${purchase.willRenew}")
                Caption("expires: ${purchase.expiresAtMillis?.let { DateFormat.getDateTimeInstance().format(it) } ?: "never"}")
            }
        }
    }
}

// region Form pieces

@Composable
private fun Section(
    title: String? = null,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        title?.let { Header(it) }
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
        footer?.let { Caption(it) }
    }
}

@Composable
private fun Header(text: String) =
    Text(text.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)

@Composable
private fun Caption(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Mono(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)

@Composable
private fun Labeled(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label)
        Spacer(Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    keyboardType: KeyboardType = KeyboardType.Ascii,
    placeholder: String? = null,
    onChange: (String) -> Unit,
) = OutlinedTextField(
    value = value,
    onValueChange = onChange,
    label = { Text(label) },
    placeholder = placeholder?.let { { Text(it) } },
    singleLine = true,
    keyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
        keyboardType = keyboardType,
    ),
    modifier = Modifier.fillMaxWidth(),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Picker(
    label: String,
    options: List<T>,
    selected: T,
    describe: (T) -> String,
    onChange: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = describe(selected),
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(describe(option)) },
                    onClick = {
                        onChange(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

// endregion

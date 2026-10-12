package com.revfox.internal.storage

import com.revfox.internal.storageJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Maps store product ids to the benefits they grant.
 *
 * The backend decides what a product unlocks, so the device can only ever hold
 * a copy. That copy is what lets a purchase made while the backend is
 * unreachable still report the right benefits instead of looking unentitled
 * until the next successful sync.
 *
 * Two things fill it: the `benefits_by_product` map on a `PACKAGES` response,
 * and every purchase the backend confirms. The second source means the map
 * still works before the first source ships — it just cannot describe a
 * product the customer has never successfully bought.
 */
internal interface BenefitMapStore {
    fun benefits(productId: String): List<String>
    fun merge(benefitsByProduct: Map<String, List<String>>)
    fun clear()
}

internal class PreferencesBenefitMapStore(private val store: KeyValueStore) : BenefitMapStore {
    private val lock = Any()
    private var benefitsByProduct: Map<String, List<String>> = load()

    /**
     * The backend keys subscriptions as `productId:basePlanId`, while a Play
     * purchase only names the product. A bare id therefore falls back to any
     * of its base plans — they almost always unlock the same thing, and
     * claiming nothing is the worse answer.
     */
    override fun benefits(productId: String): List<String> = synchronized(lock) {
        benefitsByProduct[productId]?.let { return it }
        if (':' in productId) return emptyList()
        benefitsByProduct.entries
            .firstOrNull { (key, benefits) -> key.startsWith("$productId:") && benefits.isNotEmpty() }
            ?.value
            .orEmpty()
    }

    override fun merge(benefitsByProduct: Map<String, List<String>>) {
        if (benefitsByProduct.isEmpty()) return
        synchronized(lock) {
            val merged = this.benefitsByProduct.toMutableMap()
            for ((productId, benefits) in benefitsByProduct) {
                // An empty list is absence of knowledge, not a statement that
                // the product grants nothing — a confirmed purchase of a
                // product whose benefits we already know must not erase them.
                if (benefits.isEmpty() && productId in merged) continue
                merged[productId] = benefits
            }
            if (merged == this.benefitsByProduct) return
            this.benefitsByProduct = merged
            store.write(StorageKeys.BENEFITS_BY_PRODUCT, storageJson.encodeToString(SERIALIZER, merged))
        }
    }

    override fun clear() = synchronized(lock) {
        benefitsByProduct = emptyMap()
        store.delete(StorageKeys.BENEFITS_BY_PRODUCT)
    }

    private fun load(): Map<String, List<String>> {
        val json = store.read(StorageKeys.BENEFITS_BY_PRODUCT) ?: return emptyMap()
        return runCatching { storageJson.decodeFromString(SERIALIZER, json) }.getOrDefault(emptyMap())
    }

    private companion object {
        val SERIALIZER = MapSerializer(String.serializer(), ListSerializer(String.serializer()))
    }
}

package com.revfox

import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.revfox.internal.billing.playException
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayErrorMappingTest {

    @Suppress("DEPRECATION")
    @Test fun eachPlayResponseHasItsOwnCode() {
        val expected = mapOf(
            BillingResponseCode.BILLING_UNAVAILABLE to RevFoxErrorCode.PURCHASE_NOT_ALLOWED,
            BillingResponseCode.ITEM_UNAVAILABLE to RevFoxErrorCode.PRODUCT_UNAVAILABLE,
            BillingResponseCode.NETWORK_ERROR to RevFoxErrorCode.NETWORK_FAILURE,
            BillingResponseCode.SERVICE_UNAVAILABLE to RevFoxErrorCode.STORE_PROBLEM,
            BillingResponseCode.SERVICE_DISCONNECTED to RevFoxErrorCode.STORE_PROBLEM,
            BillingResponseCode.SERVICE_TIMEOUT to RevFoxErrorCode.STORE_PROBLEM,
            BillingResponseCode.ERROR to RevFoxErrorCode.STORE_PROBLEM,
            BillingResponseCode.FEATURE_NOT_SUPPORTED to RevFoxErrorCode.FEATURE_NOT_SUPPORTED,
            BillingResponseCode.DEVELOPER_ERROR to RevFoxErrorCode.INVALID_PURCHASE,
            BillingResponseCode.ITEM_ALREADY_OWNED to RevFoxErrorCode.PRODUCT_ALREADY_PURCHASED,
        )
        for ((response, code) in expected) {
            val error = playException(response, "debug", RevFoxErrorCode.PURCHASE_FAILED, "failed")
            assertEquals("response $response", code, error.code)
            assertEquals(response, error.playResponseCode)
            assertEquals("debug", error.playDebugMessage)
        }
    }

    @Test fun anythingElseKeepsTheOperationsOwnCode() {
        val error = playException(BillingResponseCode.ITEM_NOT_OWNED, null, RevFoxErrorCode.STORE_PRODUCTS_UNAVAILABLE, "no products")
        assertEquals(RevFoxErrorCode.STORE_PRODUCTS_UNAVAILABLE, error.code)
        assertEquals("no products", error.message)
    }

    @Test fun codesMatchTheIosWireNames() {
        assertEquals(
            listOf("purchase_not_allowed", "product_unavailable", "store_problem", "network_failure"),
            listOf(
                RevFoxErrorCode.PURCHASE_NOT_ALLOWED,
                RevFoxErrorCode.PRODUCT_UNAVAILABLE,
                RevFoxErrorCode.STORE_PROBLEM,
                RevFoxErrorCode.NETWORK_FAILURE,
            ).map { it.wireName },
        )
    }
}

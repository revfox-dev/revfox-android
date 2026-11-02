package com.revfox

import com.revfox.internal.networking.HttpBackendClient
import com.revfox.internal.networking.httpStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class HttpBackendClientTest {
    private val server = MockWebServer()
    private lateinit var client: HttpBackendClient

    @Before fun setUp() {
        server.start()
        client = HttpBackendClient(
            RevFoxConfiguration(
                apiKey = "key",
                baseUrl = server.url("/api/").toString(),
                allowInsecure = true,
            ),
        )
    }

    @After fun tearDown() = server.shutdown()

    @Test fun customerEventShape() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"event_type":"CUSTOMER","customer_id":"alice","purchases":[{"id":"1","store":"PLAY_STORE","product_id":"pro:monthly","benefits":["pro"],"is_active":true,"will_renew":true,"in_grace_period":false,"ownership":"PURCHASED","purchased_at_ms":5,"renewed_at_ms":null,"expires_at_ms":10,"unsubscribed_at_ms":null,"billing_issue_detected_at_ms":null}]}"""))

        val response = client.sendCustomerEvent("alice", RevFoxEnvironment.SANDBOX, mapOf("\$email" to "a@b.c"))

        val request = server.takeRequest()
        assertEquals("/api/sdk-events", request.path)
        assertEquals("Bearer key", request.getHeader("Authorization"))
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("CUSTOMER", body["event_type"]!!.jsonPrimitive.content)
        assertEquals("SANDBOX", body["environment"]!!.jsonPrimitive.content)
        assertFalse("previous_customer_id" in body)
        assertFalse("country" in body)
        assertEquals(10L, response.purchases!!.single().expiresAtMs)
    }

    @Test fun purchaseEventSendsThePlayToken() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"event_type":"PURCHASE","customer_id":"alice","transaction":{"id":"GPA.1","original_transaction_id":"GPA.1","customer_id":"alice","environment":"PRODUCTION","store":"PLAY_STORE","product_id":"pro:monthly","product_display_name":null,"purchased_at_ms":1,"expires_at_ms":2,"price":9.99,"price_in_purchased_currency":9.99,"amount_paid":9.99,"currency":"USD","type":"INITIAL_PURCHASE","commission_percentage":0.15,"tax_percentage":0}}"""))

        val response = client.sendPurchaseEvent("alice", "play-token")

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("PURCHASE", body["event_type"]!!.jsonPrimitive.content)
        assertEquals("play_store", body["store"]!!.jsonPrimitive.content)
        assertEquals("play-token", body["receipt"]!!.jsonPrimitive.content)
        assertEquals("GPA.1", response.transaction.id)
        assertNull(response.benefits)
    }

    @Test fun purchaseEventSendsThePresentedPackage() = runTest {
        server.enqueue(MockResponse().setBody("""{"success":true,"event_type":"PURCHASE","customer_id":"alice","transaction":{"id":"GPA.1","original_transaction_id":"GPA.1","customer_id":"alice","environment":"PRODUCTION","store":"PLAY_STORE","product_id":"pro:monthly","product_display_name":null,"purchased_at_ms":1,"expires_at_ms":2,"price":9.99,"price_in_purchased_currency":9.99,"amount_paid":9.99,"currency":"USD","type":"INITIAL_PURCHASE","commission_percentage":0.15,"tax_percentage":0}}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"event_type":"PURCHASE","customer_id":"alice","transaction":{"id":"GPA.1","original_transaction_id":"GPA.1","customer_id":"alice","environment":"PRODUCTION","store":"PLAY_STORE","product_id":"pro:monthly","product_display_name":null,"purchased_at_ms":1,"expires_at_ms":2,"price":9.99,"price_in_purchased_currency":9.99,"amount_paid":9.99,"currency":"USD","type":"INITIAL_PURCHASE","commission_percentage":0.15,"tax_percentage":0}}"""))

        client.sendPurchaseEvent("alice", "play-token", productId = "coins_100", presentedPackageId = "premium")
        client.sendPurchaseEvent("alice", "play-token")

        val withPackage = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val without = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("premium", withPackage["presented_package_id"]!!.jsonPrimitive.content)
        assertEquals("coins_100", withPackage["product_id"]!!.jsonPrimitive.content)
        assertFalse("presented_package_id" in without)
    }

    @Test fun errorsKeepTheirStatus() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("transaction not found\n"))
        try {
            client.sendTransferEvent("alice", "t")
            fail()
        } catch (e: RevFoxError) {
            assertEquals(400, e.httpStatus)
            assertEquals("transaction not found", e.message)
        }
    }

    @Test fun unreachableBackendIsANetworkFailure() = runTest {
        server.shutdown()
        try {
            client.sendPackagesEvent(listOf("default"))
            fail()
        } catch (e: RevFoxError) {
            assertEquals("network_failure", e.code)
            assertNull(e.httpStatus)
        }
    }
}

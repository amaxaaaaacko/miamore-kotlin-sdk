package com.miamore.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaywallResponseTest {

    @Test
    fun `decodes a full paywall response with an experiment assignment`() {
        val raw = """
            {
              "app_bundle_id": "com.example.app",
              "customer_user_id": "user-123",
              "placement": "main",
              "assignment": {
                "experiment_id": "exp_1",
                "variant_id": "control",
                "bucket": 42
              },
              "paywall": {
                "paywall_id": "main_paywall_v1",
                "name": "Main paywall",
                "products": [
                  { "product_id": "com.example.pro.yearly", "sort": 1, "offer_token": "abc123offer" },
                  { "product_id": "com.example.pro.monthly", "sort": 2 }
                ]
              }
            }
        """.trimIndent()

        val response = MiaMoreHttp.json.decodeFromString(PaywallResponse.serializer(), raw)

        assertEquals("com.example.app", response.appBundleId)
        assertEquals("user-123", response.customerUserId)
        assertEquals("main", response.placement)
        assertEquals("exp_1", response.assignment?.experimentId)
        assertEquals("control", response.assignment?.variantId)
        assertEquals(42, response.assignment?.bucket)

        assertEquals("main_paywall_v1", response.paywall.paywallId)
        assertEquals(2, response.paywall.products.size)
        assertEquals("com.example.pro.yearly", response.paywall.products[0].productId)
        assertEquals(1, response.paywall.products[0].sort)
        assertEquals("abc123offer", response.paywall.products[0].offerToken)

        // offer_token is a new backend field: a response that doesn't include it yet should still
        // decode successfully, with the field left null.
        assertEquals("com.example.pro.monthly", response.paywall.products[1].productId)
        assertNull(response.paywall.products[1].offerToken)
    }

    @Test
    fun `decodes a paywall response with no assignment (no active experiment)`() {
        val raw = """
            {
              "app_bundle_id": "com.example.app",
              "customer_user_id": "user-123",
              "placement": "main",
              "assignment": null,
              "paywall": {
                "paywall_id": "main_paywall_v1",
                "name": "Main paywall",
                "products": []
              }
            }
        """.trimIndent()

        val response = MiaMoreHttp.json.decodeFromString(PaywallResponse.serializer(), raw)

        assertNull(response.assignment)
        assertEquals(0, response.paywall.products.size)
    }
}

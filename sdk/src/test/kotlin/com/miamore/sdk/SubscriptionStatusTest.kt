package com.miamore.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class SubscriptionStatusTest {

    @Test
    fun `decodes an active app store subscription with commitment details`() {
        val raw = """
            {
              "is_active": true,
              "expires_at": "2026-01-01T00:00:00.000Z",
              "environment": "PROD",
              "original_transaction_id": "1000000123456789",
              "source": "app_store",
              "current_subscription_status": "active",
              "product_id": "com.example.pro.yearly",
              "billing_plan_type": "monthly",
              "commitment": {
                "expiration_date": "2026-06-01T00:00:00Z",
                "billing_period_number": 3,
                "total_billing_periods": 12,
                "total_price": "99.99",
                "auto_renew_status": "true"
              },
              "updated_at": "2025-09-01T12:30:00.500Z"
            }
        """.trimIndent()

        val status = MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), raw)

        assertTrue(status.isActive)
        assertEquals(Instant.parse("2026-01-01T00:00:00.000Z"), status.expiresAt)
        assertEquals(Environment.PROD, status.environment)
        assertEquals("1000000123456789", status.originalTransactionId)
        assertEquals(SubscriptionSource.APP_STORE, status.source)
        assertNull(status.provider)
        assertEquals("monthly", status.billingPlanType)
        assertEquals(3, status.commitment?.billingPeriodNumber)
        assertEquals(12, status.commitment?.totalBillingPeriods)
        // Fractional-seconds-less ISO instant should decode identically to one with fractional seconds.
        assertEquals(Instant.parse("2026-06-01T00:00:00Z"), status.commitment?.expirationDate)
    }

    @Test
    fun `decodes a web subscription and lower-cases a shouty provider value`() {
        val raw = """
            {
              "is_active": true,
              "expires_at": "2026-03-15T00:00:00Z",
              "environment": "PROD",
              "original_transaction_id": "",
              "source": "web",
              "provider": "STRIPE",
              "provider_account_id": "acct_123",
              "provider_subscription_id": "sub_456",
              "product_id": "pro_yearly",
              "price_id": "price_123",
              "entitlement_id": "ent_1",
              "trial_type": "free_trial"
            }
        """.trimIndent()

        val status = MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), raw)

        assertEquals(SubscriptionSource.WEB, status.source)
        assertEquals(PaymentProvider.STRIPE, status.provider)
        assertEquals("acct_123", status.providerAccountId)
        assertEquals("free_trial", status.trialType)
    }

    @Test
    fun `an unrecognized payment provider decodes to UNKNOWN instead of failing`() {
        val raw = """
            {
              "is_active": false,
              "environment": "SANDBOX",
              "original_transaction_id": "",
              "source": "web",
              "provider": "some_future_provider"
            }
        """.trimIndent()

        val status = MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), raw)

        assertFalse(status.isActive)
        assertEquals(PaymentProvider.UNKNOWN, status.provider)
        assertNull(status.expiresAt)
    }

    @Test
    fun `decodes a paddle web subscription with the payer email`() {
        val raw = """
            {
              "is_active": true,
              "expires_at": "2026-10-28T11:44:12.045Z",
              "environment": "SANDBOX",
              "original_transaction_id": "",
              "source": "web",
              "provider": "paddle",
              "provider_customer_id": "ctm_01m5f46kva59gdsahm2m4v203j",
              "trial_type": "paid_trial",
              "customer_email": "buyer@example.com"
            }
        """.trimIndent()

        val status = MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), raw)

        assertEquals(PaymentProvider.PADDLE, status.provider)
        assertEquals("ctm_01m5f46kva59gdsahm2m4v203j", status.providerCustomerId)
        assertEquals("buyer@example.com", status.customerEmail)
    }

    @Test
    fun `an older backend response without customer_email decodes it as null`() {
        val raw = """{ "is_active": false, "environment": "PROD", "original_transaction_id": "" }"""

        val status = MiaMoreHttp.json.decodeFromString(SubscriptionStatus.serializer(), raw)

        assertNull(status.customerEmail)
    }

    @Test
    fun `webClaim response decodes found and ignores the rest`() {
        val found = MiaMoreHttp.json.decodeFromString(WebClaimResponse.serializer(), """{"ok":true,"found":true,"is_active":true}""")
        val missing = MiaMoreHttp.json.decodeFromString(WebClaimResponse.serializer(), """{"ok":true}""")

        assertTrue(found.found)
        assertFalse(missing.found)
    }

    @Test
    fun `parseIsoInstant accepts both fractional and non-fractional ISO-8601 strings`() {
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), parseIsoInstant("2026-01-01T00:00:00Z"))
        assertEquals(Instant.parse("2026-01-01T00:00:00.123Z"), parseIsoInstant("2026-01-01T00:00:00.123Z"))
        // A numeric UTC offset instead of a trailing Z should also parse (either directly, or via
        // the OffsetDateTime fallback tier).
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), parseIsoInstant("2026-01-01T00:00:00+00:00"))
    }
}

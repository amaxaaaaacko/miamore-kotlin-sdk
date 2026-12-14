package com.miamore.sdk

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PushTest {

    @Test
    fun `token body carries identity and fcm fields`() {
        val body = pushTokenBody(
            bundleId = "com.example.app",
            customerUserId = "device-1",
            token = "fcm-token-123",
            enabled = true,
            appVersion = "1.4.0",
            locale = "en-US",
        )

        assertEquals("com.example.app", body["bundleId"]?.jsonPrimitive?.content)
        assertEquals("device-1", body["customerUserId"]?.jsonPrimitive?.content)
        assertEquals("fcm-token-123", body["token"]?.jsonPrimitive?.content)
        assertEquals("android", body["platform"]?.jsonPrimitive?.content)
        assertEquals("fcm", body["provider"]?.jsonPrimitive?.content)
        assertEquals("production", body["environment"]?.jsonPrimitive?.content)
        assertEquals(true, body["enabled"]?.jsonPrimitive?.boolean)
        assertEquals("1.4.0", body["appVersion"]?.jsonPrimitive?.content)
        assertEquals("en-US", body["locale"]?.jsonPrimitive?.content)
    }

    @Test
    fun `disabled token and unknown version`() {
        val body = pushTokenBody("com.example.app", "device-1", "fcm-token-123", false, null, "")

        assertFalse(body["enabled"]!!.jsonPrimitive.boolean)
        assertNull(body["appVersion"])
        assertNull(body["locale"])
    }

    @Test
    fun `message id comes from the push data`() {
        val id = "3f2b8c1e-4d5a-4b6c-9e7f-0a1b2c3d4e5f"
        assertEquals(id, pushMessageId(mapOf(MIAMORE_PUSH_MESSAGE_ID_KEY to id, "deeplink" to "app://x")))
    }

    @Test
    fun `foreign or empty push has no message id`() {
        assertNull(pushMessageId(mapOf("title" to "Other SDK")))
        assertNull(pushMessageId(mapOf(MIAMORE_PUSH_MESSAGE_ID_KEY to "")))
        assertNull(pushMessageId(mapOf(MIAMORE_PUSH_MESSAGE_ID_KEY to null)))
    }
}

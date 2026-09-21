package com.miamore.sdk

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Internal networking layer. Mirrors `HTTP.swift`: URL building relative to a configured base URL,
 * a shared client, a shared JSON instance, and small request/response helpers used by every
 * endpoint wrapper (Paywalls.kt, SubscriptionStatus.kt, Attribution.kt, ActivityTracking.kt).
 */
internal object MiaMoreHttp {

    /**
     * Response payload fields use snake_case (e.g. `product_id`); request bodies we build by hand
     * use camelCase to match the backend's documented request shape (e.g. `bundleId`). Only this
     * `namingStrategy` (applied to `@Serializable` classes we *decode*) needs the snake_case
     * conversion; hand-built request JSON objects are unaffected by it.
     */
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        namingStrategy = JsonNamingStrategy.SnakeCase
        explicitNulls = false
    }

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /** Result of an HTTP call: the endpoint wrappers decide what a given status code means. */
    data class HttpResult(val statusCode: Int, val body: String)

    /**
     * Builds `baseUrl + path` with query parameters, dropping any null/blank values -- mirrors
     * `MiaMoreHTTP.buildURL`'s `.compactMap` filter in the Swift SDK.
     */
    private fun buildUrl(baseUrl: String, path: String, query: Map<String, String?>): HttpUrl {
        val base = baseUrl.toHttpUrlOrNull() ?: throw MiaMoreSDK.SDKError.InvalidBaseUrl
        val trimmedPath = path.removePrefix("/")
        val builder = base.newBuilder().addPathSegments(trimmedPath)
        for ((key, value) in query) {
            if (!value.isNullOrEmpty()) {
                builder.addQueryParameter(key, value)
            }
        }
        return builder.build()
    }

    suspend fun get(
        cfg: MiaMoreSDK.Configuration,
        path: String,
        query: Map<String, String?> = emptyMap(),
    ): HttpResult {
        val url = buildUrl(cfg.baseUrl, path, query)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .header("Accept", "application/json")
            .get()
            .build()
        return execute(request)
    }

    suspend fun post(
        cfg: MiaMoreSDK.Configuration,
        path: String,
        jsonBody: String,
    ): HttpResult {
        val url = buildUrl(cfg.baseUrl, path, emptyMap())
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(jsonBody.toRequestBody(jsonMediaType))
            .build()
        return execute(request)
    }

    private suspend fun execute(request: Request): HttpResult {
        val response = client.newCall(request).await()
        response.use {
            val text = it.body?.string().orEmpty()
            return HttpResult(it.code, text)
        }
    }

    /** Throws [MiaMoreSDK.SDKError.HttpError] for any status code >= 300. */
    fun throwIfError(result: HttpResult) {
        if (result.statusCode >= 300) {
            throw MiaMoreSDK.SDKError.HttpError(result.statusCode, result.body.ifEmpty { null })
        }
    }
}

/** Coroutine bridge for `OkHttpClient.Call`, analogous to `URLSession.data(for:)` in Swift. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response)
        }

        override fun onFailure(call: Call, e: IOException) {
            if (cont.isCancelled) return
            cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation {
        try {
            cancel()
        } catch (_: Throwable) {
            // Best-effort cancellation; nothing to react to here.
        }
    }
}

/**
 * ISO-8601 [Instant] (de)serializer, used for every timestamp field in [SubscriptionStatus].
 * Mirrors `MiaMoreHTTP.decodeISODate`'s two-tier parse: try the strict/common form first
 * ([Instant.parse], which itself accepts both fractional and non-fractional seconds), then fall
 * back to a more lenient offset-date-time parse for edge cases (e.g. a numeric UTC offset instead
 * of a trailing `Z`) before giving up.
 */
internal object InstantIso8601Serializer : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Instant) {
        encoder.encodeString(DateTimeFormatter.ISO_INSTANT.format(value))
    }

    override fun deserialize(decoder: Decoder): Instant {
        val raw = decoder.decodeString()
        return parseIsoInstant(raw)
    }
}

internal fun parseIsoInstant(raw: String): Instant {
    return try {
        Instant.parse(raw)
    } catch (primary: DateTimeParseException) {
        try {
            OffsetDateTime.parse(raw, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant()
        } catch (fallback: DateTimeParseException) {
            throw primary
        }
    }
}

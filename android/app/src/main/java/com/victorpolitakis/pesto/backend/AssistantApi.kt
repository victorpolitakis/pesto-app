package com.victorpolitakis.pesto.backend

import com.victorpolitakis.pesto.data.DeviceTokenStore
import com.victorpolitakis.pesto.protocol.AssistantRequest
import com.victorpolitakis.pesto.protocol.AssistantResponse
import com.victorpolitakis.pesto.protocol.decodeAssistant
import com.victorpolitakis.pesto.protocol.encodeAssistant
import com.victorpolitakis.pesto.util.PestoLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of one `POST /v1/assistant` step (`plan` or `answer`). */
sealed interface AssistantResult {
    data class Ok(val response: AssistantResponse) : AssistantResult

    /** Not paired, or the backend refused the device token (`HTTP 403`). */
    data object Unauthorized : AssistantResult

    /** Single-use `plan_id` expired or conflicted (`HTTP 409`). */
    data object Conflict : AssistantResult

    /** Per-device rate limit (`HTTP 429`) or global concurrency saturation (`HTTP 503`). */
    data class RateLimited(val retryAfterS: Int) : AssistantResult

    /** Network failure, server error, or malformed JSON. */
    data class Failed(val reason: String) : AssistantResult
}

/**
 * Stateless HTTP client for X3 Assistant (`POST /v1/assistant`).
 * Cold-starting `claude -p` on the backend takes ~4–8s, so the read timeout is 20s.
 */
@Singleton
class AssistantApi @Inject constructor(
    http: OkHttpClient,
    private val config: BackendConfig,
    private val tokens: DeviceTokenStore,
    private val log: PestoLog,
    private val enroller: ShowcaseEnroller = ShowcaseEnroller { false },
) {
    private val http = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
    private val endpoint = httpUrl(config.url).resolve("assistant")!!

    suspend fun send(request: AssistantRequest): AssistantResult = withContext(Dispatchers.IO) {
        var token = tokens.current()
        var allowRetry = config.isShowcase
        if (token == null) {
            if (!config.isShowcase) return@withContext AssistantResult.Unauthorized
            enroller.ensureEnrolled()
            token = tokens.current() ?: return@withContext AssistantResult.Failed("no_server")
            allowRetry = false
        }
        sendWithToken(request, token, allowRetry)
    }

    private suspend fun sendWithToken(
        request: AssistantRequest,
        token: String,
        allowRetry: Boolean,
    ): AssistantResult {
        val body = encodeAssistant(request).toRequestBody(JSON)
        val httpRequest = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        val call = http.newCall(httpRequest)
        val cancelHandle = kotlin.coroutines.coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val retryAfter403 = try {
            call.execute().use { response ->
                when (response.code) {
                    200 -> {
                        val raw = readBoundedBody(response.body) ?: run {
                            log.event("assistant failed response_too_large")
                            return AssistantResult.Failed("response_too_large")
                        }
                        return AssistantResult.Ok(decodeAssistant(raw))
                    }
                    403 -> {
                        tokens.clear()
                        log.event("assistant unauthorized: token cleared")
                        allowRetry
                    }
                    409 -> {
                        log.event("assistant conflict http:409")
                        return AssistantResult.Conflict
                    }
                    429, 503 -> {
                        val raw = readBoundedBody(response.body).orEmpty()
                        val defaultWait = if (response.code == 429) 10 else 3
                        val retryAfter = parseRetryAfter(response.header("Retry-After"), raw, defaultWait)
                        log.event("assistant rate_limited http:${response.code} retry_after_s=$retryAfter")
                        return AssistantResult.RateLimited(retryAfter)
                    }
                    else -> {
                        log.event("assistant failed http:${response.code}")
                        return AssistantResult.Failed("http:${response.code}")
                    }
                }
            }
        } catch (e: IOException) {
            if (!kotlin.coroutines.coroutineContext.isActive) throw CancellationException("assistant call cancelled", e)
            log.event("assistant failed ${e.javaClass.simpleName}")
            return AssistantResult.Failed(e.javaClass.simpleName)
        } catch (e: SerializationException) {
            log.event("assistant failed bad_response")
            return AssistantResult.Failed("bad_response")
        } finally {
            cancelHandle?.dispose()
        }

        if (retryAfter403 && enroller.ensureEnrolled()) {
            val freshToken = tokens.current()
            if (freshToken != null) {
                return sendWithToken(request, freshToken, allowRetry = false)
            }
        }
        return AssistantResult.Unauthorized
    }

    private fun readBoundedBody(body: ResponseBody): String? {
        val source = body.source()
        val buffer = Buffer()
        val limit = MAX_RESPONSE_BYTES
        var total = 0L
        while (total <= limit) {
            val read = source.read(buffer, (limit - total + 1).coerceAtMost(8_192L))
            if (read == -1L) break
            total += read
        }
        if (total > limit) return null
        return buffer.readUtf8()
    }

    private fun parseRetryAfter(headerValue: String?, rawBody: String, fallback: Int): Int {
        val fromHeader = headerValue?.trim()?.toIntOrNull()
        val fromJson = runCatching {
            Json.parseToJsonElement(rawBody).jsonObject["retry_after_s"]?.jsonPrimitive?.intOrNull
        }.getOrNull()
        return (fromHeader ?: fromJson ?: fallback).coerceIn(1, 3_600)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 64 * 1024L
        val JSON = "application/json".toMediaType()
    }
}

package com.sugowslt.roundpost.delivery

import com.sugowslt.roundpost.security.WebhookSignatureService
import org.springframework.stereotype.Component
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

fun interface WebhookHttpClient {
    fun send(request: WebhookHttpRequest): WebhookHttpResponse
}

data class WebhookHttpRequest(
    val endpointUrl: String,
    val payload: String,
    val signature: String,
    val timestampSeconds: Long,
    val deliveryId: String,
    val timeout: Duration,
)

data class WebhookHttpResponse(
    val statusCode: Int,
    val retryAfter: Duration?,
)

@Component
class JavaWebhookHttpClient : WebhookHttpClient {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun send(request: WebhookHttpRequest): WebhookHttpResponse {
        val httpRequest = HttpRequest.newBuilder(URI.create(request.endpointUrl))
            .timeout(request.timeout)
            .header("Content-Type", "application/json")
            .header(WebhookSignatureService.SIGNATURE_HEADER, request.signature)
            .header(WebhookSignatureService.TIMESTAMP_HEADER, request.timestampSeconds.toString())
            .header(WebhookSignatureService.DELIVERY_ID_HEADER, request.deliveryId)
            .POST(HttpRequest.BodyPublishers.ofString(request.payload, StandardCharsets.UTF_8))
            .build()
        // On JDK 17 the request timeout can stop at the headers, before the body is drained.
        val budget = TimeUnit.NANOSECONDS.convert(request.timeout)
        val startedAt = System.nanoTime()
        val pending = client.sendAsync(httpRequest, HttpResponse.BodyHandlers.discarding())
        val response = try {
            pending.get(budget - (System.nanoTime() - startedAt), TimeUnit.NANOSECONDS)
        } catch (exception: TimeoutException) {
            pending.cancel(true)
            throw HttpTimeoutException("Webhook response timed out")
        } catch (exception: InterruptedException) {
            pending.cancel(true)
            throw exception
        } catch (exception: ExecutionException) {
            when (val cause = exception.cause) {
                is IOException -> throw cause
                is RuntimeException -> throw cause
                is Error -> throw cause
                else -> throw IOException("Webhook request failed", cause ?: exception)
            }
        }
        return WebhookHttpResponse(
            statusCode = response.statusCode(),
            retryAfter = RetryAfterParser.parse(
                value = response.headers().firstValue("Retry-After").orElse(null),
                now = Instant.now(),
            ),
        )
    }
}

object RetryAfterParser {
    fun parse(value: String?, now: Instant): Duration? {
        if (value.isNullOrBlank()) {
            return null
        }

        value.trim().toLongOrNull()?.let { seconds ->
            return Duration.ofSeconds(seconds.coerceAtLeast(0))
        }
        return runCatching {
            val retryAt = ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            Duration.between(now, retryAt).coerceAtLeast(Duration.ZERO)
        }.getOrNull()
    }
}

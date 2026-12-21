package com.sugowslt.roundpost.delivery

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RetryPolicyTest {
    private val policy = RetryPolicy(random = { 0.5 })

    @Test
    fun `400 response is a permanent failure`() {
        val decision = policy.forHttpStatus(statusCode = 400, completedAttempts = 1)

        assertFalse(decision.shouldRetry)
        assertEquals(null, decision.delay)
    }

    @Test
    fun `408 429 and 5xx responses are retryable`() {
        assertTrue(policy.forHttpStatus(408, completedAttempts = 1).shouldRetry)
        assertTrue(policy.forHttpStatus(429, completedAttempts = 1).shouldRetry)
        assertTrue(policy.forHttpStatus(503, completedAttempts = 1).shouldRetry)
    }

    @Test
    fun `retry after header overrides exponential delay`() {
        val decision = policy.forHttpStatus(
            statusCode = 429,
            completedAttempts = 2,
            retryAfter = Duration.ofSeconds(7),
        )

        assertEquals(Duration.ofSeconds(7), decision.delay)
    }

    @Test
    fun `backoff doubles after each completed attempt`() {
        assertEquals(Duration.ofSeconds(1), policy.forNetworkFailure(1).delay)
        assertEquals(Duration.ofSeconds(2), policy.forNetworkFailure(2).delay)
        assertEquals(Duration.ofSeconds(4), policy.forNetworkFailure(3).delay)
    }

    @Test
    fun `retry stops after maximum attempts`() {
        val decision = policy.forNetworkFailure(completedAttempts = 5)

        assertFalse(decision.shouldRetry)
    }

    @Test
    fun `jitter never extends an HTTP or network retry past the configured cap`() {
        val limit = Duration.ofSeconds(5)
        val policy = RetryPolicy(maxDelay = limit, jitterRatio = 1.0, random = { 1.0 })

        assertEquals(limit, policy.forHttpStatus(503, completedAttempts = 3).delay)
        assertEquals(limit, policy.forNetworkFailure(completedAttempts = 4).delay)
        assertEquals(limit, policy.forHttpStatus(429, completedAttempts = 1, retryAfter = limit.plusSeconds(1)).delay)
    }

    @Test
    fun `a non-divisible delay cap holds even for a long retry sequence`() {
        val limit = Duration.ofMillis(1501)
        val policy = RetryPolicy(maxAttempts = 100, maxDelay = limit, jitterRatio = 0.0)

        for (attempt in listOf(2, 3, 11, 16, 31, 64, 99)) {
            assertEquals(limit, policy.forNetworkFailure(attempt).delay, "attempt $attempt")
        }
    }
}

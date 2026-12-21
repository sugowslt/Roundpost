package com.sugowslt.roundpost.delivery

import com.sugowslt.roundpost.security.HostResolver
import com.sugowslt.roundpost.security.WebhookSignatureService
import com.sugowslt.roundpost.security.WebhookUrlPolicy
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.io.IOException
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WebhookDeliveryWorkerTest {
    private val now = Instant.parse("2026-09-11T00:00:00Z")
    private val signatureService = WebhookSignatureService()
    private lateinit var meterRegistry: SimpleMeterRegistry
    private val urlPolicy = WebhookUrlPolicy(
        hostResolver = HostResolver {
            listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        },
    )

    @Test
    fun `2xx 응답이면 전달을 성공 처리한다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery())
        var sentRequest: WebhookHttpRequest? = null
        val worker = worker(queue) { request ->
            sentRequest = request
            WebhookHttpResponse(statusCode = 204, retryAfter = null)
        }

        assertEquals(1, worker.processBatch())

        val resolution = assertIs<DeliveryResolution.Succeeded>(queue.resolution)
        assertEquals(204, resolution.statusCode)
        assertEquals(Duration.ofSeconds(5), sentRequest?.timeout)
        assertEquals(1.0, claimedCount())
        assertEquals(2L, claimCount("succeeded"))
        assertEquals(1L, processingCount("succeeded"))
        assertEquals(
            signatureService.sign(
                secret = "signing-secret",
                timestampSeconds = now.epochSecond,
                deliveryId = queue.delivery.id.toString(),
                payload = "{\"orderId\":1}",
            ),
            sentRequest?.signature,
        )
    }

    @Test
    fun `선점과 주소 확인에 쓴 시간을 빼고 남은 lease만큼만 응답을 기다린다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery())
        val clock = WorkerClock(now.plusSeconds(20))
        val policy = WebhookUrlPolicy(
            hostResolver = HostResolver {
                clock.current = now.plusMillis(28_750)
                listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            },
        )
        var sentRequest: WebhookHttpRequest? = null
        val worker = worker(queue, clock = clock, policy = policy) { request ->
            sentRequest = request
            WebhookHttpResponse(204, null)
        }

        assertEquals(1, worker.processBatch())

        assertEquals(Duration.ofMillis(1_250), sentRequest?.timeout)
        assertEquals(now.plusSeconds(28).epochSecond, sentRequest?.timestampSeconds)
        assertIs<DeliveryResolution.Succeeded>(queue.resolution)
    }

    @Test
    fun `주소 확인 중 lease가 끝나면 요청을 보내거나 시도 횟수를 늘리지 않는다`() {
        for (resolved in listOf(true, false)) {
            val clock = WorkerClock(now)
            val queue = RecordingDeliveryQueue(claimedDelivery(completedAttempts = 4))
            val policy = WebhookUrlPolicy(
                hostResolver = HostResolver {
                    clock.current = now.plusSeconds(30)
                    if (!resolved) throw IOException("lookup failed")
                    listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                },
            )
            var sends = 0
            val worker = worker(queue, clock = clock, policy = policy) {
                sends++
                WebhookHttpResponse(204, null)
            }

            assertEquals(1, worker.processBatch())

            assertEquals(0, sends)
            assertEquals(null, queue.resolution)
            assertEquals(1L, processingCount("lease_lost"))
            assertEquals(0L, processingCount("processing_error"))
        }
    }

    @Test
    fun `lease가 남아 있을 때 주소 확인이 실패하면 기존 실패 정책을 따른다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery())
        val policy = WebhookUrlPolicy(hostResolver = HostResolver { emptyList() })
        val worker = worker(queue, policy = policy) { error("HTTP client must not be called") }

        worker.processBatch()

        assertIs<DeliveryResolution.Failed>(queue.resolution)
        assertEquals(1L, processingCount("failed"))
        assertEquals(0L, processingCount("lease_lost"))
    }

    @Test
    fun `503 응답이면 지수 backoff 뒤로 재시도를 예약한다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery(completedAttempts = 0))
        val worker = worker(queue) {
            WebhookHttpResponse(statusCode = 503, retryAfter = null)
        }

        worker.processBatch()

        val resolution = assertIs<DeliveryResolution.RetryAt>(queue.resolution)
        assertEquals(now.plusSeconds(1), resolution.nextAttemptAt)
        assertEquals(503, resolution.statusCode)
        assertEquals(1L, processingCount("retry_scheduled"))
    }

    @Test
    fun `일반 4xx 응답은 재시도하지 않는다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery())
        val worker = worker(queue) {
            WebhookHttpResponse(statusCode = 400, retryAfter = null)
        }

        worker.processBatch()

        val resolution = assertIs<DeliveryResolution.Failed>(queue.resolution)
        assertEquals(400, resolution.statusCode)
        assertEquals(1L, processingCount("failed"))
    }

    @Test
    fun `마지막 네트워크 실패는 Dead Letter로 보낸다`() {
        val queue = RecordingDeliveryQueue(claimedDelivery(completedAttempts = 4))
        val worker = worker(queue) { throw IOException("connection timed out") }

        worker.processBatch()

        val resolution = assertIs<DeliveryResolution.DeadLetter>(queue.resolution)
        assertEquals("connection timed out; maximum attempts reached", resolution.errorMessage)
        assertEquals(1L, processingCount("dead_letter"))
    }

    @Test
    fun `한 작업의 예기치 않은 오류가 다음 작업을 막지 않는다`() {
        val deliveries = ArrayDeque(listOf(claimedDelivery(), claimedDelivery()))
        var recordedCount = 0
        val queue = object : DeliveryQueue {
            override fun claim(
                batchSize: Int,
                leaseDuration: Duration,
                now: Instant,
                afterSubscriptionId: UUID?,
            ): List<ClaimedDelivery> =
                listOfNotNull(deliveries.removeFirstOrNull())

            override fun recordResult(
                delivery: ClaimedDelivery,
                resolution: DeliveryResolution,
                finishedAt: Instant,
            ): Boolean {
                recordedCount += 1
                return true
            }
        }
        var requestCount = 0
        val worker = worker(queue) {
            requestCount += 1
            if (requestCount == 1) {
                throw IllegalStateException("unexpected failure")
            }
            WebhookHttpResponse(statusCode = 204, retryAfter = null)
        }

        assertEquals(2, worker.processBatch())
        assertEquals(1, recordedCount)
        assertEquals(2.0, claimedCount())
        assertEquals(1L, processingCount("processing_error"))
        assertEquals(1L, processingCount("succeeded"))
    }

    @Test
    fun `lease를 잃은 결과는 별도 지표로 기록한다`() {
        val delivery = claimedDelivery()
        var available = true
        var resultChecks = 0
        val queue = object : DeliveryQueue {
            override fun claim(
                batchSize: Int,
                leaseDuration: Duration,
                now: Instant,
                afterSubscriptionId: UUID?,
            ): List<ClaimedDelivery> =
                if (available) listOf(delivery).also { available = false } else emptyList()

            override fun recordResult(
                delivery: ClaimedDelivery,
                resolution: DeliveryResolution,
                finishedAt: Instant,
            ): Boolean {
                resultChecks++
                return false
            }
        }
        val clock = WorkerClock(now)
        val worker = worker(queue, clock = clock) {
            clock.current = now.plusSeconds(31)
            WebhookHttpResponse(204, null)
        }

        assertEquals(1, worker.processBatch())
        assertEquals(1L, processingCount("lease_lost"))
        assertEquals(0L, processingCount("succeeded"))
        assertEquals(1, resultChecks)
    }

    @Test
    fun `작업 선점 실패도 지표로 기록하고 예외를 전달한다`() {
        val queue = object : DeliveryQueue {
            override fun claim(
                batchSize: Int,
                leaseDuration: Duration,
                now: Instant,
                afterSubscriptionId: UUID?,
            ): List<ClaimedDelivery> {
                throw IllegalStateException("claim failed")
            }

            override fun recordResult(
                delivery: ClaimedDelivery,
                resolution: DeliveryResolution,
                finishedAt: Instant,
            ): Boolean = error("recordResult must not be called")
        }
        val worker = worker(queue) {
            error("HTTP client must not be called")
        }

        assertFailsWith<IllegalStateException> {
            worker.processBatch()
        }
        assertEquals(1L, claimCount("failed"))
        assertEquals(0L, claimCount("succeeded"))
    }

    @Test
    fun `전달 중 새 수신자가 준비되면 다음 선점에 반영하고 기존 수신자도 계속 처리한다`() {
        val first = claimedDelivery()
        val second = claimedDelivery().copy(subscriptionId = first.subscriptionId)
        val healthy = claimedDelivery()
        var healthyReady = false
        val queue = ScriptedQueue { claimNumber, cursor ->
            when (claimNumber) {
                1 -> {
                    assertEquals(null, cursor)
                    first
                }
                2 -> {
                    assertTrue(healthyReady)
                    assertEquals(first.subscriptionId, cursor)
                    healthy
                }
                3 -> {
                    assertEquals(healthy.subscriptionId, cursor)
                    second
                }
                else -> null
            }
        }
        val sent = mutableListOf<String>()
        val worker = worker(queue) { request ->
            sent += request.deliveryId
            if (request.deliveryId == first.id.toString()) {
                assertEquals(1, queue.claims)
                healthyReady = true
            }
            WebhookHttpResponse(204, null)
        }

        assertEquals(3, worker.processBatch())
        assertEquals(listOf(first.id, healthy.id, second.id).map(UUID::toString), sent)
        assertEquals(4L, claimCount("succeeded"))
        assertEquals(3.0, claimedCount())
    }

    @Test
    fun `크기 1인 poll과 빈 poll 뒤에도 마지막 수신자 위치를 유지한다`() {
        val first = claimedDelivery()
        val healthy = claimedDelivery()
        val queue = ScriptedQueue { claimNumber, cursor ->
            when (claimNumber) {
                1 -> first.also { assertEquals(null, cursor) }
                2 -> null.also { assertEquals(first.subscriptionId, cursor) }
                3 -> healthy.also { assertEquals(first.subscriptionId, cursor) }
                else -> error("unexpected claim")
            }
        }
        val worker = worker(queue, batchSize = 1) { WebhookHttpResponse(204, null) }

        assertEquals(1, worker.processBatch())
        assertEquals(0, worker.processBatch())
        assertEquals(1, worker.processBatch())
        assertEquals(3, queue.claims)
    }

    @Test
    fun `준비된 작업이 계속 있어도 poll 예산을 넘지 않는다`() {
        val queue = ScriptedQueue { _, _ -> claimedDelivery() }
        val worker = worker(queue, batchSize = 2) { WebhookHttpResponse(204, null) }

        assertEquals(2, worker.processBatch())
        assertEquals(2, queue.claims)
        assertEquals(2, queue.recorded)
        assertEquals(2L, claimCount("succeeded"))
    }

    @Test
    fun `중단된 HTTP 요청은 결과를 남기고 다음 작업을 선점하지 않는다`() {
        val queue = ScriptedQueue { _, _ -> claimedDelivery() }
        val worker = worker(queue) { throw InterruptedException("worker stopping") }

        try {
            assertEquals(1, worker.processBatch())
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, queue.claims)
            assertEquals(1, queue.recorded)
            assertEquals(1L, processingCount("retry_scheduled"))
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `같은 worker의 동시 poll은 HTTP 요청과 cursor 갱신을 직렬화한다`() {
        val first = claimedDelivery()
        val second = claimedDelivery()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val queue = ScriptedQueue { claimNumber, cursor ->
            when (claimNumber) {
                1 -> first
                2 -> second.also { assertEquals(first.subscriptionId, cursor) }
                else -> error("unexpected claim")
            }
        }
        val worker = worker(queue, batchSize = 1) { request ->
            val active = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { maxOf(it, active) }
            try {
                if (request.deliveryId == first.id.toString()) {
                    started.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
                WebhookHttpResponse(204, null)
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val one = executor.submit<Int> { worker.processBatch() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val two = executor.submit<Int> {
                secondEntered.countDown()
                worker.processBatch()
            }
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS))
            assertFailsWith<TimeoutException> { two.get(200, TimeUnit.MILLISECONDS) }
            release.countDown()
            assertEquals(1, one.get(5, TimeUnit.SECONDS))
            assertEquals(1, two.get(5, TimeUnit.SECONDS))
            assertEquals(1, maxInFlight.get())
            assertEquals(2, queue.recorded)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private class ScriptedQueue(
        private val next: (Int, UUID?) -> ClaimedDelivery?,
    ) : DeliveryQueue {
        var claims = 0
        var recorded = 0

        override fun claim(
            batchSize: Int,
            leaseDuration: Duration,
            now: Instant,
            afterSubscriptionId: UUID?,
        ): List<ClaimedDelivery> {
            assertEquals(1, batchSize)
            claims += 1
            return listOfNotNull(next(claims, afterSubscriptionId))
        }

        override fun recordResult(
            delivery: ClaimedDelivery,
            resolution: DeliveryResolution,
            finishedAt: Instant,
        ): Boolean {
            recorded += 1
            return true
        }
    }

    private class WorkerClock(var current: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(current, zone)
        override fun instant(): Instant = current
    }

    private fun worker(
        queue: DeliveryQueue,
        batchSize: Int = 20,
        clock: Clock = Clock.fixed(now, ZoneOffset.UTC),
        policy: WebhookUrlPolicy = urlPolicy,
        httpClient: WebhookHttpClient,
    ): WebhookDeliveryWorker {
        meterRegistry = SimpleMeterRegistry()
        return WebhookDeliveryWorker(
            deliveryQueue = queue,
            httpClient = httpClient,
            signatureService = signatureService,
            webhookUrlPolicy = policy,
            retryPolicy = RetryPolicy(random = { 0.5 }),
            deliveryMetrics = DeliveryMetrics(meterRegistry),
            clock = clock,
            batchSize = batchSize,
            leaseSeconds = 30,
            requestTimeoutSeconds = 5,
        )
    }

    private fun claimedCount(): Double = meterRegistry
        .get(DeliveryMetrics.CLAIMED_METRIC)
        .counter()
        .count()

    private fun claimCount(outcome: String): Long = meterRegistry
        .get(DeliveryMetrics.CLAIM_METRIC)
        .tag(DeliveryMetrics.OUTCOME_TAG, outcome)
        .timer()
        .count()

    private fun processingCount(outcome: String): Long = meterRegistry
        .get(DeliveryMetrics.PROCESSING_METRIC)
        .tag(DeliveryMetrics.OUTCOME_TAG, outcome)
        .timer()
        .count()

    private fun claimedDelivery(completedAttempts: Int = 0): ClaimedDelivery = ClaimedDelivery(
        id = UUID.randomUUID(),
        eventId = UUID.randomUUID(),
        eventType = "order.created",
        payload = "{\"orderId\":1}",
        subscriptionId = UUID.randomUUID(),
        endpointUrl = "https://hooks.example.com/events",
        signingSecret = "signing-secret",
        completedAttempts = completedAttempts,
        leaseToken = UUID.randomUUID(),
        claimedAt = now,
    )

    private class RecordingDeliveryQueue(
        val delivery: ClaimedDelivery,
    ) : DeliveryQueue {
        var resolution: DeliveryResolution? = null
        private var available = true

        override fun claim(
            batchSize: Int,
            leaseDuration: Duration,
            now: Instant,
            afterSubscriptionId: UUID?,
        ): List<ClaimedDelivery> =
            if (available) listOf(delivery).also { available = false } else emptyList()

        override fun recordResult(
            delivery: ClaimedDelivery,
            resolution: DeliveryResolution,
            finishedAt: Instant,
        ): Boolean {
            this.resolution = resolution
            return true
        }
    }
}

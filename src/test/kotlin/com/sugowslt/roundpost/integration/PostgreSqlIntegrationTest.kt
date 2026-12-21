package com.sugowslt.roundpost.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.sugowslt.roundpost.common.TraceIdFilter
import com.sugowslt.roundpost.delivery.ClaimedDelivery
import com.sugowslt.roundpost.delivery.DeliveryMetrics
import com.sugowslt.roundpost.delivery.DeliveryMetricOutcome
import com.sugowslt.roundpost.delivery.DeliveryQueue
import com.sugowslt.roundpost.delivery.DeliveryQueueSnapshot
import com.sugowslt.roundpost.delivery.DeliveryQueueSnapshotStore
import com.sugowslt.roundpost.delivery.DeliveryRedeliveryResult
import com.sugowslt.roundpost.delivery.DeliveryRedeliveryStore
import com.sugowslt.roundpost.delivery.DeliveryResolution
import com.sugowslt.roundpost.delivery.DeliveryStore
import com.sugowslt.roundpost.delivery.DeliveryStatus
import com.sugowslt.roundpost.delivery.JavaWebhookHttpClient
import com.sugowslt.roundpost.delivery.RetryPolicy
import com.sugowslt.roundpost.delivery.WebhookDeliveryWorker
import com.sugowslt.roundpost.delivery.WebhookHttpClient
import com.sugowslt.roundpost.delivery.WebhookHttpResponse
import com.sugowslt.roundpost.event.AcceptEventCommand
import com.sugowslt.roundpost.event.EventIntakeService
import com.sugowslt.roundpost.event.IdempotencyKeyConflictException
import com.sugowslt.roundpost.event.WebhookEventStore
import com.sugowslt.roundpost.security.HostResolver
import com.sugowslt.roundpost.security.WebhookSignatureService
import com.sugowslt.roundpost.security.WebhookUrlPolicy
import com.sugowslt.roundpost.subscription.SubscriptionStore
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(
    properties = [
        "roundpost.worker.poll-interval-millis=3600000",
        "roundpost.metrics.queue-snapshot-interval-millis=3600000",
        "roundpost.security.operator-token=test-operator-token-that-is-not-secret",
    ],
)
class PostgreSqlIntegrationTest {
    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var eventIntakeService: EventIntakeService

    @Autowired
    private lateinit var eventStore: WebhookEventStore

    @Autowired
    private lateinit var subscriptionStore: SubscriptionStore

    @Autowired
    private lateinit var deliveryQueue: DeliveryQueue

    @Autowired
    private lateinit var deliveryQueueSnapshotStore: DeliveryQueueSnapshotStore

    @Autowired
    private lateinit var deliveryRedeliveryStore: DeliveryRedeliveryStore

    @Autowired
    private lateinit var deliveryMetrics: DeliveryMetrics

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var objectMapper: ObjectMapper

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    private val now = Instant.parse("2026-09-11T00:00:00Z")

    @BeforeEach
    fun cleanDatabase() {
        jdbcTemplate.update("DELETE FROM webhook_delivery_attempts")
        jdbcTemplate.update("DELETE FROM webhook_deliveries")
        jdbcTemplate.update("DELETE FROM webhook_events")
        jdbcTemplate.update("DELETE FROM webhook_subscription_event_types")
        jdbcTemplate.update("DELETE FROM webhook_subscriptions")
    }

    @Test
    fun `Flyway가 필요한 테이블을 모두 생성한다`() {
        val tables = jdbcTemplate.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
            String::class.java,
        )

        assertTrue(tables.contains("webhook_subscriptions"))
        assertTrue(tables.contains("webhook_subscription_event_types"))
        assertTrue(tables.contains("webhook_events"))
        assertTrue(tables.contains("webhook_deliveries"))
        assertTrue(tables.contains("webhook_delivery_attempts"))
    }

    @Test
    fun `Flyway가 전달 조회 인덱스를 생성한다`() {
        val indexes = jdbcTemplate.queryForList(
            "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'",
            String::class.java,
        )

        assertTrue(indexes.contains("idx_webhook_deliveries_created"))
        assertTrue(indexes.contains("idx_webhook_deliveries_status_created"))
    }

    @Test
    fun `Prometheus endpoint가 전달 지표를 scrape 형식으로 노출한다`() {
        deliveryMetrics.recordClaimed(2)
        val sample = deliveryMetrics.startProcessing()
        deliveryMetrics.recordProcessing(sample, DeliveryMetricOutcome.SUCCEEDED)

        val response = mockMvc.perform(get("/actuator/prometheus"))
            .andReturn()
            .response
        val body = response.contentAsString

        assertEquals(200, response.status)
        assertTrue(body.contains("roundpost_delivery_claimed_total"))
        assertTrue(body.contains("roundpost_delivery_claim_seconds_count{outcome=\"succeeded\"}"))
        assertTrue(body.contains("roundpost_delivery_queue_depth{state=\"claimable\"}"))
        assertTrue(body.contains("roundpost_delivery_processing_seconds_count{outcome=\"succeeded\"}"))
    }

    @Test
    fun `작업 대기열 상태를 선점 가능 시각과 lease 기준으로 집계한다`() {
        insertSubscription("order.created")
        repeat(4) { index ->
            eventIntakeService.accept(eventCommand("queue-snapshot-$index", "{\"orderId\":$index}"))
        }
        val deliveryIds = jdbcTemplate.queryForList(
            "SELECT id FROM webhook_deliveries ORDER BY id",
            UUID::class.java,
        )
        val snapshotAt = Instant.parse("2026-09-13T00:00:00Z")

        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'PENDING', next_attempt_at = ? WHERE id = ?",
            Timestamp.from(snapshotAt.minusSeconds(1)),
            deliveryIds[0],
        )
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'RETRY_WAIT', next_attempt_at = ? WHERE id = ?",
            Timestamp.from(snapshotAt.plusSeconds(30)),
            deliveryIds[1],
        )
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'PROCESSING', lease_until = ?, lease_token = ? WHERE id = ?",
            Timestamp.from(snapshotAt.plusSeconds(30)),
            UUID.randomUUID(),
            deliveryIds[2],
        )
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'PROCESSING', lease_until = ?, lease_token = ? WHERE id = ?",
            Timestamp.from(snapshotAt.minusSeconds(1)),
            UUID.randomUUID(),
            deliveryIds[3],
        )

        assertEquals(
            DeliveryQueueSnapshot(
                claimable = 2,
                scheduled = 1,
                leased = 1,
                stalled = 0,
            ),
            deliveryQueueSnapshotStore.load(snapshotAt),
        )
    }

    @Test
    fun `운영자 토큰이 없으면 수동 재전송을 거부한다`() {
        val deliveryId = UUID.randomUUID()
        val traceId = "0123456789abcdef0123456789abcdef"

        val response = mockMvc.perform(
            post("/api/v1/deliveries/$deliveryId/redeliveries")
                .header(TraceIdFilter.TRACE_ID_HEADER, traceId),
        )
            .andReturn()
            .response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(401, response.status)
        assertEquals("Bearer realm=\"roundpost\"", response.getHeader(HttpHeaders.WWW_AUTHENTICATE))
        assertEquals(traceId, response.getHeader(TraceIdFilter.TRACE_ID_HEADER))
        assertEquals("OPERATOR_AUTHENTICATION_REQUIRED", body["code"].asText())
        assertEquals("/api/v1/deliveries/$deliveryId/redeliveries", body["path"].asText())
        assertEquals(traceId, body["traceId"].asText())
    }

    @Test
    fun `잘못된 운영자 토큰이면 수동 재전송을 거부한다`() {
        val deliveryId = UUID.randomUUID()

        val response = mockMvc.perform(
            post("/api/v1/deliveries/$deliveryId/redeliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-operator-token-that-is-invalid"),
        )
            .andReturn()
            .response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(401, response.status)
        assertEquals("OPERATOR_AUTHENTICATION_REQUIRED", body["code"].asText())
    }

    @Test
    fun `운영자 토큰이 없으면 전달 조회를 거부한다`() {
        val listResponse = mockMvc.perform(get("/api/v1/deliveries"))
            .andReturn()
            .response
        val detailResponse = mockMvc.perform(get("/api/v1/deliveries/${UUID.randomUUID()}"))
            .andReturn()
            .response

        assertEquals(401, listResponse.status)
        assertEquals(401, detailResponse.status)
        assertEquals(
            "OPERATOR_AUTHENTICATION_REQUIRED",
            objectMapper.readTree(listResponse.contentAsString)["code"].asText(),
        )
    }

    @Test
    fun `전달 목록을 최신순으로 중복 없이 페이지 조회하고 상태로 필터링한다`() {
        insertSubscription("order.created")
        val oldest = createDelivery("query-oldest", now.minusSeconds(3), DeliveryStatus.FAILED)
        val middle = createDelivery("query-middle", now.minusSeconds(2), DeliveryStatus.DEAD_LETTER)
        val newest = createDelivery("query-newest", now.minusSeconds(1), DeliveryStatus.SUCCEEDED)

        val firstResponse = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("limit", "2"),
        ).andReturn().response
        val firstBody = objectMapper.readTree(firstResponse.contentAsString)
        val nextCursor = firstBody["nextCursor"].asText()

        val secondResponse = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("limit", "2")
                .param("cursor", nextCursor),
        ).andReturn().response
        val secondBody = objectMapper.readTree(secondResponse.contentAsString)

        assertEquals(200, firstResponse.status)
        assertEquals(listOf(newest.toString(), middle.toString()), firstBody["items"].map { it["deliveryId"].asText() })
        assertTrue(nextCursor.isNotBlank())
        assertEquals(200, secondResponse.status)
        assertEquals(listOf(oldest.toString()), secondBody["items"].map { it["deliveryId"].asText() })
        assertTrue(secondBody["nextCursor"].isNull)

        val filteredResponse = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("status", "failed"),
        ).andReturn().response
        val filteredBody = objectMapper.readTree(filteredResponse.contentAsString)

        assertEquals(200, filteredResponse.status)
        assertEquals(1, filteredBody["items"].size())
        assertEquals(oldest.toString(), filteredBody["items"][0]["deliveryId"].asText())
        assertEquals("FAILED", filteredBody["items"][0]["status"].asText())
    }

    @Test
    fun `전달 상세에 시도 이력을 노출하고 민감한 요청 정보는 제외한다`() {
        insertSubscription("order.created")
        val accepted = eventIntakeService.accept(eventCommand("query-detail", "{\"orderId\":1}"))
        val deliveryId = deliveryIdByEventId(accepted.eventId)
        val claimAt = nextAttemptAt()
        val claimed = deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt).single()
        assertTrue(
            deliveryQueue.recordResult(
                claimed,
                DeliveryResolution.Failed(400, "HTTP 400"),
                claimAt.plusSeconds(1),
            ),
        )

        val response = mockMvc.perform(
            get("/api/v1/deliveries/$deliveryId")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN"),
        ).andReturn().response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(200, response.status)
        assertEquals(deliveryId.toString(), body["deliveryId"].asText())
        assertEquals("FAILED", body["status"].asText())
        assertEquals(1, body["completedAttempts"].asInt())
        assertEquals(1, body["attempts"].size())
        assertEquals("FAILED", body["attempts"][0]["outcome"].asText())
        assertEquals(400, body["attempts"][0]["statusCode"].asInt())
        assertFalse(body.has("payload"))
        assertFalse(body.has("endpointUrl"))
        assertFalse(body.has("signingSecret"))
    }

    @Test
    fun `없는 전달 상세는 찾을 수 없음으로 응답한다`() {
        val response = mockMvc.perform(
            get("/api/v1/deliveries/${UUID.randomUUID()}")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN"),
        ).andReturn().response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(404, response.status)
        assertEquals("DELIVERY_NOT_FOUND", body["code"].asText())
    }

    @Test
    fun `잘못된 전달 목록 조건은 요청 오류로 응답한다`() {
        val invalidStatus = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("status", "unknown"),
        ).andReturn().response
        val invalidLimit = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("limit", "101"),
        ).andReturn().response
        val invalidCursor = mockMvc.perform(
            get("/api/v1/deliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN")
                .param("cursor", "not-a-cursor"),
        ).andReturn().response

        assertEquals(400, invalidStatus.status)
        assertEquals(400, invalidLimit.status)
        assertEquals(400, invalidCursor.status)
        assertEquals("REQUEST_INVALID", objectMapper.readTree(invalidStatus.contentAsString)["code"].asText())
        assertEquals("REQUEST_INVALID", objectMapper.readTree(invalidLimit.contentAsString)["code"].asText())
        assertEquals("REQUEST_INVALID", objectMapper.readTree(invalidCursor.contentAsString)["code"].asText())
    }

    @Test
    fun `같은 멱등키의 이벤트와 전달 작업은 한 번만 저장한다`() {
        insertSubscription("order.created")

        val first = eventIntakeService.accept(eventCommand("event-1", "{\"orderId\":1}"))
        val replay = eventIntakeService.accept(eventCommand("event-1", "{\"orderId\":1}"))

        assertFalse(first.replayed)
        assertTrue(replay.replayed)
        assertEquals(first.eventId, replay.eventId)
        assertEquals(1, replay.deliveryCount)
        assertEquals(1, count("webhook_events"))
        assertEquals(1, count("webhook_deliveries"))

        assertFailsWith<IdempotencyKeyConflictException> {
            eventIntakeService.accept(eventCommand("event-1", "{\"orderId\":2}"))
        }
        assertEquals(1, count("webhook_events"))
        assertEquals(1, count("webhook_deliveries"))
    }

    @Test
    fun `전달 작업 저장이 실패하면 이벤트도 함께 rollback된다`() {
        insertSubscription("order.created")
        val failingService = EventIntakeService(
            eventStore = eventStore,
            subscriptionStore = subscriptionStore,
            deliveryStore = object : DeliveryStore {
                override fun createPending(eventId: UUID, subscriptionIds: List<UUID>, now: Instant): Int {
                    throw IllegalStateException("delivery insert failed")
                }

                override fun countByEventId(eventId: UUID): Int = 0
            },
            objectMapper = objectMapper,
            clock = Clock.fixed(now, ZoneOffset.UTC),
        )

        assertFailsWith<IllegalStateException> {
            transactionTemplate.executeWithoutResult {
                failingService.accept(eventCommand("rollback-event", "{\"orderId\":1}"))
            }
        }

        assertEquals(0, count("webhook_events"))
        assertEquals(0, count("webhook_deliveries"))
    }

    @Test
    fun `lease가 끝난 작업은 새 token으로 다시 선점한다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("lease-event", "{\"orderId\":1}"))
        val claimAt = nextAttemptAt()

        val first = deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt).single()
        assertTrue(deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt.plusSeconds(5)).isEmpty())

        val reclaimed = deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt.plusSeconds(11)).single()
        assertEquals(first.id, reclaimed.id)
        assertNotEquals(first.leaseToken, reclaimed.leaseToken)

        assertFalse(
            deliveryQueue.recordResult(
                first,
                DeliveryResolution.Succeeded(200),
                claimAt.plusSeconds(12),
            ),
        )
        assertTrue(
            deliveryQueue.recordResult(
                reclaimed,
                DeliveryResolution.Succeeded(200),
                claimAt.plusSeconds(12),
            ),
        )
        assertEquals("SUCCEEDED", deliveryStatus(reclaimed.id))
        assertEquals(1, count("webhook_delivery_attempts"))
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    fun `다른 트랜잭션이 잠근 작업은 기다리지 않고 건너뛴다`() {
        insertSubscription("order.created")
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("skip-locked-event", "{\"orderId\":1}"))
        val deliveryIds = jdbcTemplate.queryForList(
            "SELECT id FROM webhook_deliveries ORDER BY id",
            UUID::class.java,
        )
        val lockedId = deliveryIds.first()
        val claimAt = nextAttemptAt()

        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.prepareStatement(
                "SELECT id FROM webhook_deliveries WHERE id = ? FOR UPDATE",
            ).use { statement ->
                statement.setObject(1, lockedId)
                statement.executeQuery().use { resultSet -> assertTrue(resultSet.next()) }
            }

            val claimed = deliveryQueue.claim(10, Duration.ofSeconds(10), claimAt)

            assertEquals(1, claimed.size)
            assertNotEquals(lockedId, claimed.single().id)
            connection.rollback()
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `두 동시 cursor 선점 요청은 같은 작업을 중복 반환하지 않는다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("concurrent-event", "{\"orderId\":1}"))
        val claimAt = nextAttemptAt()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val futures = (1..2).map {
                executor.submit<List<ClaimedDelivery>> {
                    ready.countDown()
                    start.await()
                    deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt, UUID(0, 0))
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()

            val claimed = futures.flatMap { it.get(5, TimeUnit.SECONDS) }

            assertEquals(1, claimed.size)
            assertEquals(1, claimed.map(ClaimedDelivery::id).distinct().size)
            assertEquals("PROCESSING", deliveryStatus(claimed.single().id))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `첫 Worker가 전달 중인 작업을 두 번째 Worker가 다시 처리하지 않는다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("worker-concurrent-event", "{\"orderId\":1}"))
        val claimAt = nextAttemptAt()
        val deliveryId = singleDeliveryId()
        val requestStarted = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val requestCount = AtomicInteger()
        val httpClient = WebhookHttpClient {
            requestCount.incrementAndGet()
            requestStarted.countDown()
            assertTrue(releaseResponse.await(5, TimeUnit.SECONDS))
            WebhookHttpResponse(statusCode = 204, retryAfter = null)
        }
        val executor = Executors.newFixedThreadPool(2)

        try {
            val first = executor.submit<Int> { worker(httpClient, claimAt).processBatch() }
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS))

            val second = executor.submit<Int> { worker(httpClient, claimAt).processBatch() }
            assertEquals(0, second.get(5, TimeUnit.SECONDS))

            releaseResponse.countDown()
            assertEquals(1, first.get(5, TimeUnit.SECONDS))
            assertEquals(1, requestCount.get())
            assertEquals("SUCCEEDED", deliveryStatus(deliveryId))
            assertEquals(1, count("webhook_delivery_attempts"))
        } finally {
            releaseResponse.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `Dead Letter 전달을 수동 요청으로 다시 대기열에 넣는다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("redelivery-event", "{\"orderId\":1}"))
        val deliveryId = singleDeliveryId()
        val claimAt = nextAttemptAt()
        val claimed = deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt).single()
        assertTrue(
            deliveryQueue.recordResult(
                claimed,
                DeliveryResolution.DeadLetter(503, "HTTP 503; maximum attempts reached"),
                claimAt.plusSeconds(1),
            ),
        )

        val response = mockMvc.perform(
            post("/api/v1/deliveries/$deliveryId/redeliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN"),
        )
            .andReturn()
            .response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(202, response.status)
        assertEquals(deliveryId.toString(), body["deliveryId"].asText())
        assertEquals("PENDING", body["status"].asText())
        assertEquals(1, body["completedAttempts"].asInt())
        assertEquals("PENDING", deliveryStatus(deliveryId))
        assertEquals(1, deliveryAttemptCount(deliveryId))
        assertEquals(1, count("webhook_delivery_attempts"))
        assertEquals(null, deliveryLastError(deliveryId))
    }

    @Test
    fun `완료된 전달의 수동 재전송은 충돌로 거부한다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("succeeded-redelivery-event", "{\"orderId\":1}"))
        val deliveryId = singleDeliveryId()
        val claimAt = nextAttemptAt()
        val claimed = deliveryQueue.claim(1, Duration.ofSeconds(10), claimAt).single()
        assertTrue(
            deliveryQueue.recordResult(
                claimed,
                DeliveryResolution.Succeeded(204),
                claimAt.plusSeconds(1),
            ),
        )

        val response = mockMvc.perform(
            post("/api/v1/deliveries/$deliveryId/redeliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN"),
        )
            .andReturn()
            .response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(409, response.status)
        assertEquals("DELIVERY_NOT_REDELIVERABLE", body["code"].asText())
        assertEquals("SUCCEEDED", deliveryStatus(deliveryId))
        assertEquals(1, deliveryAttemptCount(deliveryId))
    }

    @Test
    fun `없는 전달의 수동 재전송은 찾을 수 없음으로 응답한다`() {
        val deliveryId = UUID.randomUUID()

        val response = mockMvc.perform(
            post("/api/v1/deliveries/$deliveryId/redeliveries")
                .header(HttpHeaders.AUTHORIZATION, "Bearer $OPERATOR_TOKEN"),
        )
            .andReturn()
            .response
        val body = objectMapper.readTree(response.contentAsString)

        assertEquals(404, response.status)
        assertEquals("DELIVERY_NOT_FOUND", body["code"].asText())
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `동시 수동 재전송 요청은 한 건만 대기열에 넣는다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("concurrent-redelivery-event", "{\"orderId\":1}"))
        val deliveryId = singleDeliveryId()
        val requestedAt = nextAttemptAt().plusSeconds(1)
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'DEAD_LETTER', last_error = 'HTTP 503' WHERE id = ?",
            deliveryId,
        )
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val futures = (1..2).map {
                executor.submit<DeliveryRedeliveryResult> {
                    ready.countDown()
                    start.await()
                    deliveryRedeliveryStore.requeue(deliveryId, requestedAt)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()

            val results = futures.map { it.get(5, TimeUnit.SECONDS) }

            assertEquals(1, results.count { it is DeliveryRedeliveryResult.Requeued })
            assertEquals(1, results.count { it == DeliveryRedeliveryResult.NotRedeliverable(DeliveryStatus.PENDING) })
            assertEquals("PENDING", deliveryStatus(deliveryId))
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `cursor가 있으면 UUID 다음 수신자부터 고르고 없으면 기존 FIFO를 유지한다`() {
        val first = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val second = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        val third = insertSubscription("order.created", UUID.fromString("30000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("ring-one", "{}"))
        eventIntakeService.accept(eventCommand("ring-two", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET next_attempt_at = ? WHERE subscription_id = ?",
            Timestamp.from(now.minusSeconds(1)),
            first,
        )

        val fifo = deliveryQueue.claim(1, Duration.ofSeconds(10), now).single()
        assertEquals(first, fifo.subscriptionId)
        val afterFirst = deliveryQueue.claim(1, Duration.ofSeconds(10), now, first).single()
        assertEquals(second, afterFirst.subscriptionId)
        val afterSecond = deliveryQueue.claim(1, Duration.ofSeconds(10), now, second).single()
        assertEquals(third, afterSecond.subscriptionId)
        val wrapped = deliveryQueue.claim(1, Duration.ofSeconds(10), now, third).single()
        assertEquals(first, wrapped.subscriptionId)
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    fun `cursor 뒤 작업이 잠겨 있으면 기다리지 않고 앞 수신자로 순환한다`() {
        val first = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val second = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("cursor-locked", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            connection.prepareStatement("SELECT id FROM webhook_deliveries WHERE subscription_id = ? FOR UPDATE").use {
                it.setObject(1, second)
                it.executeQuery().use { rows -> assertTrue(rows.next()) }
            }
            val claimed = deliveryQueue.claim(1, Duration.ofSeconds(10), now, first).single()
            assertEquals(first, claimed.subscriptionId)
            assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM webhook_deliveries WHERE status = 'PROCESSING'", Int::class.java,
            ))
            connection.rollback()
        }
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    fun `cursor 선점은 선택하지 않은 행을 추가로 잠그지 않는다`() {
        val first = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val second = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        insertSubscription("order.created", UUID.fromString("30000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("cursor-one-lock", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        transactionTemplate.executeWithoutResult {
            val claimed = deliveryQueue.claim(1, Duration.ofSeconds(10), now, first).single()
            assertEquals(second, claimed.subscriptionId)
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                connection.prepareStatement("SELECT id FROM webhook_deliveries WHERE id <> ? FOR UPDATE NOWAIT").use {
                    it.setObject(1, claimed.id)
                    it.executeQuery().use { rows ->
                        var unlocked = 0
                        while (rows.next()) unlocked++
                        assertEquals(2, unlocked)
                    }
                }
                connection.rollback()
            }
        }
    }

    @Test
    fun `cursor는 미래 재시도를 제외하고 만료 lease를 회수하며 이전 token을 거절한다`() {
        val first = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val second = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("cursor-expired", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        val old = deliveryQueue.claim(1, Duration.ofSeconds(10), now, first).single()
        assertEquals(second, old.subscriptionId)
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = 'RETRY_WAIT', next_attempt_at = ? WHERE subscription_id = ?",
            Timestamp.from(now.plusSeconds(100)), first,
        )
        assertTrue(deliveryQueue.claim(1, Duration.ofSeconds(10), now.plusSeconds(5), first).isEmpty())
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ? WHERE id = ?",
            Timestamp.from(now.plusSeconds(100)), old.id)
        val reclaimed = deliveryQueue.claim(1, Duration.ofSeconds(10), now.plusSeconds(10), first).single()
        assertEquals(old.id, reclaimed.id)
        assertNotEquals(old.leaseToken, reclaimed.leaseToken)
        assertFalse(deliveryQueue.recordResult(old, DeliveryResolution.Succeeded(204), now.plusSeconds(11)))
        assertTrue(deliveryQueue.recordResult(reclaimed, DeliveryResolution.Succeeded(204), now.plusSeconds(11)))
        assertEquals(1, count("webhook_delivery_attempts"))
    }

    @Test
    fun `여러 건 cursor 요청은 기존 순환 정렬과 한도를 유지한다`() {
        val first = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val second = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        val third = insertSubscription("order.created", UUID.fromString("30000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("cursor-multiple", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        assertEquals(listOf(third, first), deliveryQueue.claim(2, Duration.ofSeconds(10), now, second).map { it.subscriptionId })
        assertEquals("PENDING", jdbcTemplate.queryForObject(
            "SELECT status FROM webhook_deliveries WHERE subscription_id = ?", String::class.java, second,
        ))
    }

    @Test
    fun `전달 중 준비된 다른 수신자를 다음에 처리하고 한 건씩만 lease한다`() {
        val slow = insertSubscription("order.created", UUID.fromString("10000000-0000-0000-0000-000000000000"))
        val healthy = insertSubscription("order.created", UUID.fromString("20000000-0000-0000-0000-000000000000"))
        eventIntakeService.accept(eventCommand("late-ready-one", "{}"))
        eventIntakeService.accept(eventCommand("late-ready-two", "{}"))
        jdbcTemplate.update("UPDATE webhook_deliveries SET next_attempt_at = ?", Timestamp.from(now))
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET next_attempt_at = ? WHERE subscription_id = ?",
            Timestamp.from(now.plusSeconds(1)),
            healthy,
        )
        val current = AtomicReference(now)
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = current.get()
        }
        val sent = mutableListOf<UUID>()
        val http = WebhookHttpClient { request ->
            assertEquals(
                1,
                jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM webhook_deliveries WHERE status = 'PROCESSING'",
                    Int::class.java,
                ),
            )
            sent += checkNotNull(
                jdbcTemplate.queryForObject(
                    "SELECT subscription_id FROM webhook_deliveries WHERE id = ?",
                    UUID::class.java,
                    UUID.fromString(request.deliveryId),
                ),
            )
            current.set(now.plusSeconds(1))
            WebhookHttpResponse(204, null)
        }

        assertEquals(4, worker(http, now, batchSize = 4, clock = clock).processBatch())

        assertEquals(listOf(slow, healthy, slow, healthy), sent)
        assertEquals(4, count("webhook_delivery_attempts"))
        assertEquals(
            4,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM webhook_deliveries WHERE status = 'SUCCEEDED' AND attempt_count = 1",
                Int::class.java,
            ),
        )
    }

    @Test
    fun `handoff - 만료 직전에는 재선점할 수 없고 만료 시각에는 새 token을 발급한다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("expiry-boundary", "{}"))
        val first = deliveryQueue.claim(1, Duration.ofSeconds(30), nextAttemptAt()).single()
        val expires = first.claimedAt.plusSeconds(30)
        val lastInstant = expires.minusNanos(1)

        assertTrue(deliveryQueue.claim(1, Duration.ofSeconds(30), lastInstant).isEmpty())
        assertEquals(DeliveryQueueSnapshot(0, 0, 1, 0), deliveryQueueSnapshotStore.load(lastInstant))
        assertEquals(DeliveryQueueSnapshot(1, 0, 0, 0), deliveryQueueSnapshotStore.load(expires))
        val fresh = deliveryQueue.claim(1, Duration.ofSeconds(30), expires).single()
        assertEquals(first.id, fresh.id)
        assertNotEquals(first.leaseToken, fresh.leaseToken)
    }

    @Test
    fun `handoff - 마이크로초 사이에서 시작된 lease를 앞당겨 회수하지 않는다`() {
        val cursor = insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("lease-precision", "{}"))
        val start = Instant.ofEpochSecond(nextAttemptAt().epochSecond + 1, 999_999_100)
        val first = deliveryQueue.claim(1, Duration.ofSeconds(30), start, cursor).single()
        val expires = start.plusSeconds(30)

        assertTrue(deliveryQueue.claim(1, Duration.ofSeconds(30), expires.minusNanos(100), cursor).isEmpty())
        val fresh = deliveryQueue.claim(1, Duration.ofSeconds(30), expires.plusNanos(900), cursor).single()
        assertEquals(first.id, fresh.id)
        assertNotEquals(first.leaseToken, fresh.leaseToken)
    }

    @Test
    fun `handoff - 재시도 시각 전에는 대기열 지표와 실제 선점 모두 대기 상태를 유지한다`() {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("retry-precision", "{}"))
        val start = nextAttemptAt()
        val first = deliveryQueue.claim(1, Duration.ofSeconds(30), start).single()
        val retryAt = start.plusSeconds(1).plusNanos(100)
        assertTrue(deliveryQueue.recordResult(first, DeliveryResolution.RetryAt(retryAt, 503, "busy"), start))

        val before = retryAt.minusNanos(100)
        assertEquals(DeliveryQueueSnapshot(0, 1, 0, 0), deliveryQueueSnapshotStore.load(before))
        assertTrue(deliveryQueue.claim(1, Duration.ofSeconds(30), before).isEmpty())
        val due = retryAt.plusNanos(900)
        assertEquals(DeliveryQueueSnapshot(1, 0, 0, 0), deliveryQueueSnapshotStore.load(due))
        assertEquals(first.id, deliveryQueue.claim(1, Duration.ofSeconds(30), due).single().id)
    }

    @Test
    fun `handoff - 전송 전에 lease가 만료되면 새 Worker만 요청을 보낸다`() {
        verifyLeaseHandoff(expireBeforeSend = true)
    }

    @Test
    fun `handoff - 이미 보낸 요청의 뒤늦은 503이 새 Worker의 성공을 덮어쓰지 않는다`() {
        verifyLeaseHandoff(expireBeforeSend = false)
    }

    private fun verifyLeaseHandoff(expireBeforeSend: Boolean) {
        insertSubscription("order.created")
        eventIntakeService.accept(eventCommand("worker-handoff", "{}"))
        val id = singleDeliveryId()
        val start = nextAttemptAt()
        val expires = start.plusSeconds(30)
        val current = AtomicReference(start)
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = current.get()
        }

        val receipts = CopyOnWriteArrayList<String>()
        val receiver = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        receiver.createContext("/events") { exchange ->
            try {
                exchange.requestBody.readAllBytes()
                receipts += exchange.requestHeaders.getFirst(WebhookSignatureService.DELIVERY_ID_HEADER)
                val status = if (!expireBeforeSend && receipts.size == 1) 503 else 204
                exchange.sendResponseHeaders(status, -1)
            } finally {
                exchange.close()
            }
        }
        receiver.start()
        try {
            jdbcTemplate.update(
                "UPDATE webhook_subscriptions SET endpoint_url = ?",
                "http://127.0.0.1:${receiver.address.port}/events",
            )
            val client = JavaWebhookHttpClient()
            fun reclaim() {
                current.set(expires)
                assertEquals(1, worker(client, expires).processBatch())
            }

            // Interleave the two workers at a known boundary without sleeping for the lease.
            val lateWrites = mutableListOf<Boolean>()
            val delayedQueue = object : DeliveryQueue by deliveryQueue {
                override fun claim(
                    batchSize: Int,
                    leaseDuration: Duration,
                    now: Instant,
                    afterSubscriptionId: UUID?,
                ) = deliveryQueue.claim(batchSize, leaseDuration, now, afterSubscriptionId).also {
                    if (expireBeforeSend) reclaim()
                }

                override fun recordResult(
                    delivery: ClaimedDelivery,
                    resolution: DeliveryResolution,
                    finishedAt: Instant,
                ) = deliveryQueue.recordResult(delivery, resolution, finishedAt).also { lateWrites += it }
            }
            val delayedClient = WebhookHttpClient { request ->
                client.send(request).also { if (!expireBeforeSend) reclaim() }
            }
            assertEquals(1, worker(delayedClient, start, clock = clock, queue = delayedQueue).processBatch())

            assertEquals(List(if (expireBeforeSend) 1 else 2) { id.toString() }, receipts.toList())
            assertEquals(if (expireBeforeSend) emptyList() else listOf(false), lateWrites)
            assertEquals("SUCCEEDED", deliveryStatus(id))
            assertEquals(null, deliveryLastError(id))
            assertEquals(1, deliveryAttemptCount(id))
            assertEquals(1, count("webhook_delivery_attempts"))
            assertEquals(
                expires,
                jdbcTemplate.queryForObject(
                    "SELECT started_at FROM webhook_delivery_attempts WHERE delivery_id = ? AND status_code = 204",
                    Timestamp::class.java,
                    id,
                )?.toInstant(),
            )
        } finally {
            receiver.stop(0)
        }
    }

    private fun insertSubscription(
        eventType: String,
        subscriptionId: UUID = UUID.randomUUID(),
    ): UUID {
        jdbcTemplate.update(
            """
            INSERT INTO webhook_subscriptions (
                id, name, endpoint_url, signing_secret, active, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            subscriptionId,
            "receiver-$subscriptionId",
            "https://hooks.example.com/events",
            "signing-secret",
            true,
            Timestamp.from(now),
            Timestamp.from(now),
        )
        jdbcTemplate.update(
            "INSERT INTO webhook_subscription_event_types (subscription_id, event_type) VALUES (?, ?)",
            subscriptionId,
            eventType,
        )
        return subscriptionId
    }

    private fun eventCommand(idempotencyKey: String, payload: String) = AcceptEventCommand(
        eventType = "order.created",
        idempotencyKey = idempotencyKey,
        payload = payload,
    )

    private fun count(table: String): Int {
        require(table in ALLOWED_TABLES)
        return checkNotNull(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java))
    }

    private fun deliveryStatus(deliveryId: UUID): String = checkNotNull(
        jdbcTemplate.queryForObject(
            "SELECT status FROM webhook_deliveries WHERE id = ?",
            String::class.java,
            deliveryId,
        ),
    )

    private fun singleDeliveryId(): UUID = checkNotNull(
        jdbcTemplate.queryForObject(
            "SELECT id FROM webhook_deliveries",
            UUID::class.java,
        ),
    )

    private fun deliveryIdByEventId(eventId: UUID): UUID = checkNotNull(
        jdbcTemplate.queryForObject(
            "SELECT id FROM webhook_deliveries WHERE event_id = ?",
            UUID::class.java,
            eventId,
        ),
    )

    private fun createDelivery(
        idempotencyKey: String,
        createdAt: Instant,
        status: DeliveryStatus,
    ): UUID {
        val accepted = eventIntakeService.accept(eventCommand(idempotencyKey, "{\"orderId\":1}"))
        val deliveryId = deliveryIdByEventId(accepted.eventId)
        jdbcTemplate.update(
            "UPDATE webhook_deliveries SET status = ?, created_at = ?, updated_at = ? WHERE id = ?",
            status.name,
            Timestamp.from(createdAt),
            Timestamp.from(createdAt),
            deliveryId,
        )
        return deliveryId
    }

    private fun deliveryAttemptCount(deliveryId: UUID): Int = checkNotNull(
        jdbcTemplate.queryForObject(
            "SELECT attempt_count FROM webhook_deliveries WHERE id = ?",
            Int::class.java,
            deliveryId,
        ),
    )

    private fun deliveryLastError(deliveryId: UUID): String? = jdbcTemplate.queryForObject(
        "SELECT last_error FROM webhook_deliveries WHERE id = ?",
        String::class.java,
        deliveryId,
    )

    private fun nextAttemptAt(): Instant = checkNotNull(
        jdbcTemplate.queryForObject(
            "SELECT MIN(next_attempt_at) FROM webhook_deliveries",
            Timestamp::class.java,
        ),
    ).toInstant()

    private fun worker(
        httpClient: WebhookHttpClient,
        instant: Instant,
        batchSize: Int = 1,
        clock: Clock = Clock.fixed(instant, ZoneOffset.UTC),
        queue: DeliveryQueue = deliveryQueue,
    ): WebhookDeliveryWorker =
        WebhookDeliveryWorker(
            deliveryQueue = queue,
            httpClient = httpClient,
            signatureService = WebhookSignatureService(),
            webhookUrlPolicy = WebhookUrlPolicy(
                allowedSchemes = setOf("http", "https"),
                hostResolver = HostResolver {
                    listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                },
            ),
            retryPolicy = RetryPolicy(random = { 0.5 }),
            deliveryMetrics = DeliveryMetrics(SimpleMeterRegistry()),
            clock = clock,
            batchSize = batchSize,
            leaseSeconds = 30,
            requestTimeoutSeconds = 5,
        )

    companion object {
        private const val OPERATOR_TOKEN = "test-operator-token-that-is-not-secret"
        private val ALLOWED_TABLES = setOf(
            "webhook_subscriptions",
            "webhook_events",
            "webhook_deliveries",
            "webhook_delivery_attempts",
        )

        @Container
        @ServiceConnection
        @JvmField
        val postgres = PostgreSQLContainer("postgres:17-alpine")
            .withImagePullPolicy { false }
            .withCreateContainerCmdModifier { command ->
                command.hostConfig?.withPortBindings(
                    com.github.dockerjava.api.model.PortBinding(
                        com.github.dockerjava.api.model.Ports.Binding.bindIp("127.0.0.1"),
                        com.github.dockerjava.api.model.ExposedPort(5432),
                    ),
                )
            }
    }
}

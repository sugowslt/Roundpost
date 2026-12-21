package com.sugowslt.roundpost.delivery

import io.micrometer.core.instrument.MockClock
import io.micrometer.core.instrument.simple.SimpleConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeliveryMetricsTest {
    private val clock = MockClock()
    private val registry = SimpleMeterRegistry(SimpleConfig.DEFAULT, clock)
    private val metrics = DeliveryMetrics(registry)

    @Test
    fun `선점한 작업 수를 누적한다`() {
        metrics.recordClaimed(0)
        metrics.recordClaimed(3)

        assertEquals(
            3.0,
            registry.get(DeliveryMetrics.CLAIMED_METRIC).counter().count(),
        )
        assertFailsWith<IllegalArgumentException> {
            metrics.recordClaimed(-1)
        }
    }

    @Test
    fun `처리 결과와 소요 시간을 제한된 outcome 태그로 기록한다`() {
        DeliveryMetricOutcome.entries.forEach { outcome ->
            val sample = metrics.startProcessing()
            clock.add(Duration.ofMillis(10))
            metrics.recordProcessing(sample, outcome)
        }

        DeliveryMetricOutcome.entries.forEach { outcome ->
            val timer = registry.get(DeliveryMetrics.PROCESSING_METRIC)
                .tag(DeliveryMetrics.OUTCOME_TAG, outcome.tagValue)
                .timer()

            assertEquals(1L, timer.count())
            assertEquals(10.0, timer.totalTime(TimeUnit.MILLISECONDS), 0.001)
        }
        assertEquals(
            DeliveryMetricOutcome.entries.map(DeliveryMetricOutcome::tagValue).toSet(),
            registry.meters
                .filter { it.id.name == DeliveryMetrics.PROCESSING_METRIC }
                .mapNotNull { it.id.getTag(DeliveryMetrics.OUTCOME_TAG) }
                .toSet(),
        )
    }

    @Test
    fun `작업 선점 시간과 결과를 기록한다`() {
        DeliveryClaimMetricOutcome.entries.forEach { outcome ->
            val sample = metrics.startClaim()
            clock.add(Duration.ofMillis(5))
            metrics.recordClaim(sample, outcome)
        }

        DeliveryClaimMetricOutcome.entries.forEach { outcome ->
            val timer = registry.get(DeliveryMetrics.CLAIM_METRIC)
                .tag(DeliveryMetrics.OUTCOME_TAG, outcome.tagValue)
                .timer()

            assertEquals(1L, timer.count())
            assertEquals(5.0, timer.totalTime(TimeUnit.MILLISECONDS), 0.001)
        }
    }

    @Test
    fun `현재 작업 대기열 수를 고정된 상태로 기록한다`() {
        metrics.recordQueueSnapshot(
            DeliveryQueueSnapshot(
                claimable = 3,
                scheduled = 2,
                leased = 1,
                stalled = 0,
            ),
            sampledAt = Instant.ofEpochSecond(1_700_000_000),
        )

        assertEquals(3.0, queueDepth("claimable"))
        assertEquals(2.0, queueDepth("scheduled"))
        assertEquals(1.0, queueDepth("leased"))
        assertEquals(0.0, queueDepth("stalled"))
        assertEquals(
            DeliveryQueueMetricState.entries.map(DeliveryQueueMetricState::tagValue).toSet(),
            registry.meters
                .filter { it.id.name == DeliveryMetrics.QUEUE_DEPTH_METRIC }
                .mapNotNull { it.id.getTag(DeliveryMetrics.STATE_TAG) }
                .toSet(),
        )
    }

    @Test
    fun `첫 조회에 실패해도 대기열이 비어 있는 경우와 구분할 수 있다`() {
        val now = Instant.ofEpochMilli(1_700_000_000_125)
        val lastSuccess = registry.get(DeliveryMetrics.QUEUE_LAST_SUCCESS_METRIC).gauge()
        val failures = registry.get(DeliveryMetrics.QUEUE_SNAPSHOT_FAILURES_METRIC).counter()
        assertEquals(0.0, lastSuccess.value())
        assertEquals(0.0, failures.count())
        assertEquals("seconds", lastSuccess.id.baseUnit)
        assertTrue(lastSuccess.id.tags.isEmpty())
        assertTrue(failures.id.tags.isEmpty())

        sample(now) { error("Queue unavailable") }
        assertEquals(0.0, lastSuccess.value())
        assertEquals(1.0, failures.count())
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), depths())

        sample(now.plusSeconds(5)) { DeliveryQueueSnapshot(0, 0, 0, 0) }
        assertEquals(1_700_000_005.125, lastSuccess.value())
        assertEquals(1.0, failures.count())
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0), depths())
    }

    @Test
    fun `조회나 검증에 실패하면 마지막 작업 수와 조회 시각을 유지한다`() {
        val now = Instant.ofEpochSecond(1_700_000_000)
        val lastSuccess = registry.get(DeliveryMetrics.QUEUE_LAST_SUCCESS_METRIC).gauge()
        val failures = registry.get(DeliveryMetrics.QUEUE_SNAPSHOT_FAILURES_METRIC).counter()
        sample(now) { DeliveryQueueSnapshot(3, 2, 1, 4) }
        assertEquals(0.0, failures.count())

        sample(now.plusSeconds(5)) { error("Queue unavailable") }
        sample(now.plusSeconds(10)) { DeliveryQueueSnapshot(9, 8, 7, -1) }
        assertEquals(listOf(3.0, 2.0, 1.0, 4.0), depths())
        assertEquals(1_700_000_000.0, lastSuccess.value())
        assertEquals(2.0, failures.count())

        sample(now.plusSeconds(15)) { DeliveryQueueSnapshot(0, 1, 0, 0) }
        assertEquals(listOf(0.0, 1.0, 0.0, 0.0), depths())
        assertEquals(1_700_000_015.0, lastSuccess.value())
        assertEquals(2.0, failures.count())
    }

    private fun sample(at: Instant, result: () -> DeliveryQueueSnapshot) {
        val store = object : DeliveryQueueSnapshotStore {
            override fun load(now: Instant): DeliveryQueueSnapshot {
                assertEquals(at, now)
                return result()
            }
        }
        DeliveryQueueMetricsSampler(store, metrics, Clock.fixed(at, ZoneOffset.UTC)).sample()
    }

    private fun depths() = listOf("claimable", "scheduled", "leased", "stalled").map(::queueDepth)

    private fun queueDepth(state: String): Double = registry.get(DeliveryMetrics.QUEUE_DEPTH_METRIC)
        .tag(DeliveryMetrics.STATE_TAG, state)
        .gauge()
        .value()
}

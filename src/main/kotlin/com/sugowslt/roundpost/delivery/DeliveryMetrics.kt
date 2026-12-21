package com.sugowslt.roundpost.delivery

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

@Component
class DeliveryMetrics(
    private val registry: MeterRegistry,
) {
    private val claimedCounter = Counter.builder(CLAIMED_METRIC)
        .description("Number of webhook deliveries claimed by workers")
        .register(registry)

    private val processingTimers = DeliveryMetricOutcome.entries.associateWith { outcome ->
        Timer.builder(PROCESSING_METRIC)
            .description("Webhook delivery processing time and outcome count")
            .tag(OUTCOME_TAG, outcome.tagValue)
            .register(registry)
    }

    private val claimTimers = DeliveryClaimMetricOutcome.entries.associateWith { outcome ->
        Timer.builder(CLAIM_METRIC)
            .description("Webhook delivery queue claim query time")
            .tag(OUTCOME_TAG, outcome.tagValue)
            .register(registry)
    }

    private val queueDepths = DeliveryQueueMetricState.entries.associateWith { state ->
        AtomicLong(0).also { value ->
            Gauge.builder(QUEUE_DEPTH_METRIC, value) { it.get().toDouble() }
                .description("Last successfully sampled webhook delivery queue depth by state")
                .tag(STATE_TAG, state.tagValue)
                .register(registry)
        }
    }

    private val queueLastSuccessMillis = AtomicLong(0).also { value ->
        Gauge.builder(QUEUE_LAST_SUCCESS_METRIC, value) { it.get() / 1_000.0 }
            .description("Unix timestamp of the last valid queue snapshot, or zero before the first sample")
            .baseUnit("seconds")
            .register(registry)
    }

    private val queueSnapshotFailures = Counter.builder(QUEUE_SNAPSHOT_FAILURES_METRIC)
        .description("Number of failed webhook delivery queue samples")
        .register(registry)

    fun recordClaimed(count: Int) {
        require(count >= 0) { "claimed count must not be negative" }
        if (count > 0) {
            claimedCounter.increment(count.toDouble())
        }
    }

    fun startProcessing(): Timer.Sample = Timer.start(registry)

    fun recordProcessing(sample: Timer.Sample, outcome: DeliveryMetricOutcome) {
        sample.stop(processingTimers.getValue(outcome))
    }

    fun startClaim(): Timer.Sample = Timer.start(registry)

    fun recordClaim(sample: Timer.Sample, outcome: DeliveryClaimMetricOutcome) {
        sample.stop(claimTimers.getValue(outcome))
    }

    fun recordQueueSnapshot(snapshot: DeliveryQueueSnapshot, sampledAt: Instant) {
        require(snapshot.claimable >= 0) { "claimable queue depth must not be negative" }
        require(snapshot.scheduled >= 0) { "scheduled queue depth must not be negative" }
        require(snapshot.leased >= 0) { "leased queue depth must not be negative" }
        require(snapshot.stalled >= 0) { "stalled queue depth must not be negative" }

        val timestamp = sampledAt.toEpochMilli()
        queueDepths.getValue(DeliveryQueueMetricState.CLAIMABLE).set(snapshot.claimable)
        queueDepths.getValue(DeliveryQueueMetricState.SCHEDULED).set(snapshot.scheduled)
        queueDepths.getValue(DeliveryQueueMetricState.LEASED).set(snapshot.leased)
        queueDepths.getValue(DeliveryQueueMetricState.STALLED).set(snapshot.stalled)
        queueLastSuccessMillis.set(timestamp)
    }

    fun recordQueueSnapshotFailure() {
        queueSnapshotFailures.increment()
    }

    companion object {
        const val CLAIMED_METRIC = "roundpost.delivery.claimed"
        const val CLAIM_METRIC = "roundpost.delivery.claim"
        const val QUEUE_DEPTH_METRIC = "roundpost.delivery.queue.depth"
        const val QUEUE_LAST_SUCCESS_METRIC = "roundpost.delivery.queue.snapshot.last.success.timestamp"
        const val QUEUE_SNAPSHOT_FAILURES_METRIC = "roundpost.delivery.queue.snapshot.failures"
        const val PROCESSING_METRIC = "roundpost.delivery.processing"
        const val OUTCOME_TAG = "outcome"
        const val STATE_TAG = "state"
    }
}

enum class DeliveryClaimMetricOutcome(
    val tagValue: String,
) {
    SUCCEEDED("succeeded"),
    FAILED("failed"),
}

enum class DeliveryQueueMetricState(
    val tagValue: String,
) {
    CLAIMABLE("claimable"),
    SCHEDULED("scheduled"),
    LEASED("leased"),
    STALLED("stalled"),
}

enum class DeliveryMetricOutcome(
    val tagValue: String,
) {
    SUCCEEDED("succeeded"),
    RETRY_SCHEDULED("retry_scheduled"),
    FAILED("failed"),
    DEAD_LETTER("dead_letter"),
    LEASE_LOST("lease_lost"),
    PROCESSING_ERROR("processing_error"),
}

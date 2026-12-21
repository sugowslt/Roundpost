package com.sugowslt.roundpost.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.PortBinding
import com.github.dockerjava.api.model.Ports
import com.sugowslt.roundpost.delivery.DeliveryQueue
import com.sugowslt.roundpost.delivery.DeliveryResolution
import com.sugowslt.roundpost.delivery.JdbcDeliveryQueryStore
import com.sugowslt.roundpost.event.AcceptEventCommand
import com.sugowslt.roundpost.event.EventIntakeService
import com.sugowslt.roundpost.subscription.SubscriptionStore
import com.sugowslt.roundpost.subscription.WebhookSubscription
import org.mockito.Mockito.doAnswer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Testcontainers
@AutoConfigureMockMvc
@SpringBootTest(
    properties = [
        "roundpost.worker.enabled=false",
        "roundpost.security.operator-token=test-operator-token-that-is-not-secret",
    ],
)
class DeliverySnapshotIntegrationTest @Autowired constructor(
    private val subscriptions: SubscriptionStore,
    private val events: EventIntakeService,
    private val queue: DeliveryQueue,
    private val mockMvc: MockMvc,
    private val mapper: ObjectMapper,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class FixedTime {
        @Bean
        @Primary
        fun fixedClock(): Clock = Clock.fixed(Instant.parse("2026-09-11T23:59:59.999999999Z"), ZoneOffset.UTC)
    }

    @MockitoSpyBean
    private lateinit var store: JdbcDeliveryQueryStore

    @Test
    fun `상세 조회 중 전송이 끝나도 상태와 시도 이력은 같은 시점의 값이다`() {
        val now = Instant.now()
        subscriptions.save(
            WebhookSubscription(
                id = UUID.randomUUID(),
                name = "receiver",
                endpointUrl = "https://hooks.example.com/events",
                signingSecret = "signing-secret",
                eventTypes = mutableSetOf("order.created"),
                active = true,
                createdAt = now,
                updatedAt = now,
            ),
        )
        val event = events.accept(AcceptEventCommand("order.created", "snapshot", "{}"))
        val claim = queue.claim(1, Duration.ofSeconds(30), event.acceptedAt.plusSeconds(1)).single()

        // Commit the worker's transaction between the two SELECTs, without relying on timing.
        doAnswer { invocation ->
            val summary = invocation.callRealMethod()
            val completed = CompletableFuture.supplyAsync {
                queue.recordResult(claim, DeliveryResolution.Succeeded(204), claim.claimedAt.plusSeconds(1))
            }
            assertTrue(completed.get(10, TimeUnit.SECONDS))
            summary
        }.doCallRealMethod().`when`(store).findById(claim.id)

        fun detail() = mapper.readTree(
            mockMvc.perform(
                get("/api/v1/deliveries/${claim.id}")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer test-operator-token-that-is-not-secret"),
            ).andExpect(status().isOk).andReturn().response.contentAsByteArray,
        )

        val during = detail()
        assertEquals("PROCESSING", during["status"].asText())
        assertEquals(0, during["completedAttempts"].asInt())
        assertEquals(0, during["attempts"].size())

        val after = detail()
        assertEquals("SUCCEEDED", after["status"].asText())
        assertEquals(1, after["completedAttempts"].asInt())
        assertEquals(1, after["attempts"].size())
        assertEquals("SUCCEEDED", after["attempts"][0]["outcome"].asText())
    }

    @Test
    fun `나노초 단위로 접수한 이벤트도 재요청하면 같은 시각을 반환한다`() {
        fun submit() = mockMvc.perform(
            post("/api/v1/events/clock.sample")
                .header("Idempotency-Key", "clock-precision")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"),
        ).andExpect(status().isAccepted).andReturn().response

        val first = submit()
        val replay = submit()
        assertEquals("false", first.getHeader("Idempotency-Replayed"))
        assertEquals("true", replay.getHeader("Idempotency-Replayed"))
        val original = mapper.readTree(first.contentAsByteArray) as ObjectNode
        val repeated = mapper.readTree(replay.contentAsByteArray) as ObjectNode
        assertFalse(original.remove("replayed").asBoolean())
        assertTrue(repeated.remove("replayed").asBoolean())
        assertEquals(original["acceptedAt"], repeated["acceptedAt"])
        assertEquals("2026-09-11T23:59:59.999999Z", original["acceptedAt"].asText())
        assertEquals(original, repeated)
    }

    companion object {
        @Container
        @ServiceConnection
        @JvmField
        val postgres = PostgreSQLContainer("postgres:17-alpine")
            .withCreateContainerCmdModifier { command ->
                command.hostConfig?.withPortBindings(
                    PortBinding(Ports.Binding.bindIp("127.0.0.1"), ExposedPort(5432)),
                )
            }
    }
}

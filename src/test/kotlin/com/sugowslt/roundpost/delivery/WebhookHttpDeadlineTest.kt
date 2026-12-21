package com.sugowslt.roundpost.delivery

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.IOException
import java.net.InetSocketAddress
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WebhookHttpDeadlineTest {
    private val bodyStarted = CountDownLatch(1)
    private val finishBody = CountDownLatch(1)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val client = JavaWebhookHttpClient()
    private val executor = Executors.newSingleThreadExecutor()

    @BeforeEach
    fun startServer() {
        server.createContext("/events") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(200, 2)
                it.responseBody.write(1)
                it.responseBody.flush()
                bodyStarted.countDown()
                finishBody.await(15, TimeUnit.SECONDS)
            }
        }
        server.createContext("/healthy") { exchange ->
            exchange.use {
                it.requestBody.readAllBytes()
                it.sendResponseHeaders(204, -1)
            }
        }
        server.createContext("/disconnect") { it.close() }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        finishBody.countDown()
        executor.shutdownNow()
        server.stop(0)
    }

    @Test
    fun `응답 본문 대기 시간을 제한하고 같은 클라이언트로 다음 작업을 처리한다`() {
        val outcome = executor.submit<Throwable?> {
            runCatching { client.send(request("/events", 1)) }.exceptionOrNull()
        }

        assertTrue(bodyStarted.await(3, TimeUnit.SECONDS), "server never flushed the response headers")
        assertIs<HttpTimeoutException>(outcome.get(4, TimeUnit.SECONDS))
        finishBody.countDown()
        assertEquals(204, client.send(request("/healthy", 3)).statusCode)
    }

    @Test
    fun `응답 본문을 기다리는 스레드를 중단하면 호출자에게 인터럽트를 전달한다`() {
        val sender = AtomicReference<Thread>()
        val outcome = executor.submit<Throwable?> {
            sender.set(Thread.currentThread())
            runCatching { client.send(request("/events", 10)) }.exceptionOrNull()
        }

        assertTrue(bodyStarted.await(3, TimeUnit.SECONDS))
        sender.get().interrupt()
        assertIs<InterruptedException>(outcome.get(3, TimeUnit.SECONDS))
    }

    @Test
    fun `응답 전 연결이 끊기면 워커가 재시도할 수 있도록 IO 예외를 전달한다`() {
        assertFailsWith<IOException> { client.send(request("/disconnect", 3)) }
    }

    private fun request(path: String, timeoutSeconds: Long) = WebhookHttpRequest(
        endpointUrl = "http://127.0.0.1:${server.address.port}$path",
        payload = "{}",
        signature = "test",
        timestampSeconds = 0,
        deliveryId = "deadline",
        timeout = Duration.ofSeconds(timeoutSeconds),
    )
}

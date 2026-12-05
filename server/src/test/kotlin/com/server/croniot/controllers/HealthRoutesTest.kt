package com.server.croniot.controllers

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HealthRoutesTest {

    private fun health(databaseCheck: () -> Boolean) = testApplication {
        application { routing { get("/health") { HealthController(databaseCheck).health(call) } } }
        val response = client.get("/health")
        result = response.status to response.bodyAsText()
    }.let { result }

    private lateinit var result: Pair<HttpStatusCode, String>

    @Test
    fun `WHEN the database answers THEN health is 200 ok and says nothing else`() {
        val (status, body) = health { true }
        assertEquals(HttpStatusCode.OK, status)
        assertEquals("""{"status":"ok"}""", body)
    }

    @Test
    fun `WHEN the database check throws THEN health is 503 degraded without the error`() {
        val (status, body) = health { error("connection refused: jdbc:postgresql://db:5432/secret") }
        assertEquals(HttpStatusCode.ServiceUnavailable, status)
        assertEquals("""{"status":"degraded"}""", body)
    }

    @Test
    fun `WHEN the database check hangs THEN health answers 503 within the timeout`() {
        val started = System.nanoTime()
        val (status, _) = health { Thread.sleep(5_000); true }
        assertEquals(HttpStatusCode.ServiceUnavailable, status)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 4_000)
    }
}

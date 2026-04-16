package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.healthIntegrationTest
import com.klevar.invoicerecon.helpers.stubHealthChecker

/**
 * Integration tests for comprehensive health check endpoints.
 *
 * Tests /health, /health/db, and /health/ready using injected
 * HealthChecker implementations (stubs) to control service status.
 */
class HealthRoutesTest {

    private val json = Json { ignoreUnknownKeys = true }

    // --- GET /health ---

    @Nested
    inner class GetHealth {

        @Test
        fun `returns ok when all services are up`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, redisOk = true, natsStatus = "ok")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ok", body["status"]?.jsonPrimitive?.content)
            assertEquals("ok", body["db"]?.jsonPrimitive?.content)
            assertEquals("ok", body["redis"]?.jsonPrimitive?.content)
            assertEquals("ok", body["nats"]?.jsonPrimitive?.content)
        }

        @Test
        fun `returns degraded when DB is down`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = false, redisOk = true, natsStatus = "ok")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("degraded", body["status"]?.jsonPrimitive?.content)
            assertEquals("error", body["db"]?.jsonPrimitive?.content)
            assertEquals("ok", body["redis"]?.jsonPrimitive?.content)
            assertEquals("ok", body["nats"]?.jsonPrimitive?.content)
        }

        @Test
        fun `returns degraded when Redis is down`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, redisOk = false, natsStatus = "ok")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("degraded", body["status"]?.jsonPrimitive?.content)
            assertEquals("ok", body["db"]?.jsonPrimitive?.content)
            assertEquals("error", body["redis"]?.jsonPrimitive?.content)
        }

        @Test
        fun `shows disabled for NATS when not enabled`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, redisOk = true, natsStatus = "disabled")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ok", body["status"]?.jsonPrimitive?.content)
            assertEquals("disabled", body["nats"]?.jsonPrimitive?.content)
        }

        @Test
        fun `shows disabled for Redis when not configured`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, redisOk = true, natsStatus = "ok", redisStatus = "disabled")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ok", body["status"]?.jsonPrimitive?.content)
            assertEquals("disabled", body["redis"]?.jsonPrimitive?.content)
        }

        @Test
        fun `returns degraded when multiple services down`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = false, redisOk = false, natsStatus = "error")
        ) { client ->
            val response = client.get("/health")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("degraded", body["status"]?.jsonPrimitive?.content)
            assertEquals("error", body["db"]?.jsonPrimitive?.content)
            assertEquals("error", body["redis"]?.jsonPrimitive?.content)
            assertEquals("error", body["nats"]?.jsonPrimitive?.content)
        }

        @Test
        fun `response is valid JSON with content-type application json`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, redisOk = true, natsStatus = "ok")
        ) { client ->
            val response = client.get("/health")
            assertTrue(
                response.contentType()?.match(ContentType.Application.Json) == true,
                "Expected application/json content type"
            )
        }
    }

    // --- GET /health/db ---

    @Nested
    inner class GetHealthDb {

        @Test
        fun `returns ok with current migrations`() = healthIntegrationTest(
            checker = stubHealthChecker(
                dbOk = true,
                migrationsCurrentFlag = true,
                pendingCount = 0,
                currentVersion = "V010"
            )
        ) { client ->
            val response = client.get("/health/db")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ok", body["status"]?.jsonPrimitive?.content)
            assertEquals("current", body["migrations"]?.jsonPrimitive?.content)
            assertEquals("V010", body["version"]?.jsonPrimitive?.content)
        }

        @Test
        fun `returns ok with pending migrations`() = healthIntegrationTest(
            checker = stubHealthChecker(
                dbOk = true,
                migrationsCurrentFlag = false,
                pendingCount = 3,
                currentVersion = "V007"
            )
        ) { client ->
            val response = client.get("/health/db")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ok", body["status"]?.jsonPrimitive?.content)
            assertEquals("pending 3", body["migrations"]?.jsonPrimitive?.content)
            assertEquals("V007", body["version"]?.jsonPrimitive?.content)
        }

        @Test
        fun `returns error when DB is unreachable`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = false)
        ) { client ->
            val response = client.get("/health/db")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("error", body["status"]?.jsonPrimitive?.content)
        }
    }

    // --- GET /health/ready ---

    @Nested
    inner class GetHealthReady {

        @Test
        fun `returns ready when DB connected and migrations current`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, migrationsCurrentFlag = true)
        ) { client ->
            val response = client.get("/health/ready")
            assertEquals(HttpStatusCode.OK, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("ready", body["status"]?.jsonPrimitive?.content)
            assertTrue(body["db"]?.jsonPrimitive?.boolean == true)
            assertTrue(body["migrations_current"]?.jsonPrimitive?.boolean == true)
        }

        @Test
        fun `returns not_ready when DB is down`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = false, migrationsCurrentFlag = true)
        ) { client ->
            val response = client.get("/health/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("not_ready", body["status"]?.jsonPrimitive?.content)
            assertFalse(body["db"]?.jsonPrimitive?.boolean == true)
        }

        @Test
        fun `returns not_ready when migrations pending`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = true, migrationsCurrentFlag = false)
        ) { client ->
            val response = client.get("/health/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("not_ready", body["status"]?.jsonPrimitive?.content)
            assertTrue(body["db"]?.jsonPrimitive?.boolean == true)
            assertFalse(body["migrations_current"]?.jsonPrimitive?.boolean == true)
        }

        @Test
        fun `returns not_ready when both DB down and migrations pending`() = healthIntegrationTest(
            checker = stubHealthChecker(dbOk = false, migrationsCurrentFlag = false)
        ) { client ->
            val response = client.get("/health/ready")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)

            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("not_ready", body["status"]?.jsonPrimitive?.content)
            assertFalse(body["db"]?.jsonPrimitive?.boolean == true)
            assertFalse(body["migrations_current"]?.jsonPrimitive?.boolean == true)
        }
    }

    // --- No auth required ---

    @Test
    fun `health endpoints do not require authentication`() = healthIntegrationTest(
        checker = stubHealthChecker(dbOk = true, redisOk = true, natsStatus = "ok")
    ) { client ->
        // No X-API-Key header — should still return 200
        val healthResponse = client.get("/health")
        assertEquals(HttpStatusCode.OK, healthResponse.status)

        val dbResponse = client.get("/health/db")
        assertEquals(HttpStatusCode.OK, dbResponse.status)

        val readyResponse = client.get("/health/ready")
        assertEquals(HttpStatusCode.OK, readyResponse.status)
    }
}

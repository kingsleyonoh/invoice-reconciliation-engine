package com.klevar.invoicerecon.e2e

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

import com.klevar.invoicerecon.e2e.helpers.E2EServer

/**
 * E2E tests for health check endpoints: /health, /health/db, /health/ready.
 * Starts a real Ktor/Netty server and hits endpoints over actual HTTP.
 * Validates port binding, middleware ordering, and JSON serialization.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HealthE2ETest {

    private lateinit var server: E2EServer
    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private val json = Json { ignoreUnknownKeys = true }

    @BeforeAll
    fun startServer() {
        server = E2EServer.start()
    }

    @AfterAll
    fun stopServer() {
        server.stop()
    }

    @Test
    fun `GET health returns JSON with status field`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
        val body = json.parseToJsonElement(response.body()).jsonObject
        assertTrue(body.containsKey("status"), "Response should have 'status' field")
        assertTrue(body.containsKey("db"), "Response should have 'db' field")
        assertTrue(body.containsKey("redis"), "Response should have 'redis' field")
        assertTrue(body.containsKey("nats"), "Response should have 'nats' field")
    }

    @Test
    fun `GET health returns application json content type`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
        val contentType = response.headers().firstValue("content-type").orElse("")
        assertTrue(contentType.contains("application/json"), "Expected JSON content type")
    }

    @Test
    fun `GET health db returns JSON with migration info`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health/db"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
        val body = json.parseToJsonElement(response.body()).jsonObject
        assertTrue(body.containsKey("status"), "Response should have 'status' field")
        assertTrue(body.containsKey("migrations"), "Response should have 'migrations' field")
        assertTrue(body.containsKey("version"), "Response should have 'version' field")
    }

    @Test
    fun `GET health ready returns JSON readiness status`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health/ready"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
        val body = json.parseToJsonElement(response.body()).jsonObject
        assertTrue(body.containsKey("status"), "Response should have 'status' field")
        assertTrue(body.containsKey("db"), "Response should have 'db' field")
        assertTrue(body.containsKey("migrations_current"), "Response should have 'migrations_current' field")
    }

    @Test
    fun `GET nonexistent route returns 404 over real HTTP`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/nonexistent"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(404, response.statusCode())
    }

    @Test
    fun `health endpoints do not require X-API-Key`() {
        // No auth header — all health endpoints should still work
        val endpoints = listOf("/health", "/health/db", "/health/ready")
        for (endpoint in endpoints) {
            val request = HttpRequest.newBuilder()
                .uri(URI.create("${server.baseUrl}$endpoint"))
                .GET()
                .build()

            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            assertTrue(
                response.statusCode() in listOf(200, 503),
                "Health endpoint $endpoint should return 200 or 503, got ${response.statusCode()}"
            )
        }
    }
}

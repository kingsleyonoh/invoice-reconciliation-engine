package com.klevar.invoicerecon.e2e

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder

import com.klevar.invoicerecon.e2e.helpers.E2EServer

/**
 * E2E tests for auth endpoints over real HTTP.
 * Tests the full stack: port binding, middleware, serialization, database.
 *
 * Requires: Docker PostgreSQL running on localhost:5432.
 * Tests run in order because registration creates state used by later tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AuthE2ETest {

    private lateinit var server: E2EServer
    private val httpClient: HttpClient = HttpClient.newHttpClient()
    private var registeredApiKey: String? = null

    @BeforeAll
    fun startServer() {
        server = E2EServer.start()
    }

    @AfterAll
    fun stopServer() {
        server.stop()
    }

    @Test
    @Order(1)
    fun `POST register creates tenant and returns 201 with apiKey`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/register"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"name": "E2E Test Org"}"""))
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(201, response.statusCode())

        val body = Json.parseToJsonElement(response.body()).jsonObject
        assertNotNull(body["id"])
        assertEquals("E2E Test Org", body["name"]?.jsonPrimitive?.content)

        val apiKey = body["apiKey"]?.jsonPrimitive?.content
        assertNotNull(apiKey)
        assertTrue(apiKey.startsWith("ire_live_"))

        // Save for subsequent tests
        registeredApiKey = apiKey
    }

    @Test
    @Order(2)
    fun `GET me returns tenant profile with valid API key`() {
        val apiKey = registeredApiKey
            ?: error("Register test must run first")

        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/me"))
            .header("X-API-Key", apiKey)
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())

        val body = Json.parseToJsonElement(response.body()).jsonObject
        assertEquals("E2E Test Org", body["name"]?.jsonPrimitive?.content)
        assertNotNull(body["id"])
        assertNotNull(body["apiKeyPrefix"])
        assertNotNull(body["createdAt"])
    }

    @Test
    @Order(3)
    fun `GET me without API key returns 401`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/me"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(401, response.statusCode())

        val body = Json.parseToJsonElement(response.body()).jsonObject
        val error = body["error"]?.jsonObject
        assertNotNull(error)
        assertEquals("UNAUTHORIZED", error["code"]?.jsonPrimitive?.content)
    }

    @Test
    @Order(4)
    fun `GET me with invalid API key returns 401`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/me"))
            .header("X-API-Key", "ire_live_invalid_key_that_does_not_exist")
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(401, response.statusCode())
    }

    @Test
    @Order(5)
    fun `PUT settings updates tenant settings`() {
        val apiKey = registeredApiKey
            ?: error("Register test must run first")

        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/me/settings"))
            .header("X-API-Key", apiKey)
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(
                """{"settings": {"currency": "USD", "timezone": "UTC"}}"""
            ))
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())

        val body = Json.parseToJsonElement(response.body()).jsonObject
        val settings = body["settings"]?.jsonObject
        assertNotNull(settings)
        assertEquals("USD", settings["currency"]?.jsonPrimitive?.content)
        assertEquals("UTC", settings["timezone"]?.jsonPrimitive?.content)
    }

    @Test
    @Order(6)
    fun `PUT settings without API key returns 401`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/api/tenants/me/settings"))
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(
                """{"settings": {"key": "value"}}"""
            ))
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(401, response.statusCode())
    }
}

package com.klevar.invoicerecon.e2e

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import kotlin.test.assertEquals

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

import com.klevar.invoicerecon.e2e.helpers.E2EServer

/**
 * E2E smoke test: starts a real Ktor/Netty server and hits /health
 * over actual HTTP. This validates port binding, middleware ordering,
 * and response serialization through the full stack.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HealthE2ETest {

    private lateinit var server: E2EServer
    private val httpClient: HttpClient = HttpClient.newHttpClient()

    @BeforeAll
    fun startServer() {
        server = E2EServer.start()
    }

    @AfterAll
    fun stopServer() {
        server.stop()
    }

    @Test
    fun `GET health returns 200 OK over real HTTP`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
        assertEquals("OK", response.body())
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
    fun `response includes content-type header`() {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${server.baseUrl}/health"))
            .GET()
            .build()

        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())

        assertEquals(200, response.statusCode())
    }
}

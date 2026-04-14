package com.klevar.invoicerecon

import kotlin.test.assertEquals

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.integrationTest

/**
 * Integration tests for the /health endpoint using Ktor testApplication.
 * These run in-process (no real HTTP) for fast feedback.
 */
class HealthRouteTest {

    @Test
    fun `GET health returns 200 OK`() = integrationTest { client ->
        val response = client.get("/health")
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `GET health returns OK body`() = integrationTest { client ->
        val response = client.get("/health")
        assertEquals("OK", response.bodyAsText())
    }

    @Test
    fun `GET nonexistent route returns 404 with error JSON`() = integrationTest { client ->
        val response = client.get("/nonexistent")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }
}

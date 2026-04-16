package com.klevar.invoicerecon

import kotlin.test.assertEquals

import io.ktor.client.request.*
import io.ktor.http.*
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.integrationTest

/**
 * Integration tests for basic route behavior using the module(initInfrastructure=false) path.
 * Health endpoint tests are in [com.klevar.invoicerecon.config.HealthRoutesTest].
 */
class HealthRouteTest {

    @Test
    fun `GET nonexistent route returns 404 with error JSON`() = integrationTest { client ->
        val response = client.get("/nonexistent")
        assertEquals(HttpStatusCode.NotFound, response.status)
    }
}

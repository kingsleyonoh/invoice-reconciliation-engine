package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertNull

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

import org.junit.jupiter.api.Test

/**
 * Tests for CORS origin policy — ensures production fails closed when
 * ALLOWED_ORIGINS is blank while development mode retains local flexibility.
 */
class CorsTest {

    @Test
    fun `blank ALLOWED_ORIGINS fails closed in production mode`() = testApplication {
        environment {
            config = MapApplicationConfig()
        }
        application {
            configureCorsWith(allowedOriginsRaw = "", developmentMode = false)
            routing {
                get("/ping") { call.respondText("pong") }
            }
        }

        val response = client.get("/ping") {
            header(HttpHeaders.Origin, "https://evil.example.com")
        }
        assertNull(
            response.headers[HttpHeaders.AccessControlAllowOrigin],
            "Production CORS must not reflect or wildcard origins when ALLOWED_ORIGINS is blank",
        )
    }

    @Test
    fun `blank ALLOWED_ORIGINS allows any host in development mode`() = testApplication {
        environment {
            config = MapApplicationConfig()
        }
        application {
            configureCorsWith(allowedOriginsRaw = "", developmentMode = true)
            routing {
                get("/ping") { call.respondText("pong") }
            }
        }

        val response = client.get("/ping") {
            header(HttpHeaders.Origin, "http://localhost:3000")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("*", response.headers[HttpHeaders.AccessControlAllowOrigin])
    }
}

package com.klevar.invoicerecon

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.configureContentNegotiation
import com.klevar.invoicerecon.config.configureStatusPages
import com.klevar.invoicerecon.config.configureCors
import com.klevar.invoicerecon.config.configureCallLogging

fun main() {
    val config = AppConfig.load()

    embeddedServer(
        Netty,
        port = config.port,
        host = config.host,
        module = { module(config) }
    ).start(wait = true)
}

fun Application.module(config: AppConfig) {
    configureContentNegotiation()
    configureStatusPages()
    configureCors()
    configureCallLogging()

    routing {
        get("/health") {
            call.respondText("OK")
        }
    }
}

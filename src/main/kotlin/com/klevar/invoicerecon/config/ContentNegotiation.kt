package com.klevar.invoicerecon.config

import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*

import kotlinx.serialization.json.Json

val appJson = Json {
    prettyPrint = false
    isLenient = false
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

fun Application.configureContentNegotiation() {
    install(ContentNegotiation) {
        json(appJson)
    }
}

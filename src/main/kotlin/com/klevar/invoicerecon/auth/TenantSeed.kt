package com.klevar.invoicerecon.auth

import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.AppConfig

private val logger = LoggerFactory.getLogger("TenantSeed")

/**
 * Auto-seeds a default tenant on first startup if no tenants exist.
 * Idempotent: if tenants already exist, logs "Already initialized."
 *
 * Generates an API key with ire_live_ prefix and prints it to stdout
 * so it is visible in docker logs.
 */
fun seedDefaultTenant(config: AppConfig) {
    val tenantCount = transaction {
        TenantTable.selectAll().count()
    }

    if (tenantCount > 0L) {
        logger.info("Already initialized. {} tenant(s) exist.", tenantCount)
        println("Already initialized.")
        return
    }

    val apiKey = generateApiKey()
    val hash = hashApiKey(apiKey)
    val prefix = apiKey.take(8)

    transaction {
        TenantTable.insert {
            it[name] = config.defaultTenantName
            it[apiKeyHash] = hash
            it[apiKeyPrefix] = prefix
        }
    }

    logger.info("Default tenant created: name={} prefix={}", config.defaultTenantName, prefix)

    println("====================================")
    println("  First-run setup complete!")
    println("  Your API Key: $apiKey")
    println("  Use this in the X-API-Key header for all requests.")
    println("====================================")
}

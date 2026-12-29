package com.klevar.invoicerecon.config

import org.slf4j.LoggerFactory

/**
 * Startup validation for [AppConfig].
 *
 * Validates required fields, URL formats, and numeric thresholds.
 * Throws [IllegalStateException] with a clear message on the first failure.
 * Also provides a redacted summary for safe logging.
 */
object ConfigValidator {

    private val logger = LoggerFactory.getLogger(ConfigValidator::class.java)

    /**
     * Validates the config and throws [IllegalStateException] if any
     * required field is missing or any value is out of range.
     */
    fun validate(config: AppConfig) {
        val errors = mutableListOf<String>()

        // Required fields
        if (config.databaseUrl.isBlank()) {
            errors.add("DATABASE_URL is required but was blank")
        }
        if (config.databaseUser.isBlank()) {
            errors.add("DATABASE_USER is required but was blank")
        }
        if (config.databasePassword.isBlank()) {
            errors.add("DATABASE_PASSWORD is required but was blank")
        }

        // URL format validation
        if (config.databaseUrl.isNotBlank() && !config.databaseUrl.startsWith("jdbc:")) {
            errors.add("DATABASE_URL must start with 'jdbc:' (got: ${config.databaseUrl.take(20)}...)")
        }
        if (config.redisUrl.isNotBlank() && !config.redisUrl.startsWith("redis")) {
            errors.add("REDIS_URL must start with 'redis://' or 'rediss://' (got: ${config.redisUrl.take(20)}...)")
        }

        // Numeric thresholds
        if (config.port < 0) {
            errors.add("PORT must be >= 0 (got: ${config.port})")
        }
        if (config.amountTolerancePercent < 0) {
            errors.add("AMOUNT_TOLERANCE_PERCENT must be >= 0 (got: ${config.amountTolerancePercent})")
        }
        if (config.quantityTolerancePercent < 0) {
            errors.add("QUANTITY_TOLERANCE_PERCENT must be >= 0 (got: ${config.quantityTolerancePercent})")
        }
        if (config.matchConfidenceAutoApprove < 0 || config.matchConfidenceAutoApprove > 1) {
            errors.add("MATCH_CONFIDENCE_AUTO_APPROVE must be between 0 and 1 (got: ${config.matchConfidenceAutoApprove})")
        }
        if (config.matchConfidenceReview < 0 || config.matchConfidenceReview > 1) {
            errors.add("MATCH_CONFIDENCE_REVIEW must be between 0 and 1 (got: ${config.matchConfidenceReview})")
        }
        if (config.databaseMaxPoolSize < 1) {
            errors.add("DATABASE_MAX_POOL_SIZE must be >= 1 (got: ${config.databaseMaxPoolSize})")
        }
        if (config.matchingScheduleMinutes < 1) {
            errors.add("MATCHING_SCHEDULE_MINUTES must be >= 1 (got: ${config.matchingScheduleMinutes})")
        }
        if (config.approvalExpiryHours < 1) {
            errors.add("APPROVAL_EXPIRY_HOURS must be >= 1 (got: ${config.approvalExpiryHours})")
        }

        // Enabled ecosystem integrations must specify a base URL
        if (config.notificationHubEnabled && config.notificationHubUrl.isBlank()) {
            errors.add("NOTIFICATION_HUB_URL is required when NOTIFICATION_HUB_ENABLED=true")
        }
        if (config.workflowEngineEnabled && config.workflowEngineUrl.isBlank()) {
            errors.add("WORKFLOW_ENGINE_URL is required when WORKFLOW_ENGINE_ENABLED=true")
        }
        if (config.reconEngineEnabled && config.reconEngineUrl.isBlank()) {
            errors.add("RECON_ENGINE_URL is required when RECON_ENGINE_ENABLED=true")
        }
        if (config.ragPlatformEnabled && config.ragPlatformUrl.isBlank()) {
            errors.add("RAG_PLATFORM_URL is required when RAG_PLATFORM_ENABLED=true")
        }

        if (errors.isNotEmpty()) {
            val message = "Configuration validation failed:\n" + errors.joinToString("\n") { "  - $it" }
            throw IllegalStateException(message)
        }
    }

    /**
     * Logs the config with secrets redacted.
     * Passwords are fully masked, API keys show first 4 chars.
     */
    fun logConfig(config: AppConfig) {
        logger.info("Loaded configuration:\n{}", redactedSummary(config))
    }

    /**
     * Returns a human-readable summary of the config with secrets redacted.
     */
    fun redactedSummary(config: AppConfig): String {
        return buildString {
            appendLine("  Server:")
            appendLine("    PORT=${config.port}")
            appendLine("    HOST=${config.host}")
            appendLine("    LOG_LEVEL=${config.logLevel}")
            appendLine("  Database:")
            appendLine("    DATABASE_URL=${config.databaseUrl}")
            appendLine("    DATABASE_USER=${config.databaseUser}")
            appendLine("    DATABASE_PASSWORD=****")
            appendLine("    DATABASE_MAX_POOL_SIZE=${config.databaseMaxPoolSize}")
            appendLine("  Redis:")
            appendLine("    REDIS_URL=${config.redisUrl}")
            appendLine("    REDIS_PASSWORD=${redactSecret(config.redisPassword)}")
            appendLine("  NATS:")
            appendLine("    NATS_URL=${config.natsUrl}")
            appendLine("    NATS_ENABLED=${config.natsEnabled}")
            appendLine("  Matching:")
            appendLine("    MATCH_CONFIDENCE_AUTO_APPROVE=${config.matchConfidenceAutoApprove}")
            appendLine("    MATCH_CONFIDENCE_REVIEW=${config.matchConfidenceReview}")
            appendLine("    AMOUNT_TOLERANCE_PERCENT=${config.amountTolerancePercent}")
            appendLine("    QUANTITY_TOLERANCE_PERCENT=${config.quantityTolerancePercent}")
            appendLine("  Ecosystem:")
            appendLine("    NOTIFICATION_HUB_ENABLED=${config.notificationHubEnabled}")
            appendLine("    NOTIFICATION_HUB_API_KEY=${redactApiKey(config.notificationHubApiKey)}")
            appendLine("    WORKFLOW_ENGINE_ENABLED=${config.workflowEngineEnabled}")
            appendLine("    WORKFLOW_ENGINE_API_KEY=${redactApiKey(config.workflowEngineApiKey)}")
            appendLine("    RECON_ENGINE_ENABLED=${config.reconEngineEnabled}")
            appendLine("    RECON_ENGINE_API_KEY=${redactApiKey(config.reconEngineApiKey)}")
            appendLine("    RAG_PLATFORM_ENABLED=${config.ragPlatformEnabled}")
            appendLine("    RAG_PLATFORM_API_KEY=${redactApiKey(config.ragPlatformApiKey)}")
            appendLine("    WEBHOOK_HANDLER_SECRET=${redactSecret(config.webhookHandlerSecret)}")
        }
    }

    private fun redactSecret(value: String): String {
        return if (value.isBlank()) "(empty)" else "****"
    }

    private fun redactApiKey(value: String): String {
        return when {
            value.isBlank() -> "(empty)"
            value.length <= 4 -> "****"
            else -> "${value.take(4)}****"
        }
    }
}

package com.klevar.invoicerecon.config

/**
 * Central configuration loaded from environment variables.
 * All config reads happen once at startup — no repeated System.getenv() calls.
 */
data class AppConfig(
    // Server
    val port: Int,
    val host: String,
    val logLevel: String,
    val allowedOrigins: String,

    // Database
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val databaseMaxPoolSize: Int,

    // Redis
    val redisUrl: String,
    val redisPassword: String,

    // NATS
    val natsUrl: String,
    val natsEnabled: Boolean,

    // Tenant
    val selfRegistrationEnabled: Boolean,
    val defaultTenantName: String,

    // Matching thresholds
    val matchConfidenceAutoApprove: Double,
    val matchConfidenceReview: Double,
    val amountTolerancePercent: Double,
    val quantityTolerancePercent: Double,
    val dateToleranceDays: Int,
    val poLookupDays: Int,

    // Discrepancy thresholds (integer cents)
    val highSeverityThresholdCents: Long,
    val criticalSeverityThresholdCents: Long,

    // Approval
    val approvalExpiryHours: Int,
    val autoApproveBelowCents: Long,

    // Ecosystem — Notification Hub
    val notificationHubEnabled: Boolean,
    val notificationHubUrl: String,
    val notificationHubApiKey: String,

    // Ecosystem — Workflow Engine
    val workflowEngineEnabled: Boolean,
    val workflowEngineUrl: String,
    val workflowEngineApiKey: String,
    val workflowApprovalId: String,
    val workflowEscalationId: String,

    // Ecosystem — Recon Engine
    val reconEngineEnabled: Boolean,
    val reconEngineUrl: String,
    val reconEngineApiKey: String,
    val reconInvoiceSourceId: String,
    val reconPoSourceId: String,

    // Ecosystem — RAG Platform
    val ragPlatformEnabled: Boolean,
    val ragPlatformUrl: String,
    val ragPlatformApiKey: String,

    // Webhook Handler
    val webhookHandlerSecret: String,

    // Scheduler
    val matchingScheduleMinutes: Int,
    val agingAlertCron: String,
    val reconFeedCron: String,
    val ragFeedCron: String,
) {
    companion object {
        fun load(): AppConfig {
            return AppConfig(
                // Server
                port = env("PORT", "8080").toInt(),
                host = env("HOST", "0.0.0.0"),
                logLevel = env("LOG_LEVEL", "INFO"),
                allowedOrigins = env("ALLOWED_ORIGINS", ""),

                // Database
                databaseUrl = envRequired("DATABASE_URL"),
                databaseUser = envRequired("DATABASE_USER"),
                databasePassword = envRequired("DATABASE_PASSWORD"),
                databaseMaxPoolSize = env("DATABASE_MAX_POOL_SIZE", "20").toInt(),

                // Redis
                redisUrl = env("REDIS_URL", "redis://localhost:6379"),
                redisPassword = env("REDIS_PASSWORD", ""),

                // NATS
                natsUrl = env("NATS_URL", "nats://localhost:4222"),
                natsEnabled = env("NATS_ENABLED", "false").toBoolean(),

                // Tenant
                selfRegistrationEnabled = env("SELF_REGISTRATION_ENABLED", "true").toBoolean(),
                defaultTenantName = env("DEFAULT_TENANT_NAME", "Default"),

                // Matching thresholds
                matchConfidenceAutoApprove = env("MATCH_CONFIDENCE_AUTO_APPROVE", "0.95").toDouble(),
                matchConfidenceReview = env("MATCH_CONFIDENCE_REVIEW", "0.70").toDouble(),
                amountTolerancePercent = env("AMOUNT_TOLERANCE_PERCENT", "0.005").toDouble(),
                quantityTolerancePercent = env("QUANTITY_TOLERANCE_PERCENT", "0.02").toDouble(),
                dateToleranceDays = env("DATE_TOLERANCE_DAYS", "3").toInt(),
                poLookupDays = env("PO_LOOKUP_DAYS", "90").toInt(),

                // Discrepancy thresholds
                highSeverityThresholdCents = env("HIGH_SEVERITY_THRESHOLD_CENTS", "100000").toLong(),
                criticalSeverityThresholdCents = env("CRITICAL_SEVERITY_THRESHOLD_CENTS", "1000000").toLong(),

                // Approval
                approvalExpiryHours = env("APPROVAL_EXPIRY_HOURS", "168").toInt(),
                autoApproveBelowCents = env("AUTO_APPROVE_BELOW_CENTS", "10000").toLong(),

                // Ecosystem — Notification Hub
                notificationHubEnabled = env("NOTIFICATION_HUB_ENABLED", "false").toBoolean(),
                notificationHubUrl = env("NOTIFICATION_HUB_URL", ""),
                notificationHubApiKey = env("NOTIFICATION_HUB_API_KEY", ""),

                // Ecosystem — Workflow Engine
                workflowEngineEnabled = env("WORKFLOW_ENGINE_ENABLED", "false").toBoolean(),
                workflowEngineUrl = env("WORKFLOW_ENGINE_URL", ""),
                workflowEngineApiKey = env("WORKFLOW_ENGINE_API_KEY", ""),
                workflowApprovalId = env("WORKFLOW_APPROVAL_ID", ""),
                workflowEscalationId = env("WORKFLOW_ESCALATION_ID", ""),

                // Ecosystem — Recon Engine
                reconEngineEnabled = env("RECON_ENGINE_ENABLED", "false").toBoolean(),
                reconEngineUrl = env("RECON_ENGINE_URL", ""),
                reconEngineApiKey = env("RECON_ENGINE_API_KEY", ""),
                reconInvoiceSourceId = env("RECON_INVOICE_SOURCE_ID", ""),
                reconPoSourceId = env("RECON_PO_SOURCE_ID", ""),

                // Ecosystem — RAG Platform
                ragPlatformEnabled = env("RAG_PLATFORM_ENABLED", "false").toBoolean(),
                ragPlatformUrl = env("RAG_PLATFORM_URL", ""),
                ragPlatformApiKey = env("RAG_PLATFORM_API_KEY", ""),

                // Webhook Handler
                webhookHandlerSecret = env("WEBHOOK_HANDLER_SECRET", ""),

                // Scheduler
                matchingScheduleMinutes = env("MATCHING_SCHEDULE_MINUTES", "30").toInt(),
                agingAlertCron = env("AGING_ALERT_CRON", "0 8 * * *"),
                reconFeedCron = env("RECON_FEED_CRON", "0 2 * * *"),
                ragFeedCron = env("RAG_FEED_CRON", "0 3 * * *"),
            )
        }

        private fun env(key: String, default: String): String =
            System.getenv(key) ?: default

        private fun envRequired(key: String): String =
            System.getenv(key)
                ?: throw IllegalStateException("Required environment variable '$key' is not set")
    }
}

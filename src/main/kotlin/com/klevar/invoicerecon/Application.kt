package com.klevar.invoicerecon

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.routing.*

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.auth.configureRateLimiting
import com.klevar.invoicerecon.auth.configureTenantAuth
import com.klevar.invoicerecon.auth.seedDefaultTenant
import com.klevar.invoicerecon.auth.tenantRoutes
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.ConfigValidator
import com.klevar.invoicerecon.config.DatabaseConfig
import com.klevar.invoicerecon.config.DefaultHealthChecker
import com.klevar.invoicerecon.config.NatsConfig
import com.klevar.invoicerecon.config.RedisConfig
import com.klevar.invoicerecon.config.configureCallLogging
import com.klevar.invoicerecon.config.configureContentNegotiation
import com.klevar.invoicerecon.config.configureCors
import com.klevar.invoicerecon.config.configureRequestId
import com.klevar.invoicerecon.config.configureStatusPages
import com.klevar.invoicerecon.config.healthRoutes
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderService
import com.klevar.invoicerecon.purchaseorder.purchaseOrderRoutes
import com.klevar.invoicerecon.receipt.GoodsReceiptService
import com.klevar.invoicerecon.receipt.goodsReceiptRoutes
import com.klevar.invoicerecon.invoice.InvoiceService
import com.klevar.invoicerecon.invoice.VendorResolver
import com.klevar.invoicerecon.invoice.invoiceRoutes
import com.klevar.invoicerecon.invoice.webhookHandlerRoutes
import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.approval.approvalRoutes
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.discrepancyRoutes
import com.klevar.invoicerecon.ecosystem.EcosystemModule
import com.klevar.invoicerecon.matching.MatchingEngine
import com.klevar.invoicerecon.matching.matchingRoutes
import com.klevar.invoicerecon.reporting.reportRoutes
import com.klevar.invoicerecon.scheduler.AgingAlertJob
import com.klevar.invoicerecon.scheduler.ApprovalExpiryJob
import com.klevar.invoicerecon.scheduler.MatchingJob
import com.klevar.invoicerecon.scheduler.RagFeedJob
import com.klevar.invoicerecon.scheduler.ReconFeedJob
import com.klevar.invoicerecon.scheduler.SchedulerModule
import com.klevar.invoicerecon.scheduler.StaleRunCleanupJob
import com.klevar.invoicerecon.stats.statsRoutes
import com.klevar.invoicerecon.vendor.VendorService
import com.klevar.invoicerecon.vendor.vendorRoutes

private val logger = LoggerFactory.getLogger("Application")

fun main() {
    val config = AppConfig.load()
    ConfigValidator.validate(config)
    ConfigValidator.logConfig(config)

    embeddedServer(
        Netty,
        port = config.port,
        host = config.host,
        module = { module(config) }
    ).start(wait = true)
}

/**
 * Main Ktor module. Configures plugins, initializes infrastructure,
 * and registers routes.
 *
 * @param config Application configuration
 * @param initInfrastructure Whether to initialize DB, Redis, NATS connections.
 *   Set to false in test mode when using in-process test client without real services.
 */
fun Application.module(config: AppConfig, initInfrastructure: Boolean = true) {
    configureRequestId()
    configureContentNegotiation()
    configureStatusPages()
    configureCors(config)
    configureCallLogging()

    var ecosystemModule: EcosystemModule? = null

    if (initInfrastructure) {
        val dbConfig = DatabaseConfig.init(config)
        val redisConfig = RedisConfig.init(config)
        val natsConfig = NatsConfig.init(config)

        // Auto-seed default tenant on first startup (after DB init, before routes)
        seedDefaultTenant(config)

        // Ecosystem clients (HTTP + NATS publishers)
        ecosystemModule = EcosystemModule.init(config, natsConfig)

        // Health checks use real infrastructure
        val healthChecker = DefaultHealthChecker(
            dataSource = dbConfig.dataSource,
            redisConfig = redisConfig,
            natsConfig = natsConfig,
            appConfig = config,
        )
        healthRoutes(healthChecker)

        // Scheduler (background jobs)
        val scheduler = SchedulerModule()
        scheduler.start()

        // Services used by the scheduled matching job. Same instances are
        // used by the request-scoped matching engine below so persistence
        // and approval routing behaviour are consistent.
        val scheduledDiscrepancyService = DiscrepancyService(
            notificationClient = ecosystemModule.notificationClient,
            natsPublisher = ecosystemModule.natsPublisher,
        )
        val scheduledApprovalService = ApprovalService(
            config = config,
            discrepancyService = scheduledDiscrepancyService,
            workflowClient = ecosystemModule.workflowClient,
            notificationClient = ecosystemModule.notificationClient,
        )
        val matchingJobEngine = MatchingEngine(
            natsPublisher = ecosystemModule.natsPublisher,
            notificationClient = ecosystemModule.notificationClient,
            discrepancyService = scheduledDiscrepancyService,
            approvalService = scheduledApprovalService,
        )
        val matchingJob = MatchingJob(matchingJobEngine)
        scheduler.scheduleAtFixedRate(
            "scheduled_matching",
            config.matchingScheduleMinutes.toLong() * 60_000L,
        ) { matchingJob.execute() }

        val agingAlertJob = AgingAlertJob(ecosystemModule.notificationClient)
        scheduler.scheduleCron(
            "aging_alert",
            config.agingAlertCron,
        ) { agingAlertJob.execute() }

        val reconFeedJob = ReconFeedJob(
            reconClient = ecosystemModule.reconClient,
            reconInvoiceSourceId = config.reconInvoiceSourceId,
            reconPoSourceId = config.reconPoSourceId,
        )
        scheduler.scheduleCron(
            "recon_feed",
            config.reconFeedCron,
        ) { reconFeedJob.execute() }

        val ragFeedJob = RagFeedJob(ecosystemModule.ragClient)
        scheduler.scheduleCron(
            "rag_feed",
            config.ragFeedCron,
        ) { ragFeedJob.execute() }

        val approvalExpiryJob = ApprovalExpiryJob(
            notificationClient = ecosystemModule.notificationClient,
            expiryHours = config.approvalExpiryHours,
        )
        scheduler.scheduleAtFixedRate(
            "approval_expiry",
            15L * 60_000L,
        ) { approvalExpiryJob.execute() }

        val staleRunCleanupJob = StaleRunCleanupJob()
        scheduler.scheduleAtFixedRate(
            "stale_run_cleanup",
            5L * 60_000L,
        ) { staleRunCleanupJob.execute() }

        logger.info("Scheduler registered {} jobs", scheduler.registeredJobs().size)

        val module = ecosystemModule
        environment.monitor.subscribe(ApplicationStopping) {
            logger.info("Application stopping -- closing infrastructure connections")
            runCatching { scheduler.stop() }
                .onFailure { logger.warn("Error stopping scheduler: {}", it.message) }
            runCatching { module.close() }
                .onFailure { logger.warn("Error closing ecosystem module: {}", it.message) }
            runCatching { natsConfig.close() }
                .onFailure { logger.warn("Error closing NATS config: {}", it.message) }
            runCatching { redisConfig.close() }
                .onFailure { logger.warn("Error closing Redis config: {}", it.message) }
            runCatching { dbConfig.close() }
                .onFailure { logger.warn("Error closing DB config: {}", it.message) }
            logger.info("All infrastructure connections closed")
        }
    }

    // Auth intercepts at Plugins phase; rate limiting intercepts at Call phase (after auth)
    configureTenantAuth()
    configureRateLimiting()

    val vendorService = VendorService()
    val purchaseOrderService = PurchaseOrderService()
    val goodsReceiptService = GoodsReceiptService()
    val invoiceService = InvoiceService()
    val vendorResolver = VendorResolver(vendorService)
    val discrepancyService = DiscrepancyService(
        notificationClient = ecosystemModule?.notificationClient,
        natsPublisher = ecosystemModule?.natsPublisher,
    )
    val approvalService = ApprovalService(
        config = config,
        discrepancyService = discrepancyService,
        workflowClient = ecosystemModule?.workflowClient,
        notificationClient = ecosystemModule?.notificationClient,
    )
    val matchingEngine = MatchingEngine(
        natsPublisher = ecosystemModule?.natsPublisher,
        notificationClient = ecosystemModule?.notificationClient,
        discrepancyService = discrepancyService,
        approvalService = approvalService,
    )

    routing {
        tenantRoutes(config)
        vendorRoutes(vendorService)
        purchaseOrderRoutes(purchaseOrderService)
        goodsReceiptRoutes(goodsReceiptService)
        invoiceRoutes(invoiceService)
        webhookHandlerRoutes(config, invoiceService, vendorResolver)
        matchingRoutes(matchingEngine)
        discrepancyRoutes(discrepancyService)
        approvalRoutes(approvalService)
        reportRoutes()
        statsRoutes()
    }
}

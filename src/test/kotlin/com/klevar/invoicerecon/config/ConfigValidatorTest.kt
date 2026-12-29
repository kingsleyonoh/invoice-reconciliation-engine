package com.klevar.invoicerecon.config

import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for ConfigValidator — startup validation of required env vars,
 * URL formats, numeric thresholds, and redacted config logging.
 */
class ConfigValidatorTest {

    @Nested
    inner class RequiredFields {

        @Test
        fun `valid config passes validation`() {
            val config = testAppConfig()
            ConfigValidator.validate(config) // Should not throw
        }

        @Test
        fun `blank databaseUrl throws with clear message`() {
            val config = testAppConfig().copy(databaseUrl = "")
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "DATABASE_URL")
        }

        @Test
        fun `blank databaseUser throws with clear message`() {
            val config = testAppConfig().copy(databaseUser = "")
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "DATABASE_USER")
        }

        @Test
        fun `blank databasePassword throws with clear message`() {
            val config = testAppConfig().copy(databasePassword = "")
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "DATABASE_PASSWORD")
        }
    }

    @Nested
    inner class UrlFormatValidation {

        @Test
        fun `databaseUrl must start with jdbc colon`() {
            val config = testAppConfig().copy(databaseUrl = "not-a-jdbc-url")
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "DATABASE_URL")
        }

        @Test
        fun `redisUrl must start with redis colon`() {
            val config = testAppConfig().copy(redisUrl = "http://localhost:6379")
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "REDIS_URL")
        }

        @Test
        fun `valid redis url passes`() {
            val config = testAppConfig().copy(redisUrl = "redis://localhost:6379")
            ConfigValidator.validate(config) // Should not throw
        }

        @Test
        fun `rediss url also valid`() {
            val config = testAppConfig().copy(redisUrl = "rediss://secure-host:6380")
            ConfigValidator.validate(config) // Should not throw
        }
    }

    @Nested
    inner class NumericThresholds {

        @Test
        fun `negative amountTolerancePercent throws`() {
            val config = testAppConfig().copy(amountTolerancePercent = -0.01)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "AMOUNT_TOLERANCE_PERCENT")
        }

        @Test
        fun `negative quantityTolerancePercent throws`() {
            val config = testAppConfig().copy(quantityTolerancePercent = -1.0)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "QUANTITY_TOLERANCE_PERCENT")
        }

        @Test
        fun `zero tolerance is valid`() {
            val config = testAppConfig().copy(
                amountTolerancePercent = 0.0,
                quantityTolerancePercent = 0.0,
            )
            ConfigValidator.validate(config) // Should not throw
        }

        @Test
        fun `matchConfidenceAutoApprove must be between 0 and 1`() {
            val config = testAppConfig().copy(matchConfidenceAutoApprove = 1.5)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "MATCH_CONFIDENCE_AUTO_APPROVE")
        }

        @Test
        fun `matchConfidenceReview must be between 0 and 1`() {
            val config = testAppConfig().copy(matchConfidenceReview = -0.1)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "MATCH_CONFIDENCE_REVIEW")
        }

        @Test
        fun `negative port throws`() {
            val config = testAppConfig().copy(port = -1)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "PORT")
        }

        @Test
        fun `port 0 is valid for test binding`() {
            val config = testAppConfig().copy(port = 0)
            ConfigValidator.validate(config) // Should not throw
        }

        @Test
        fun `zero databaseMaxPoolSize throws`() {
            val config = testAppConfig().copy(databaseMaxPoolSize = 0)
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "DATABASE_MAX_POOL_SIZE")
        }

        @Test
        fun `enabled ecosystem integration without URL throws`() {
            val config = testAppConfig().copy(
                ragPlatformEnabled = true,
                ragPlatformUrl = "",
            )
            val ex = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(config)
            }
            assertContains(ex.message!!, "RAG_PLATFORM_URL")
        }

        @Test
        fun `enabled ecosystem integration rejects non-http scheme and embedded userinfo`() {
            val ftpConfig = testAppConfig().copy(
                notificationHubEnabled = true,
                notificationHubUrl = "ftp://notif.test",
            )
            val ftpEx = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(ftpConfig)
            }
            assertContains(ftpEx.message!!, "NOTIFICATION_HUB_URL")

            val userInfoConfig = testAppConfig().copy(
                workflowEngineEnabled = true,
                workflowEngineUrl = "https://admin:supersecret@workflow.test/",
            )
            val userInfoEx = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(userInfoConfig)
            }
            assertContains(userInfoEx.message!!, "WORKFLOW_ENGINE_URL")
            assertTrue(!userInfoEx.message!!.contains("supersecret"), "Error must redact embedded credentials")

            val bareAtConfig = testAppConfig().copy(
                reconEngineEnabled = true,
                reconEngineUrl = "http://@recon.test",
            )
            val bareAtEx = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(bareAtConfig)
            }
            assertContains(bareAtEx.message!!, "RECON_ENGINE_URL")

            val noHostConfig = testAppConfig().copy(
                ragPlatformEnabled = true,
                ragPlatformUrl = "https:///nohost",
            )
            val noHostEx = assertFailsWith<IllegalStateException> {
                ConfigValidator.validate(noHostConfig)
            }
            assertContains(noHostEx.message!!, "RAG_PLATFORM_URL")
        }

        @Test
        fun `enabled ecosystem integration accepts trimmed http and https URLs`() {
            val config = testAppConfig().copy(
                notificationHubEnabled = true,
                notificationHubUrl = "  https://notif.test/v1/  ",
                workflowEngineEnabled = true,
                workflowEngineUrl = "http://workflow.test:8080/",
            )
            ConfigValidator.validate(config) // Should not throw
        }
    }

    @Nested
    inner class RedactedLogging {

        @Test
        fun `redactedSummary masks passwords`() {
            val config = testAppConfig().copy(
                databasePassword = "super-secret-password",
            )
            val summary = ConfigValidator.redactedSummary(config)
            assertTrue(
                !summary.contains("super-secret-password"),
                "Password should not appear in summary",
            )
            assertContains(summary, "****")
        }

        @Test
        fun `redactedSummary shows first 4 chars of API keys`() {
            val config = testAppConfig().copy(
                notificationHubApiKey = "nhub_abcdef123456",
            )
            val summary = ConfigValidator.redactedSummary(config)
            assertContains(summary, "nhub")
            assertTrue(
                !summary.contains("nhub_abcdef123456"),
                "Full API key should not appear in summary",
            )
        }

        @Test
        fun `redactedSummary redacts embedded REDIS_URL credentials`() {
            val config = testAppConfig().copy(
                redisUrl = "redis://default:redis-top-secret@cache.internal:6379/0",
            )
            val summary = ConfigValidator.redactedSummary(config)
            assertTrue(!summary.contains("redis-top-secret"), "REDIS_URL password must be redacted")
            assertContains(summary, "redis://****@cache.internal:6379/0")
        }

        @Test
        fun `redactedSummary handles empty strings gracefully`() {
            val config = testAppConfig()
            val summary = ConfigValidator.redactedSummary(config)
            assertContains(summary, "DATABASE_URL")
        }
    }
}

package com.klevar.invoicerecon.ecosystem

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.redactUrlCredentials
import com.klevar.invoicerecon.config.validateEcosystemBaseUrl

/**
 * HTTP client for the Transaction Recon Engine service.
 *
 * Ingests transaction batches via POST /api/v1/transactions/ingest/batch
 * with X-API-Key authentication.
 *
 * Feature-flagged via RECON_ENGINE_ENABLED -- when disabled, all
 * operations are no-ops that return false.
 *
 * Transforms:
 *   - Paid invoice -> credit transaction
 *   - Matched PO -> debit transaction
 */
class ReconClient(
    private val enabled: Boolean,
    private val baseUrl: String,
    private val apiKey: String,
    private val httpClient: HttpClient?,
) {

    private val logger = LoggerFactory.getLogger(ReconClient::class.java)
    private val normalizedBaseUrl: String? = if (enabled) validateEcosystemBaseUrl(baseUrl) else null

    /**
     * Ingests a batch of transactions into the Recon Engine.
     *
     * @param transactions JSON array of transaction objects
     * @return true if the batch was ingested successfully, false otherwise
     */
    suspend fun ingestBatch(transactions: JsonArray): Boolean {
        if (!enabled) {
            logger.debug("Recon Engine disabled, skipping batch ingestion")
            return false
        }

        if (httpClient == null) {
            logger.warn("Recon Engine enabled but HTTP client is null, skipping batch ingestion")
            return false
        }

        if (normalizedBaseUrl == null) {
            logger.warn(
                "Recon Engine enabled but baseUrl is invalid ({}), skipping batch ingestion",
                redactUrlCredentials(baseUrl),
            )
            return false
        }

        return try {
            val body = buildJsonObject {
                put("transactions", transactions)
            }

            val response = httpClient.post("$normalizedBaseUrl/api/v1/transactions/ingest/batch") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }

            if (response.status.isSuccess()) {
                logger.info(
                    "Recon batch ingested: {} transactions",
                    transactions.size,
                )
                true
            } else {
                logger.warn(
                    "Recon Engine returned {}: {} transactions",
                    response.status, transactions.size,
                )
                false
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to ingest recon batch: {} transactions, error={}",
                transactions.size, redactUrlCredentials(e.message ?: e::class.simpleName.orEmpty()),
            )
            false
        }
    }
}

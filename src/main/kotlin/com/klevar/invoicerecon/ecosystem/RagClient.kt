package com.klevar.invoicerecon.ecosystem

import java.util.UUID

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

import org.slf4j.LoggerFactory

/**
 * HTTP client for the RAG Platform service.
 *
 * Uploads documents via POST /api/documents with X-API-Key authentication.
 * Returns the document_id on success.
 *
 * Feature-flagged via RAG_PLATFORM_ENABLED -- when disabled, all
 * operations are no-ops that return null.
 *
 * Uploads Markdown summaries of invoice + match results + discrepancies.
 */
class RagClient(
    private val enabled: Boolean,
    private val baseUrl: String,
    private val apiKey: String,
    private val httpClient: HttpClient?,
) {

    private val logger = LoggerFactory.getLogger(RagClient::class.java)

    /**
     * Uploads a document to the RAG Platform.
     *
     * @param tenantId The tenant this document belongs to
     * @param title Document title (e.g., "Invoice INV-001 Summary")
     * @param content Markdown content of the document
     * @param metadata Additional metadata as JSON
     * @return The document_id string on success, null on failure or when disabled
     */
    suspend fun uploadDocument(
        tenantId: UUID,
        title: String,
        content: String,
        metadata: JsonObject,
    ): String? {
        if (!enabled) {
            logger.debug("RAG Platform disabled, skipping document upload: {}", title)
            return null
        }

        if (httpClient == null) {
            logger.warn("RAG Platform enabled but HTTP client is null, skipping document upload: {}", title)
            return null
        }

        return try {
            val body = buildJsonObject {
                put("tenant_id", tenantId.toString())
                put("title", title)
                put("content", content)
                put("metadata", metadata)
            }

            val response = httpClient.post("$baseUrl/api/documents") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }

            if (response.status.isSuccess()) {
                val responseBody = response.bodyAsText()
                val json = Json.parseToJsonElement(responseBody).jsonObject
                val documentId = json["document_id"]?.jsonPrimitive?.content

                logger.info(
                    "Document uploaded to RAG: title={} document_id={} tenant={}",
                    title, documentId, tenantId,
                )
                documentId
            } else {
                logger.warn(
                    "RAG Platform returned {}: title={} tenant={}",
                    response.status, title, tenantId,
                )
                null
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to upload document to RAG: title={} tenant={} error={}",
                title, tenantId, e.message,
            )
            null
        }
    }
}

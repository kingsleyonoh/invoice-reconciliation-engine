package com.klevar.invoicerecon.ecosystem

import java.util.UUID

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.redactUrlCredentials
import com.klevar.invoicerecon.config.validateEcosystemBaseUrl

/**
 * HTTP client for the RAG Platform service.
 *
 * Uploads Markdown documents via multipart/form-data POST /api/documents?title=...
 * with X-API-Key authentication and X-User-Id set to the tenant UUID, matching
 * multi-agent-rag-platform's `src/api/routes/documents.py` contract.
 * Returns the created document `id` (falling back to legacy `document_id`) on success.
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
    private val normalizedBaseUrl: String? = if (enabled) validateEcosystemBaseUrl(baseUrl) else null

    /**
     * Uploads a Markdown document to the RAG Platform.
     *
     * @param tenantId The tenant this document belongs to (sent as X-User-Id)
     * @param title Document title (e.g., "Invoice INV-001 Summary")
     * @param content Markdown content of the document
     * @param metadata Additional metadata (retained in caller contract; RAG stores
     *   filename and X-User-Id server-side)
     * @return The document id string on success, null on failure or when disabled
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

        if (normalizedBaseUrl == null) {
            logger.warn(
                "RAG Platform enabled but baseUrl is invalid ({}), skipping document upload: {}",
                redactUrlCredentials(baseUrl), title,
            )
            return null
        }

        val filename = toMarkdownFilename(title)

        return try {
            val response = httpClient.submitFormWithBinaryData(
                url = "$normalizedBaseUrl/api/documents",
                formData = formData {
                    append(
                        key = "file",
                        value = content.toByteArray(Charsets.UTF_8),
                        headers = Headers.build {
                            append(HttpHeaders.ContentType, "text/markdown; charset=utf-8")
                            append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                        },
                    )
                },
            ) {
                header("X-API-Key", apiKey)
                header("X-User-Id", tenantId.toString())
                parameter("title", title)
            }

            if (response.status.isSuccess()) {
                val responseBody = response.bodyAsText()
                val json = Json.parseToJsonElement(responseBody).jsonObject
                val documentId = json["id"]?.jsonPrimitive?.contentOrNull
                    ?: json["document_id"]?.jsonPrimitive?.contentOrNull

                logger.info(
                    "Document uploaded to RAG: title={} filename={} document_id={} tenant={} metadataKeys={}",
                    title, filename, documentId, tenantId, metadata.keys.size,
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
                title, tenantId, redactUrlCredentials(e.message ?: e::class.simpleName.orEmpty()),
            )
            null
        }
    }

    internal companion object {
        /** Sanitizes a document title into a safe `.md` filename for RAG extractor detection. */
        internal fun toMarkdownFilename(title: String): String {
            val slug = title.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(80)
            return if (slug.isBlank()) "document.md" else "$slug.md"
        }
    }
}

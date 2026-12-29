package com.klevar.invoicerecon.ecosystem

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.slf4j.LoggerFactory

/**
 * HTTP client for the Workflow Engine service.
 *
 * Triggers workflow executions via POST /api/workflows/:id/execute
 * with X-API-Key authentication. Returns the execution_id on success.
 *
 * Feature-flagged via WORKFLOW_ENGINE_ENABLED -- when disabled, all
 * operations are no-ops that return null.
 *
 * Used for:
 *   - invoice-standard-approval workflow
 *   - invoice-escalation workflow
 */
class WorkflowClient(
    private val enabled: Boolean,
    private val baseUrl: String,
    private val apiKey: String,
    private val httpClient: HttpClient?,
) {

    private val logger = LoggerFactory.getLogger(WorkflowClient::class.java)
    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    /**
     * Triggers a workflow execution.
     *
     * @param workflowId The workflow definition ID
     * @param payload The workflow input data as JSON
     * @return The execution_id string on success, null on failure or when disabled
     */
    suspend fun triggerWorkflow(
        workflowId: String,
        payload: JsonObject,
    ): String? {
        if (!enabled) {
            logger.debug("Workflow Engine disabled, skipping workflow: {}", workflowId)
            return null
        }

        if (httpClient == null) {
            logger.warn("Workflow Engine enabled but HTTP client is null, skipping workflow: {}", workflowId)
            return null
        }

        if (normalizedBaseUrl.isBlank()) {
            logger.warn("Workflow Engine enabled but baseUrl is blank, skipping workflow: {}", workflowId)
            return null
        }

        if (workflowId.isBlank()) {
            logger.warn("Workflow Engine called with blank workflowId, skipping")
            return null
        }

        val encodedWorkflowId = workflowId.encodeURLPathPart()

        return try {
            val response = httpClient.post("$normalizedBaseUrl/api/workflows/$encodedWorkflowId/execute") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(payload.toString())
            }

            if (response.status.isSuccess()) {
                val responseBody = response.bodyAsText()
                val json = Json.parseToJsonElement(responseBody).jsonObject
                val executionId = json["execution_id"]?.jsonPrimitive?.content

                logger.info(
                    "Workflow triggered: workflow={} execution_id={}",
                    workflowId, executionId,
                )
                executionId
            } else {
                logger.warn(
                    "Workflow Engine returned {}: workflow={}",
                    response.status, workflowId,
                )
                null
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to trigger workflow: workflow={} error={}",
                workflowId, e.message,
            )
            null
        }
    }
}

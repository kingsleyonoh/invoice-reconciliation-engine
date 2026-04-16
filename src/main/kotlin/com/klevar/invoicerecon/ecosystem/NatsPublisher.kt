package com.klevar.invoicerecon.ecosystem

import io.nats.client.JetStream

import org.slf4j.LoggerFactory

/**
 * NATS JetStream publisher for invoice events.
 *
 * Publishes messages to NATS subjects (primarily "invoice.discrepancy.detected")
 * for consumption by the Compliance Ledger and other downstream systems.
 *
 * Feature-flagged via NATS_ENABLED -- when disabled or when JetStream
 * connection is null, all operations are no-ops that return false.
 */
class NatsPublisher(
    private val enabled: Boolean,
    private val jetStream: JetStream?,
) {

    private val logger = LoggerFactory.getLogger(NatsPublisher::class.java)

    /**
     * Publishes a message to a NATS JetStream subject.
     *
     * @param subject The NATS subject (e.g., "invoice.discrepancy.detected")
     * @param payload The message payload as a JSON string
     * @return true if the message was published and acknowledged, false otherwise
     */
    suspend fun publish(subject: String, payload: String): Boolean {
        if (!enabled) {
            logger.debug("NATS disabled, skipping publish to: {}", subject)
            return false
        }

        if (jetStream == null) {
            logger.warn("NATS enabled but JetStream is null, skipping publish to: {}", subject)
            return false
        }

        return try {
            val ack = jetStream.publish(subject, payload.toByteArray(Charsets.UTF_8))
            logger.info(
                "NATS published: subject={} stream={} seq={}",
                subject, ack.stream, ack.seqno,
            )
            true
        } catch (e: Exception) {
            logger.error(
                "Failed to publish to NATS: subject={} error={}",
                subject, e.message,
            )
            false
        }
    }
}

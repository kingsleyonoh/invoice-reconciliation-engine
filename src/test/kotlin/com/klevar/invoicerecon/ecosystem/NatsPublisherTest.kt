package com.klevar.invoicerecon.ecosystem

import kotlin.test.assertFalse
import kotlin.test.assertTrue

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

import io.nats.client.JetStream
import io.nats.client.api.PublishAck

import kotlinx.coroutines.test.runTest

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for NatsPublisher -- feature flag behavior, JetStream publishing,
 * subject routing, and error handling.
 */
class NatsPublisherTest {

    @Nested
    inner class FeatureFlagDisabled {

        @Test
        fun `publish returns false when disabled`() = runTest {
            val publisher = NatsPublisher(
                enabled = false,
                jetStream = null,
            )

            val result = publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = """{"discrepancy_id":"disc-1"}""",
            )

            assertFalse(result)
        }

        @Test
        fun `publish with null jetStream returns false`() = runTest {
            val publisher = NatsPublisher(
                enabled = true,
                jetStream = null,
            )

            val result = publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = """{"discrepancy_id":"disc-2"}""",
            )

            assertFalse(result)
        }
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `publish sends message to correct subject`() = runTest {
            val mockJetStream = mockk<JetStream>()
            val mockAck = mockk<PublishAck>()

            every { mockAck.stream } returns "INVOICE_EVENTS"
            every { mockAck.seqno } returns 1L
            every { mockJetStream.publish(any<String>(), any<ByteArray>()) } returns mockAck

            val publisher = NatsPublisher(
                enabled = true,
                jetStream = mockJetStream,
            )

            val result = publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = """{"discrepancy_id":"disc-3","severity":"critical"}""",
            )

            assertTrue(result)
            verify {
                mockJetStream.publish(
                    "invoice.discrepancy.detected",
                    any<ByteArray>(),
                )
            }
        }

        @Test
        fun `publish sends correct payload bytes`() = runTest {
            val mockJetStream = mockk<JetStream>()
            val mockAck = mockk<PublishAck>()
            var capturedBytes: ByteArray? = null

            every { mockAck.stream } returns "INVOICE_EVENTS"
            every { mockAck.seqno } returns 2L
            every { mockJetStream.publish(any<String>(), any<ByteArray>()) } answers {
                capturedBytes = secondArg()
                mockAck
            }

            val publisher = NatsPublisher(
                enabled = true,
                jetStream = mockJetStream,
            )

            val payload = """{"discrepancy_id":"disc-4","type":"price_mismatch"}"""
            publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = payload,
            )

            val capturedString = String(capturedBytes!!)
            assertTrue(capturedString.contains("disc-4"))
            assertTrue(capturedString.contains("price_mismatch"))
        }

        @Test
        fun `publish returns false on JetStream exception`() = runTest {
            val mockJetStream = mockk<JetStream>()

            every {
                mockJetStream.publish(any<String>(), any<ByteArray>())
            } throws RuntimeException("NATS connection lost")

            val publisher = NatsPublisher(
                enabled = true,
                jetStream = mockJetStream,
            )

            val result = publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = """{"discrepancy_id":"disc-5"}""",
            )

            assertFalse(result)
        }

        @Test
        fun `publish returns true on successful ack`() = runTest {
            val mockJetStream = mockk<JetStream>()
            val mockAck = mockk<PublishAck>()

            every { mockAck.stream } returns "INVOICE_EVENTS"
            every { mockAck.seqno } returns 42L
            every { mockJetStream.publish(any<String>(), any<ByteArray>()) } returns mockAck

            val publisher = NatsPublisher(
                enabled = true,
                jetStream = mockJetStream,
            )

            val result = publisher.publish(
                subject = "invoice.discrepancy.detected",
                payload = """{"discrepancy_id":"disc-6"}""",
            )

            assertTrue(result)
        }
    }
}

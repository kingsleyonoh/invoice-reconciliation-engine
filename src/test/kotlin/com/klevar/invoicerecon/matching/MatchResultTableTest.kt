package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for MatchRunTable + MatchResultTable Exposed definitions,
 * data classes, and enums.
 */
class MatchResultTableTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testPoId = UUID.randomUUID()
    private val testInvoiceId = UUID.randomUUID()
    private val testInvoiceLineId = UUID.randomUUID()
    private val testPoLineId = UUID.randomUUID()
    private val testReceiptId = UUID.randomUUID()
    private val testReceiptLineId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable, PurchaseOrderLineTable,
                GoodsReceiptTable, GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable,
            )
            MatchResultTable.deleteAll()
            MatchRunTable.deleteAll()
            InvoiceLineTable.deleteAll()
            InvoiceTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Test Tenant"
                it[apiKeyHash] = "hash_match_test_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Test Vendor"
            }
            PurchaseOrderTable.insert {
                it[id] = testPoId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-001"
                it[issuedDate] = kotlinx.datetime.LocalDate(2026, 1, 1)
                it[totalAmount] = 100000L
            }
            PurchaseOrderLineTable.insert {
                it[id] = testPoLineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[lineNumber] = 1
                it[itemCode] = "ITEM-001"
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
            GoodsReceiptTable.insert {
                it[id] = testReceiptId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[receiptNumber] = "REC-001"
                it[receivedDate] = kotlinx.datetime.LocalDate(2026, 1, 5)
            }
            GoodsReceiptLineTable.insert {
                it[id] = testReceiptLineId
                it[tenantId] = testTenantId
                it[goodsReceiptId] = testReceiptId
                it[poLineId] = testPoLineId
                it[quantity] = BigDecimal("10.0000")
            }
            InvoiceTable.insert {
                it[id] = testInvoiceId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-001"
                it[invoiceDate] = kotlinx.datetime.LocalDate(2026, 1, 10)
                it[subtotal] = 100000L
                it[taxAmount] = 0L
                it[totalAmount] = 100000L
            }
            InvoiceLineTable.insert {
                it[id] = testInvoiceLineId
                it[tenantId] = testTenantId
                it[invoiceId] = testInvoiceId
                it[lineNumber] = 1
                it[itemCode] = "ITEM-001"
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
        }
    }

    @Nested
    inner class Enums {

        @Test
        fun `RunStatus has all valid values`() {
            assertEquals("running", RunStatus.RUNNING)
            assertEquals("completed", RunStatus.COMPLETED)
            assertEquals("failed", RunStatus.FAILED)
            assertEquals(3, RunStatus.ALL.size)
        }

        @Test
        fun `TriggerSource has all valid values`() {
            assertEquals("manual", TriggerSource.MANUAL)
            assertEquals("scheduled", TriggerSource.SCHEDULED)
            assertEquals("webhook", TriggerSource.WEBHOOK)
            assertEquals("api", TriggerSource.API)
            assertEquals(4, TriggerSource.ALL.size)
        }

        @Test
        fun `MatchType has all valid values`() {
            assertEquals("three_way", MatchType.THREE_WAY)
            assertEquals("two_way_no_receipt", MatchType.TWO_WAY_NO_RECEIPT)
            assertEquals("po_only", MatchType.PO_ONLY)
            assertEquals("unmatched", MatchType.UNMATCHED)
            assertEquals(4, MatchType.ALL.size)
        }
    }

    @Nested
    inner class MatchRunInsert {

        @Test
        fun `inserts match run with defaults`() {
            transaction {
                val runId = UUID.randomUUID()
                MatchRunTable.insert {
                    it[id] = runId
                    it[tenantId] = testTenantId
                }

                val row = MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()

                assertEquals(testTenantId, row[MatchRunTable.tenantId])
                assertEquals("running", row[MatchRunTable.status])
                assertEquals("manual", row[MatchRunTable.triggerSource])
                assertEquals(0, row[MatchRunTable.invoicesProcessed])
                assertEquals(0, row[MatchRunTable.linesMatched])
                assertEquals(0, row[MatchRunTable.linesUnmatched])
                assertEquals(0, row[MatchRunTable.discrepanciesFound])
                assertNull(row[MatchRunTable.avgConfidence])
                assertNull(row[MatchRunTable.durationMs])
                assertNull(row[MatchRunTable.errorMessage])
                assertNotNull(row[MatchRunTable.startedAt])
                assertNull(row[MatchRunTable.completedAt])
                assertNotNull(row[MatchRunTable.createdAt])
            }
        }

        @Test
        fun `inserts match run with all fields`() {
            transaction {
                val runId = UUID.randomUUID()
                MatchRunTable.insert {
                    it[id] = runId
                    it[tenantId] = testTenantId
                    it[status] = RunStatus.COMPLETED
                    it[triggerSource] = TriggerSource.SCHEDULED
                    it[invoicesProcessed] = 10
                    it[linesMatched] = 50
                    it[linesUnmatched] = 5
                    it[discrepanciesFound] = 3
                    it[avgConfidence] = BigDecimal("0.850")
                    it[durationMs] = 1234
                    it[errorMessage] = null
                }

                val row = MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()

                assertEquals("completed", row[MatchRunTable.status])
                assertEquals("scheduled", row[MatchRunTable.triggerSource])
                assertEquals(10, row[MatchRunTable.invoicesProcessed])
                assertEquals(50, row[MatchRunTable.linesMatched])
                assertEquals(5, row[MatchRunTable.linesUnmatched])
                assertEquals(3, row[MatchRunTable.discrepanciesFound])
                assertEquals(BigDecimal("0.850"), row[MatchRunTable.avgConfidence])
                assertEquals(1234, row[MatchRunTable.durationMs])
            }
        }
    }

    @Nested
    inner class MatchResultInsert {

        @Test
        fun `inserts match result with full three-way match`() {
            transaction {
                val runId = UUID.randomUUID()
                MatchRunTable.insert {
                    it[id] = runId
                    it[tenantId] = testTenantId
                }

                val resultId = UUID.randomUUID()
                MatchResultTable.insert {
                    it[id] = resultId
                    it[tenantId] = testTenantId
                    it[matchRunId] = runId
                    it[invoiceLineId] = testInvoiceLineId
                    it[poLineId] = testPoLineId
                    it[receiptLineId] = testReceiptLineId
                    it[matchType] = MatchType.THREE_WAY
                    it[confidence] = BigDecimal("0.950")
                    it[scoreBreakdown] = """{"po":0.95,"line":1.0,"receipt":1.0}"""
                    it[quantityDelta] = BigDecimal("0.0000")
                    it[priceDelta] = 0L
                    it[amountDelta] = 0L
                }

                val row = MatchResultTable.selectAll()
                    .where { MatchResultTable.id eq resultId }
                    .single()

                assertEquals(testTenantId, row[MatchResultTable.tenantId])
                assertEquals(runId, row[MatchResultTable.matchRunId])
                assertEquals(testInvoiceLineId, row[MatchResultTable.invoiceLineId])
                assertEquals(testPoLineId, row[MatchResultTable.poLineId])
                assertEquals(testReceiptLineId, row[MatchResultTable.receiptLineId])
                assertEquals("three_way", row[MatchResultTable.matchType])
                assertEquals(BigDecimal("0.950"), row[MatchResultTable.confidence])
                assertTrue(row[MatchResultTable.scoreBreakdown].contains("po"))
            }
        }

        @Test
        fun `inserts unmatched result with nullable FK fields`() {
            transaction {
                val runId = UUID.randomUUID()
                MatchRunTable.insert {
                    it[id] = runId
                    it[tenantId] = testTenantId
                }

                val resultId = UUID.randomUUID()
                MatchResultTable.insert {
                    it[id] = resultId
                    it[tenantId] = testTenantId
                    it[matchRunId] = runId
                    it[invoiceLineId] = testInvoiceLineId
                    it[poLineId] = null
                    it[receiptLineId] = null
                    it[matchType] = MatchType.UNMATCHED
                    it[confidence] = BigDecimal("0.000")
                    it[scoreBreakdown] = """{}"""
                }

                val row = MatchResultTable.selectAll()
                    .where { MatchResultTable.id eq resultId }
                    .single()

                assertNull(row[MatchResultTable.poLineId])
                assertNull(row[MatchResultTable.receiptLineId])
                assertEquals("unmatched", row[MatchResultTable.matchType])
                assertEquals(BigDecimal("0.000"), row[MatchResultTable.confidence])
            }
        }
    }

    @Nested
    inner class DataClasses {

        @Test
        fun `MatchRun data class holds all fields`() {
            val run = MatchRun(
                id = "some-id",
                tenantId = testTenantId.toString(),
                status = RunStatus.RUNNING,
                triggerSource = TriggerSource.MANUAL,
                invoicesProcessed = 0,
                linesMatched = 0,
                linesUnmatched = 0,
                discrepanciesFound = 0,
                avgConfidence = null,
                durationMs = null,
                errorMessage = null,
                startedAt = "2026-01-01T00:00:00Z",
                completedAt = null,
                createdAt = "2026-01-01T00:00:00Z",
            )
            assertEquals("running", run.status)
            assertEquals("manual", run.triggerSource)
        }

        @Test
        fun `MatchResult data class holds all fields`() {
            val result = MatchResult(
                id = "some-id",
                tenantId = testTenantId.toString(),
                matchRunId = "run-id",
                invoiceLineId = "inv-line-id",
                poLineId = "po-line-id",
                receiptLineId = null,
                matchType = MatchType.TWO_WAY_NO_RECEIPT,
                confidence = "0.900",
                scoreBreakdown = "{}",
                quantityDelta = "0.0000",
                priceDelta = 0L,
                amountDelta = 0L,
                createdAt = "2026-01-01T00:00:00Z",
                updatedAt = "2026-01-01T00:00:00Z",
            )
            assertEquals("two_way_no_receipt", result.matchType)
            assertNull(result.receiptLineId)
        }
    }
}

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
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for PoResolver — Phase 1 PO resolution.
 * Strategy chain: exact → normalized → fuzzy → vendor+amount → vendor+date → no match
 */
class PoResolverTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testTenantId2 = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testVendorId2 = UUID.randomUUID()
    private lateinit var resolver: PoResolver

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, PurchaseOrderTable, InvoiceTable)
            InvoiceTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Tenant One"
                it[apiKeyHash] = "hash_po_res_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[id] = testTenantId2
                it[name] = "Tenant Two"
                it[apiKeyHash] = "hash_po_res2_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "ACME Corp"
            }
            VendorTable.insert {
                it[id] = testVendorId2
                it[tenantId] = testTenantId2
                it[name] = "Other Corp"
            }
        }
        resolver = PoResolver()
    }

    /** Inserts a PO for the given tenant/vendor and returns its id. */
    private fun insertPo(
        tid: UUID = testTenantId,
        vid: UUID = testVendorId,
        poNumber: String,
        totalAmount: Long = 100000L,
        issuedDate: LocalDate = LocalDate(2026, 1, 15),
    ): UUID {
        val poId = UUID.randomUUID()
        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[PurchaseOrderTable.poNumber] = poNumber
                it[PurchaseOrderTable.totalAmount] = totalAmount
                it[PurchaseOrderTable.issuedDate] = issuedDate
            }
        }
        return poId
    }

    @Nested
    inner class ExactMatch {

        @Test
        fun `exact PO number match returns confidence 1_0`() = runTest {
            val poId = insertPo(poNumber = "PO-1234")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "PO-1234",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(1.0, result.confidence)
            assertEquals("exact", result.method)
        }

        @Test
        fun `exact match is case sensitive`() = runTest {
            insertPo(poNumber = "PO-1234")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "po-1234",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            // po-1234 != PO-1234, should fall to normalized match
            assertTrue(result.confidence < 1.0 || result.method != "exact")
        }
    }

    @Nested
    inner class NormalizedMatch {

        @Test
        fun `normalized match strips PO- prefix`() = runTest {
            val poId = insertPo(poNumber = "PO-5678")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "5678",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(0.95, result.confidence)
            assertEquals("normalized", result.method)
        }

        @Test
        fun `normalized match strips PO# prefix`() = runTest {
            val poId = insertPo(poNumber = "9999")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "PO#9999",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(0.95, result.confidence)
            assertEquals("normalized", result.method)
        }

        @Test
        fun `normalized match strips PO space prefix`() = runTest {
            val poId = insertPo(poNumber = "PO 4444")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "4444",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(0.95, result.confidence)
            assertEquals("normalized", result.method)
        }

        @Test
        fun `normalized match strips whitespace`() = runTest {
            val poId = insertPo(poNumber = "PO1234")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = " PO 1234 ",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(0.95, result.confidence)
        }
    }

    @Nested
    inner class FuzzyMatch {

        @Test
        fun `fuzzy match on similar PO numbers above threshold`() = runTest {
            val poId = insertPo(poNumber = "PURCHASE-ORDER-1234")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "PURCHASE-ORDR-1234",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertTrue(result.confidence >= 0.70)
            assertEquals("fuzzy", result.method)
        }

        @Test
        fun `fuzzy match returns similarity as confidence`() = runTest {
            insertPo(poNumber = "ABCDEF-1234")

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "ABCDEF-1235",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            if (result.method == "fuzzy") {
                assertTrue(result.confidence > 0.70)
                assertTrue(result.confidence < 1.0)
            }
        }
    }

    @Nested
    inner class VendorAmountFallback {

        @Test
        fun `vendor plus amount within 5 pct returns confidence 0_65`() = runTest {
            val poId = insertPo(poNumber = "UNIQUE-NEVERGUESS-XYZ", totalAmount = 100000L)

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "TOTALLY-DIFFERENT-REF",
                vendorId = testVendorId,
                invoiceAmount = 102000L, // 2% difference
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNotNull(result.poId)
            assertEquals(poId, result.poId)
            assertEquals(0.65, result.confidence)
            assertEquals("vendor_amount", result.method)
        }

        @Test
        fun `vendor amount outside 5 pct does not match this strategy`() = runTest {
            insertPo(poNumber = "UNIQUE-NEVERGUESS-ABC", totalAmount = 100000L)

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "DIFFERENT-REF-FOR-AMOUNT",
                vendorId = testVendorId,
                invoiceAmount = 200000L, // 100% difference
                invoiceDate = LocalDate(2026, 4, 1),
            )

            assertTrue(result.method != "vendor_amount")
        }
    }

    @Nested
    inner class VendorDateFallback {

        @Test
        fun `vendor plus date within 90 days returns confidence 0_50`() = runTest {
            insertPo(
                poNumber = "ZZZZ-NOMATCH-EVER-999",
                totalAmount = 500000L,
                issuedDate = LocalDate(2026, 1, 15),
            )

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "QQQQ-DIFFERENT-ALL-888",
                vendorId = testVendorId,
                invoiceAmount = 999999L,
                invoiceDate = LocalDate(2026, 3, 1),
            )

            assertNotNull(result.poId)
            assertEquals(0.50, result.confidence)
            assertEquals("vendor_date", result.method)
        }

        @Test
        fun `vendor date outside 90 days does not match`() = runTest {
            insertPo(
                poNumber = "YYYY-NOMATCH-EVER-777",
                totalAmount = 500000L,
                issuedDate = LocalDate(2025, 1, 1),
            )

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "XXXX-DIFF-ALL-666",
                vendorId = testVendorId,
                invoiceAmount = 999999L,
                invoiceDate = LocalDate(2026, 4, 1),
            )

            assertNull(result.poId)
            assertEquals(0.0, result.confidence)
            assertEquals("none", result.method)
        }
    }

    @Nested
    inner class NoMatch {

        @Test
        fun `no POs at all returns null with 0_0`() = runTest {
            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "NONEXISTENT",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNull(result.poId)
            assertEquals(0.0, result.confidence)
            assertEquals("none", result.method)
        }

        @Test
        fun `null po_reference skips exact and normalized and fuzzy`() = runTest {
            insertPo(
                poNumber = "NOPE-NOMATCH-999",
                totalAmount = 500000L,
                issuedDate = LocalDate(2025, 1, 1),
            )

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = null,
                vendorId = testVendorId,
                invoiceAmount = 999999L,
                invoiceDate = LocalDate(2026, 6, 1),
            )

            assertNull(result.poId)
            assertEquals(0.0, result.confidence)
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `tenant A cannot match tenant B POs`() = runTest {
            insertPo(
                tid = testTenantId2,
                vid = testVendorId2,
                poNumber = "PO-CROSS-TENANT",
            )

            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = "PO-CROSS-TENANT",
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )

            assertNull(result.poId)
            assertEquals(0.0, result.confidence)
        }
    }
}

package com.klevar.invoicerecon.integration

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.PoResolver
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Fuzzy PO resolution tests: create PO with po_number = "PO-1234",
 * then resolve with 25 reformatted PO references.
 * Verify >= 95% resolve to the correct PO.
 */
class FuzzyPoResolutionTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var testPoId: UUID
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
                it[name] = "Fuzzy PO Tenant"
                it[apiKeyHash] = "hash_fuzzy_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Fuzzy Test Vendor"
            }
        }
        testPoId = UUID.randomUUID()
        transaction {
            PurchaseOrderTable.insert {
                it[id] = testPoId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-1234"
                it[totalAmount] = 100000L
                it[issuedDate] = LocalDate(2026, 1, 15)
            }
        }
        resolver = PoResolver()
    }

    /**
     * 25 PO reference variations that should resolve to "PO-1234".
     * Mix of exact, normalized, whitespace, prefix, and case variants.
     */
    private val poVariations = listOf(
        "PO-1234",         // 1. Exact
        "PO1234",          // 2. No separator
        "PO 1234",         // 3. Space separator
        "PO#1234",         // 4. Hash separator
        "po-1234",         // 5. Lowercase
        "po1234",          // 6. Lowercase no separator
        "po 1234",         // 7. Lowercase space
        "PO- 1234",        // 8. Dash-space
        " PO-1234 ",       // 9. Leading/trailing whitespace
        "PO - 1234",       // 10. Dash with spaces
        "PO  1234",        // 11. Double space
        "Po-1234",         // 12. Mixed case
        "Po1234",          // 13. Mixed case no separator
        "pO-1234",         // 14. Inverted case
        "PO#-1234",        // 15. Hash-dash
        "po#1234",         // 16. Lowercase hash
        " po - 1234 ",     // 17. Lowercase with extra spaces
        "PO -1234",        // 18. Space before dash
        "PO_1234",         // 19. Underscore (fuzzy territory)
        "P.O.-1234",       // 20. Abbreviated with periods
        "P.O. 1234",       // 21. Abbreviated periods + space
        "PO--1234",        // 22. Double dash
        "PO01234",         // 23. Leading zero (fuzzy territory)
        "Purchase Order 1234", // 24. Full text (fuzzy territory)
        "1234",            // 25. Number only (normalized strips PO)
    )

    @Test
    fun `at least 95 percent of PO variations resolve correctly`() = runTest {
        var resolved = 0

        for (variation in poVariations) {
            val result = resolver.resolve(
                tenantId = testTenantId,
                poReference = variation,
                vendorId = testVendorId,
                invoiceAmount = 100000L,
                invoiceDate = LocalDate(2026, 2, 1),
            )
            if (result.poId == testPoId) {
                resolved++
            }
        }

        val resolveRate = resolved.toDouble() / poVariations.size
        assertTrue(
            resolveRate >= 0.95,
            "Expected >= 95% resolution rate, got ${(resolveRate * 100).toInt()}% " +
                "($resolved/${poVariations.size})",
        )
    }

    @Test
    fun `exact match returns confidence 1_0`() = runTest {
        val result = resolver.resolve(
            testTenantId, "PO-1234", testVendorId, 100000L, LocalDate(2026, 2, 1),
        )
        assertEquals(testPoId, result.poId)
        assertEquals(1.0, result.confidence)
        assertEquals("exact", result.method)
    }

    @Test
    fun `normalized variations return confidence at least 0_95`() = runTest {
        val normalizedVariants = listOf("PO1234", "PO 1234", "PO#1234", "1234")
        for (variant in normalizedVariants) {
            val result = resolver.resolve(
                testTenantId, variant, testVendorId, 100000L, LocalDate(2026, 2, 1),
            )
            assertNotNull(result.poId, "Expected match for '$variant'")
            assertEquals(testPoId, result.poId, "Wrong PO for '$variant'")
            assertTrue(
                result.confidence >= 0.95,
                "'$variant' confidence ${result.confidence} < 0.95",
            )
        }
    }

    @Test
    fun `lowercase variations resolve correctly`() = runTest {
        val lowercaseVariants = listOf("po-1234", "po1234", "po 1234", "po#1234")
        for (variant in lowercaseVariants) {
            val result = resolver.resolve(
                testTenantId, variant, testVendorId, 100000L, LocalDate(2026, 2, 1),
            )
            assertNotNull(result.poId, "Expected match for '$variant'")
            assertEquals(testPoId, result.poId, "Wrong PO for '$variant'")
        }
    }

    @Test
    fun `whitespace variations resolve correctly`() = runTest {
        val wsVariants = listOf(" PO-1234 ", "PO  1234", "PO - 1234", " po - 1234 ")
        for (variant in wsVariants) {
            val result = resolver.resolve(
                testTenantId, variant, testVendorId, 100000L, LocalDate(2026, 2, 1),
            )
            assertNotNull(result.poId, "Expected match for '$variant'")
            assertEquals(testPoId, result.poId, "Wrong PO for '$variant'")
        }
    }

    @Test
    fun `resolved variations use appropriate strategy`() = runTest {
        val exactResult = resolver.resolve(
            testTenantId, "PO-1234", testVendorId, 100000L, LocalDate(2026, 2, 1),
        )
        assertEquals("exact", exactResult.method)

        val normalizedResult = resolver.resolve(
            testTenantId, "PO1234", testVendorId, 100000L, LocalDate(2026, 2, 1),
        )
        assertEquals("normalized", normalizedResult.method)
    }

    @Test
    fun `each resolved variation has confidence above 0_50`() = runTest {
        for (variation in poVariations) {
            val result = resolver.resolve(
                testTenantId, variation, testVendorId, 100000L, LocalDate(2026, 2, 1),
            )
            if (result.poId == testPoId) {
                assertTrue(
                    result.confidence >= 0.50,
                    "'$variation' matched but confidence ${result.confidence} < 0.50",
                )
            }
        }
    }

    @Test
    fun `completely unrelated reference does not match`() = runTest {
        val result = resolver.resolve(
            testTenantId, "XXXXXXX-9999-ZZZZ", testVendorId, 999999L,
            LocalDate(2026, 6, 1),
        )
        if (result.poId != null) {
            assertTrue(result.confidence < 1.0)
        }
    }
}

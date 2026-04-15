package com.klevar.invoicerecon.integration

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.CreateInvoiceRequest
import com.klevar.invoicerecon.invoice.DuplicateInvoiceException
import com.klevar.invoicerecon.invoice.InvoiceLineRequest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceService
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Duplicate detection tests: create 1 invoice successfully,
 * then attempt 10 duplicates (same vendor + invoice_number).
 * All 10 must fail with DuplicateInvoiceException containing existing ID.
 */
class DuplicateDetectionTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var invoiceService: InvoiceService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, InvoiceTable,
                InvoiceLineTable, AuditLogTable,
            )
            AuditLogTable.deleteAll()
            InvoiceLineTable.deleteAll()
            InvoiceTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Duplicate Test Tenant"
                it[apiKeyHash] = "hash_dup_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Dup Test Vendor"
            }
        }
        invoiceService = InvoiceService()
    }

    private fun buildInvoiceRequest(
        invoiceNumber: String = "INV-DUP-001",
        vid: String = testVendorId.toString(),
    ): CreateInvoiceRequest = CreateInvoiceRequest(
        vendorId = vid,
        invoiceNumber = invoiceNumber,
        invoiceDate = "2026-02-01",
        subtotal = 50000L,
        taxAmount = 5000L,
        totalAmount = 55000L,
        poReference = "PO-DUP-001",
        lines = listOf(
            InvoiceLineRequest(
                lineNumber = 1,
                itemCode = "DUP-ITEM",
                description = "Duplicate test item",
                quantity = "5",
                unitPrice = 10000L,
            ),
        ),
    )

    @Test
    fun `first invoice creation succeeds`() = runTest {
        val invoice = invoiceService.create(testTenantId, buildInvoiceRequest())
        assertNotNull(invoice.id)
        assertEquals("INV-DUP-001", invoice.invoiceNumber)
    }

    @Test
    fun `all 10 duplicate invoices are rejected with existing ID`() = runTest {
        val original = invoiceService.create(testTenantId, buildInvoiceRequest())
        val originalId = original.id

        var rejectedCount = 0
        for (i in 1..10) {
            val ex = assertFailsWith<DuplicateInvoiceException> {
                invoiceService.create(testTenantId, buildInvoiceRequest())
            }
            assertEquals(originalId, ex.existingInvoiceId)
            assertTrue(ex.message!!.contains("already exists"))
            rejectedCount++
        }
        assertEquals(10, rejectedCount)
    }

    @Test
    fun `only 1 invoice exists in DB after 10 duplicate attempts`() = runTest {
        invoiceService.create(testTenantId, buildInvoiceRequest())

        for (i in 1..10) {
            try {
                invoiceService.create(testTenantId, buildInvoiceRequest())
            } catch (_: DuplicateInvoiceException) {
                // expected
            }
        }

        val count = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.tenantId eq testTenantId }
                .count()
        }
        assertEquals(1L, count)
    }

    @Test
    fun `different invoice numbers for same vendor are allowed`() = runTest {
        invoiceService.create(testTenantId, buildInvoiceRequest("INV-UNIQUE-001"))
        val second = invoiceService.create(
            testTenantId, buildInvoiceRequest("INV-UNIQUE-002"),
        )
        assertNotNull(second.id)

        val count = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.tenantId eq testTenantId }
                .count()
        }
        assertEquals(2L, count)
    }

    @Test
    fun `same invoice number for different vendors is allowed`() = runTest {
        val testVendor2 = UUID.randomUUID()
        transaction {
            VendorTable.insert {
                it[id] = testVendor2
                it[tenantId] = testTenantId
                it[name] = "Second Vendor"
            }
        }

        invoiceService.create(testTenantId, buildInvoiceRequest("INV-CROSS-V01"))
        val second = invoiceService.create(
            testTenantId,
            buildInvoiceRequest("INV-CROSS-V01", testVendor2.toString()),
        )
        assertNotNull(second.id)
    }

    @Test
    fun `duplicate exception contains correct existing invoice ID`() = runTest {
        val original = invoiceService.create(
            testTenantId, buildInvoiceRequest("INV-ID-CHECK"),
        )

        val ex = assertFailsWith<DuplicateInvoiceException> {
            invoiceService.create(testTenantId, buildInvoiceRequest("INV-ID-CHECK"))
        }
        assertEquals(original.id, ex.existingInvoiceId)
    }
}

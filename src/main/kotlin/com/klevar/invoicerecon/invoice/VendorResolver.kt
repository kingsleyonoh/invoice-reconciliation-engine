package com.klevar.invoicerecon.invoice

import java.util.UUID

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.FuzzyText
import com.klevar.invoicerecon.vendor.Vendor
import com.klevar.invoicerecon.vendor.VendorService
import com.klevar.invoicerecon.vendor.VendorTable
import com.klevar.invoicerecon.vendor.toVendor

/**
 * Multi-strategy vendor resolution for invoice ingestion.
 *
 * Strategy priority:
 * 1. Exact match on vendor_code -> return vendor
 * 2. Exact match on tax_id -> return vendor
 * 3. Fuzzy name match via Jaro-Winkler > 0.90 -> return best match
 * 4. No match -> auto-create new vendor with is_active = false
 */
class VendorResolver(
    private val vendorService: VendorService,
) {
    private val logger = LoggerFactory.getLogger(VendorResolver::class.java)

    companion object {
        /** Minimum Jaro-Winkler score for fuzzy vendor name matching. */
        const val FUZZY_THRESHOLD = 0.90
    }

    /**
     * Resolves a vendor using multi-strategy lookup.
     *
     * @param tenantId The tenant scope
     * @param code Vendor code to match (Strategy 1)
     * @param taxId Vendor tax ID to match (Strategy 2)
     * @param name Vendor name for fuzzy match (Strategy 3) and auto-create (Strategy 4)
     * @return The resolved or auto-created Vendor
     */
    suspend fun resolveVendor(
        tenantId: UUID,
        code: String? = null,
        taxId: String? = null,
        name: String? = null,
    ): Vendor {
        // Strategy 1: Exact code match
        if (!code.isNullOrBlank()) {
            val vendor = vendorService.findByCode(tenantId, code)
            if (vendor != null) {
                logger.debug("Vendor resolved by code: {} -> {}", code, vendor.id)
                return vendor
            }
        }

        // Strategy 2: Exact tax_id match
        if (!taxId.isNullOrBlank()) {
            val vendor = vendorService.findByTaxId(tenantId, taxId)
            if (vendor != null) {
                logger.debug("Vendor resolved by tax_id: {} -> {}", taxId, vendor.id)
                return vendor
            }
        }

        // Strategy 3: Fuzzy name match
        if (!name.isNullOrBlank()) {
            val match = findBestFuzzyMatch(tenantId, name)
            if (match != null) {
                logger.debug("Vendor resolved by fuzzy name: {} -> {}", name, match.id)
                return match
            }
        }

        // Strategy 4: Auto-create inactive vendor
        return autoCreateVendor(tenantId, code, taxId, name)
    }

    private suspend fun findBestFuzzyMatch(tenantId: UUID, name: String): Vendor? {
        return newSuspendedTransaction {
            val candidates = VendorTable.selectAll()
                .where { VendorTable.tenantId eq tenantId }
                .toList()
                .map { it.toVendor() }

            candidates
                .map { vendor -> vendor to FuzzyText.jaroWinkler(vendor.name, name) }
                .filter { (_, score) -> score >= FUZZY_THRESHOLD }
                .maxByOrNull { (_, score) -> score }
                ?.first
        }
    }

    private suspend fun autoCreateVendor(
        tenantId: UUID,
        code: String?,
        taxId: String?,
        name: String?,
    ): Vendor {
        val vendorName = name ?: code ?: "Unknown Vendor"
        logger.info("Auto-creating inactive vendor: {} for tenant {}", vendorName, tenantId)

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val vendorId = UUID.randomUUID()

            VendorTable.insert {
                it[VendorTable.id] = vendorId
                it[VendorTable.tenantId] = tenantId
                it[VendorTable.name] = vendorName.trim()
                it[VendorTable.code] = code?.trim()
                it[VendorTable.taxId] = taxId?.trim()
                it[VendorTable.isActive] = false
                it[VendorTable.createdAt] = now
                it[VendorTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "vendor",
                entityId = vendorId,
                action = "auto_created",
                newValues = """{"name":"$vendorName","code":${code?.let{"\"$it\""} ?: "null"},"is_active":false}""",
            )

            VendorTable.selectAll()
                .where {
                    (VendorTable.id eq vendorId) and (VendorTable.tenantId eq tenantId)
                }
                .single()
                .toVendor()
        }
    }
}

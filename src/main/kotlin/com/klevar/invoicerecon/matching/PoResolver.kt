package com.klevar.invoicerecon.matching

import java.util.UUID

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil

import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.shared.FuzzyText

/**
 * Phase 1: PO Resolution.
 *
 * Takes an invoice's PO reference and tenant context,
 * finds the best matching PO using a strategy chain:
 *   1. Exact match on po_number (confidence 1.0)
 *   2. Normalized match — strip whitespace + PO prefixes (confidence 0.95)
 *   3. Fuzzy match via Jaro-Winkler > 0.70 (confidence = similarity)
 *   4. Vendor + amount within 5% tolerance (confidence 0.65)
 *   5. Vendor + date within 90 days (confidence 0.50)
 *   6. No match (confidence 0.0)
 */
class PoResolver {

    /**
     * Resolves the best matching PO for the given invoice context.
     *
     * @param tenantId Tenant scope
     * @param poReference Invoice PO reference (may be null)
     * @param vendorId Invoice vendor ID
     * @param invoiceAmount Invoice total amount in cents
     * @param invoiceDate Invoice date
     * @return PoResolution with matched PO ID, confidence, and method
     */
    suspend fun resolve(
        tenantId: UUID,
        poReference: String?,
        vendorId: UUID,
        invoiceAmount: Long,
        invoiceDate: LocalDate,
    ): PoResolution = newSuspendedTransaction {
        // Strategy 1: Indexed exact match before loading all tenant POs
        if (poReference != null) {
            val exactRow = PurchaseOrderTable.selectAll()
                .where {
                    (PurchaseOrderTable.tenantId eq tenantId) and
                        (PurchaseOrderTable.poNumber eq poReference)
                }
                .limit(1)
                .firstOrNull()
            if (exactRow != null) {
                return@newSuspendedTransaction PoResolution(
                    poId = exactRow[PurchaseOrderTable.id],
                    confidence = 1.0,
                    method = "exact",
                )
            }
        }

        val tenantPos = PurchaseOrderTable.selectAll()
            .where { PurchaseOrderTable.tenantId eq tenantId }
            .toList()

        if (tenantPos.isEmpty()) {
            return@newSuspendedTransaction PoResolution(null, 0.0, "none")
        }

        // Strategy 2: Normalized match
        if (poReference != null) {
            val normalizedRef = normalize(poReference)
            val normalized = tenantPos.firstOrNull { row ->
                normalize(row[PurchaseOrderTable.poNumber]) == normalizedRef
            }
            if (normalized != null) {
                return@newSuspendedTransaction PoResolution(
                    poId = normalized[PurchaseOrderTable.id],
                    confidence = 0.95,
                    method = "normalized",
                )
            }
        }

        // Strategy 3: Fuzzy match via Jaro-Winkler > 0.70
        if (poReference != null) {
            var bestFuzzyScore = 0.0
            var bestFuzzyRow: org.jetbrains.exposed.sql.ResultRow? = null
            for (row in tenantPos) {
                val score = FuzzyText.jaroWinkler(
                    poReference,
                    row[PurchaseOrderTable.poNumber],
                )
                if (score > 0.70 && score > bestFuzzyScore) {
                    bestFuzzyScore = score
                    bestFuzzyRow = row
                }
            }
            if (bestFuzzyRow != null) {
                return@newSuspendedTransaction PoResolution(
                    poId = bestFuzzyRow[PurchaseOrderTable.id],
                    confidence = bestFuzzyScore,
                    method = "fuzzy",
                )
            }
        }

        // Strategy 4: Vendor + amount within 5% tolerance
        val vendorPos = tenantPos.filter { row ->
            row[PurchaseOrderTable.vendorId] == vendorId
        }
        val amountMatch = vendorPos.firstOrNull { row ->
            val poAmount = row[PurchaseOrderTable.totalAmount]
            isWithinPercent(invoiceAmount, poAmount, 5.0)
        }
        if (amountMatch != null) {
            return@newSuspendedTransaction PoResolution(
                poId = amountMatch[PurchaseOrderTable.id],
                confidence = 0.65,
                method = "vendor_amount",
            )
        }

        // Strategy 5: Vendor + date within 90 days
        val dateMatch = vendorPos.firstOrNull { row ->
            val poDate = row[PurchaseOrderTable.issuedDate]
            val daysDiff = kotlin.math.abs(poDate.daysUntil(invoiceDate))
            daysDiff <= PO_LOOKUP_DAYS
        }
        if (dateMatch != null) {
            return@newSuspendedTransaction PoResolution(
                poId = dateMatch[PurchaseOrderTable.id],
                confidence = 0.50,
                method = "vendor_date",
            )
        }

        PoResolution(null, 0.0, "none")
    }

    companion object {
        private const val PO_LOOKUP_DAYS = 90

        /** Regex patterns for PO prefixes to strip during normalization. */
        private val PO_PREFIX_REGEX = Regex(
            """^(PO[-#\s]*)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Normalizes a PO reference: trim, remove PO prefixes, strip whitespace.
         */
        internal fun normalize(value: String): String {
            return value
                .trim()
                .replace(PO_PREFIX_REGEX, "")
                .replace("\\s+".toRegex(), "")
                .lowercase()
        }

        /**
         * Returns true if [a] and [b] are within [percent]% of each other.
         */
        internal fun isWithinPercent(a: Long, b: Long, percent: Double): Boolean {
            if (b == 0L && a == 0L) return true
            if (b == 0L) return false
            val diff = kotlin.math.abs(a - b).toDouble()
            val threshold = kotlin.math.abs(b) * (percent / 100.0)
            return diff <= threshold
        }
    }
}

/**
 * Result of PO resolution: matched PO ID, confidence score, and resolution method.
 */
data class PoResolution(
    val poId: UUID?,
    val confidence: Double,
    val method: String,
)

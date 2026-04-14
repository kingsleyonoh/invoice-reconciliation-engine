package com.klevar.invoicerecon.vendor

import java.util.UUID

import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.lowerCase
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.Json

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination

/**
 * Vendor CRUD operations with fuzzy name search and cursor-based pagination.
 *
 * All queries are scoped by tenant_id. Uses newSuspendedTransaction for
 * coroutine-compatible DB access.
 */
class VendorService {

    private val logger = LoggerFactory.getLogger(VendorService::class.java)

    /**
     * Creates a new vendor for the given tenant.
     */
    suspend fun create(tenantId: UUID, request: CreateVendorRequest): Vendor {
        require(request.name.isNotBlank()) { "Vendor name must not be blank" }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val vendorId = UUID.randomUUID()

            VendorTable.insert {
                it[VendorTable.id] = vendorId
                it[VendorTable.tenantId] = tenantId
                it[VendorTable.name] = request.name.trim()
                it[VendorTable.code] = request.code?.trim()
                it[VendorTable.taxId] = request.taxId?.trim()
                it[VendorTable.defaultCurrency] = request.defaultCurrency ?: "EUR"
                it[VendorTable.paymentTermsDays] = request.paymentTermsDays ?: 30
                it[VendorTable.metadata] = request.metadata ?: "{}"
                it[VendorTable.isActive] = true
                it[VendorTable.createdAt] = now
                it[VendorTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "vendor",
                entityId = vendorId,
                action = "created",
                newValues = Json.encodeToString(CreateVendorRequest.serializer(), request),
            )

            logger.debug("Created vendor {} for tenant {}", vendorId, tenantId)

            VendorTable.selectAll()
                .where { (VendorTable.id eq vendorId) and (VendorTable.tenantId eq tenantId) }
                .single()
                .toVendor()
        }
    }

    /**
     * Returns a vendor by ID, scoped to the given tenant.
     */
    suspend fun getById(tenantId: UUID, id: UUID): Vendor? {
        return newSuspendedTransaction {
            VendorTable.selectAll()
                .where { (VendorTable.id eq id) and (VendorTable.tenantId eq tenantId) }
                .singleOrNull()
                ?.toVendor()
        }
    }

    /**
     * Lists vendors for a tenant with optional filters and cursor-based pagination.
     */
    suspend fun list(
        tenantId: UUID,
        search: String? = null,
        active: Boolean? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<Vendor> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = VendorTable.selectAll()
                .where { VendorTable.tenantId eq tenantId }

            if (active != null) {
                query.andWhere { VendorTable.isActive eq active }
            }

            if (!search.isNullOrBlank()) {
                val searchLower = search.trim().lowercase()
                query.andWhere { VendorTable.name.lowerCase() like "%${searchLower}%" }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (VendorTable.createdAt less cursorInstant) or
                        ((VendorTable.createdAt eq cursorInstant) and
                            (VendorTable.id less cursorId))
                }
            }

            query.orderBy(VendorTable.createdAt, SortOrder.DESC)
                .orderBy(VendorTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toVendor() }

            val nextCursor = if (hasMore && items.isNotEmpty()) {
                val last = items.last()
                Pagination.encodeCursor(
                    createdAt = kotlinx.datetime.Instant.parse(last.createdAt),
                    id = last.id,
                )
            } else null

            PageResult(items = items, nextCursor = nextCursor, hasMore = hasMore)
        }
    }

    /**
     * Updates a vendor's fields. Only non-null fields in the request are updated.
     */
    suspend fun update(tenantId: UUID, id: UUID, request: UpdateVendorRequest): Vendor? {
        return newSuspendedTransaction {
            val existing = VendorTable.selectAll()
                .where { (VendorTable.id eq id) and (VendorTable.tenantId eq tenantId) }
                .singleOrNull() ?: return@newSuspendedTransaction null

            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            VendorTable.update(
                where = { (VendorTable.id eq id) and (VendorTable.tenantId eq tenantId) }
            ) {
                request.name?.let { name -> it[VendorTable.name] = name.trim() }
                if (request.code != null) it[VendorTable.code] = request.code.trim()
                if (request.taxId != null) it[VendorTable.taxId] = request.taxId.trim()
                request.defaultCurrency?.let { curr -> it[VendorTable.defaultCurrency] = curr }
                request.paymentTermsDays?.let { days -> it[VendorTable.paymentTermsDays] = days }
                request.metadata?.let { meta -> it[VendorTable.metadata] = meta }
                request.isActive?.let { active -> it[VendorTable.isActive] = active }
                it[VendorTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "vendor",
                entityId = id,
                action = "updated",
                oldValues = Json.encodeToString(
                    Vendor.serializer(),
                    existing.toVendor(),
                ),
                newValues = Json.encodeToString(
                    UpdateVendorRequest.serializer(),
                    request,
                ),
            )

            logger.debug("Updated vendor {} for tenant {}", id, tenantId)

            VendorTable.selectAll()
                .where { (VendorTable.id eq id) and (VendorTable.tenantId eq tenantId) }
                .single()
                .toVendor()
        }
    }

    /**
     * Fuzzy search for vendors by name using pg_trgm similarity.
     * Falls back to in-memory Jaro-Winkler if pg_trgm is not available.
     */
    suspend fun fuzzySearch(tenantId: UUID, name: String): List<Vendor> {
        return newSuspendedTransaction {
            val searchTerm = name.trim()
            VendorTable.selectAll()
                .where { VendorTable.tenantId eq tenantId }
                .toList()
                .map { it.toVendor() }
                .filter {
                    com.klevar.invoicerecon.shared.FuzzyText.jaroWinkler(
                        it.name, searchTerm
                    ) >= 0.7
                }
                .sortedByDescending {
                    com.klevar.invoicerecon.shared.FuzzyText.jaroWinkler(
                        it.name, searchTerm
                    )
                }
        }
    }

    /**
     * Finds a vendor by code within the tenant.
     */
    suspend fun findByCode(tenantId: UUID, code: String): Vendor? {
        return newSuspendedTransaction {
            VendorTable.selectAll()
                .where {
                    (VendorTable.tenantId eq tenantId) and (VendorTable.code eq code)
                }
                .singleOrNull()
                ?.toVendor()
        }
    }

    /**
     * Finds a vendor by tax ID within the tenant.
     */
    suspend fun findByTaxId(tenantId: UUID, taxId: String): Vendor? {
        return newSuspendedTransaction {
            VendorTable.selectAll()
                .where {
                    (VendorTable.tenantId eq tenantId) and (VendorTable.taxId eq taxId)
                }
                .singleOrNull()
                ?.toVendor()
        }
    }
}

/**
 * Maps an Exposed ResultRow to a Vendor data class.
 */
internal fun ResultRow.toVendor(): Vendor = Vendor(
    id = this[VendorTable.id].toString(),
    tenantId = this[VendorTable.tenantId].toString(),
    name = this[VendorTable.name],
    code = this[VendorTable.code],
    taxId = this[VendorTable.taxId],
    defaultCurrency = this[VendorTable.defaultCurrency],
    paymentTermsDays = this[VendorTable.paymentTermsDays],
    metadata = this[VendorTable.metadata],
    isActive = this[VendorTable.isActive],
    createdAt = this[VendorTable.createdAt].toInstant().toString(),
    updatedAt = this[VendorTable.updatedAt].toInstant().toString(),
)

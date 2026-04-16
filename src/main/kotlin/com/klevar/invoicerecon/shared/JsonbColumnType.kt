package com.klevar.invoicerecon.shared

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.ColumnType
import org.jetbrains.exposed.sql.Table
import org.postgresql.util.PGobject

/**
 * Custom Exposed column type for PostgreSQL JSONB columns.
 *
 * Exposed's built-in `text()` maps to TEXT which causes type mismatches
 * when the actual database column is JSONB (created by Flyway migrations).
 * This column type properly handles the PostgreSQL JSONB wire format using PGobject.
 */
class JsonbColumnType : ColumnType<String>() {

    override fun sqlType(): String = "JSONB"

    override fun valueFromDB(value: Any): String = when (value) {
        is PGobject -> value.value ?: "{}"
        is String -> value
        else -> value.toString()
    }

    override fun notNullValueToDB(value: String): Any {
        val pgObject = PGobject()
        pgObject.type = "jsonb"
        pgObject.value = value
        return pgObject
    }

    override fun nonNullValueToString(value: String): String = "'${value.replace("'", "''")}'"

    override fun nonNullValueAsDefaultString(value: String): String =
        "'${value.replace("'", "''")}'::jsonb"
}

/**
 * Declares a JSONB column that stores/retrieves as a String.
 * Use this instead of `text()` for any column declared as JSONB in Flyway migrations.
 */
fun Table.jsonbText(name: String): Column<String> =
    registerColumn(name, JsonbColumnType())

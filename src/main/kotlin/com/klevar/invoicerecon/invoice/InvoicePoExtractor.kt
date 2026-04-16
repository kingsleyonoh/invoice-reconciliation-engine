package com.klevar.invoicerecon.invoice

/**
 * Extracts PO references from invoice line descriptions using regex patterns.
 *
 * When an invoice has no explicit po_reference, this utility scans all line
 * descriptions for common PO patterns and returns the first match found.
 *
 * Patterns (case-insensitive):
 *   - PO-\d+       (e.g., PO-12345)
 *   - PO#\d+       (e.g., PO#67890)
 *   - PO \d+       (e.g., PO 54321)
 *   - PO\d+        (e.g., PO99999) — only when preceded by word boundary
 *   - Purchase Order \d+ (e.g., Purchase Order 11111)
 */
object InvoicePoExtractor {

    // Word-boundary anchored patterns to avoid matching "EXPO2025" etc.
    // Order matters: "Purchase Order" first (longest), then PO variants.
    private val PO_PATTERNS = listOf(
        Regex("""(?i)\bPurchase Order \d+"""),
        Regex("""(?i)\bPO-\d+"""),
        Regex("""(?i)\bPO#\d+"""),
        Regex("""(?i)\bPO \d+"""),
        Regex("""(?i)\bPO\d+"""),
    )

    /**
     * Scans line descriptions for PO reference patterns.
     *
     * @param descriptions List of line description strings to scan
     * @return The first PO reference found, or null if none match
     */
    fun extractPoReference(descriptions: List<String>): String? {
        for (desc in descriptions) {
            for (pattern in PO_PATTERNS) {
                val match = pattern.find(desc)
                if (match != null) {
                    return match.value
                }
            }
        }
        return null
    }
}

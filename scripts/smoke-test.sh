#!/usr/bin/env bash
# E2E smoke test — hits every endpoint with real data, reports pass/fail.
# Uses /tmp/body to pass response body between the req helper and the main script.

BASE=${BASE_URL:-http://localhost:8090}
BODYFILE=/tmp/smoke-body
PASS=0
FAIL=0
FAILED=()

check() {
    local name="$1" expected="$2" actual="$3"
    if [ "$actual" = "$expected" ]; then
        echo "  PASS $name (HTTP $actual)"
        PASS=$((PASS+1))
    else
        echo "  FAIL $name — expected $expected, got $actual"
        head -c 200 "$BODYFILE" 2>/dev/null; echo
        FAIL=$((FAIL+1))
        FAILED+=("$name")
    fi
}

# req METHOD PATH [AUTH_KEY] [DATA] — returns status, writes body to $BODYFILE
req() {
    local method="$1" path="$2" key="$3" data="$4"
    if [ -n "$key" ] && [ -n "$data" ]; then
        curl -s -o "$BODYFILE" -w "%{http_code}" -X "$method" "$BASE$path" -H "X-API-Key: $key" -H "Content-Type: application/json" -d "$data"
    elif [ -n "$key" ]; then
        curl -s -o "$BODYFILE" -w "%{http_code}" -X "$method" "$BASE$path" -H "X-API-Key: $key"
    elif [ -n "$data" ]; then
        curl -s -o "$BODYFILE" -w "%{http_code}" -X "$method" "$BASE$path" -H "Content-Type: application/json" -d "$data"
    else
        curl -s -o "$BODYFILE" -w "%{http_code}" -X "$method" "$BASE$path"
    fi
}

jget() { python -c "import sys,json; print(json.load(sys.stdin)$1)" < "$BODYFILE" 2>/dev/null; }

echo "========================================"
echo "E2E Smoke Test — Invoice Recon Engine"
echo "========================================"

# HEALTH
echo; echo "### HEALTH"
check "GET /health" 200 $(req GET /health)
check "GET /health/db" 200 $(req GET /health/db)
check "GET /health/ready" 200 $(req GET /health/ready)

# AUTH REJECTIONS
echo; echo "### AUTH REJECTIONS"
check "No API key → 401" 401 $(req GET /api/vendors)
check "Bogus API key → 401" 401 $(req GET /api/vendors "bogus")

# TENANT
echo; echo "### TENANT"
check "POST /api/tenants/register" 201 $(req POST /api/tenants/register "" '{"name":"Acme Finance"}')
KEY=$(jget "['apiKey']")
TENANT_ID=$(jget "['id']")
echo "  → API key: ${KEY:0:24}..."

check "GET /api/tenants/me" 200 $(req GET /api/tenants/me "$KEY")
check "PUT /api/tenants/me/settings" 200 $(req PUT /api/tenants/me/settings "$KEY" '{"settings":{"approval_email":"cfo@acme.com"}}')

# VENDORS
echo; echo "### VENDORS"
check "POST /api/vendors (Acme)" 201 $(req POST /api/vendors "$KEY" '{"name":"Acme Supplies","code":"ACME","tax_id":"VAT-123","default_currency":"EUR"}')
V1=$(jget "['id']")
check "POST /api/vendors (Globex)" 201 $(req POST /api/vendors "$KEY" '{"name":"Globex Corp","code":"GLOBEX","default_currency":"USD"}')
V2=$(jget "['id']")
check "GET /api/vendors" 200 $(req GET /api/vendors "$KEY")
check "GET /api/vendors/:id" 200 $(req GET "/api/vendors/$V1" "$KEY")
check "PUT /api/vendors/:id" 200 $(req PUT "/api/vendors/$V1" "$KEY" '{"payment_terms_days":45}')
check "GET /api/vendors?search=Acme" 200 $(req GET "/api/vendors?search=Acme" "$KEY")

# PURCHASE ORDERS
echo; echo "### PURCHASE ORDERS"
PO1_BODY="{\"vendor_id\":\"$V1\",\"po_number\":\"PO-2026-001\",\"issued_date\":\"2026-04-01\",\"currency\":\"EUR\",\"total_amount\":99900,\"lines\":[{\"line_number\":1,\"item_code\":\"WIDGET-A\",\"description\":\"Widget A\",\"quantity\":\"10\",\"unit_price\":9990}]}"
check "POST /api/purchase-orders" 201 $(req POST /api/purchase-orders "$KEY" "$PO1_BODY")
PO1=$(jget "['id']")
PO1_LINE=$(jget "['lines'][0]['id']")

PO2_BODY="{\"vendor_id\":\"$V1\",\"po_number\":\"PO-2026-002\",\"issued_date\":\"2026-04-02\",\"currency\":\"EUR\",\"total_amount\":50000,\"lines\":[{\"line_number\":1,\"item_code\":\"GADGET-X\",\"description\":\"Gadget X\",\"quantity\":\"5\",\"unit_price\":10000}]}"
check "POST /api/purchase-orders (2nd)" 201 $(req POST /api/purchase-orders "$KEY" "$PO2_BODY")
PO2=$(jget "['id']")
PO2_LINE=$(jget "['lines'][0]['id']")

check "GET /api/purchase-orders" 200 $(req GET /api/purchase-orders "$KEY")
check "GET /api/purchase-orders/:id" 200 $(req GET "/api/purchase-orders/$PO1" "$KEY")
check "PUT /api/purchase-orders/:id" 200 $(req PUT "/api/purchase-orders/$PO1" "$KEY" '{"notes":"updated"}')

# CSV Import
CSV_FILE=/tmp/po-import.csv
cat > "$CSV_FILE" <<EOF
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-CSV-001,ACME,2026-04-15,2026-04-30,EUR,BOLT-5,5mm bolts,100,50
PO-CSV-001,ACME,2026-04-15,2026-04-30,EUR,NUT-5,5mm nuts,100,25
EOF
CSV_STATUS=$(curl -s -o "$BODYFILE" -w "%{http_code}" -X POST "$BASE/api/purchase-orders/import" -H "X-API-Key: $KEY" -F "file=@$CSV_FILE")
check "POST /api/purchase-orders/import (CSV)" 200 "$CSV_STATUS"

# GOODS RECEIPTS
echo; echo "### GOODS RECEIPTS"
check "POST /api/goods-receipts (GR-001)" 201 $(req POST /api/goods-receipts "$KEY" "{\"purchase_order_id\":\"$PO1\",\"receipt_number\":\"GR-001\",\"received_date\":\"2026-04-05\",\"lines\":[{\"po_line_id\":\"$PO1_LINE\",\"quantity\":\"10\"}]}")
GR1=$(jget "['id']")
check "POST /api/goods-receipts (GR-002)" 201 $(req POST /api/goods-receipts "$KEY" "{\"purchase_order_id\":\"$PO2\",\"receipt_number\":\"GR-002\",\"received_date\":\"2026-04-06\",\"lines\":[{\"po_line_id\":\"$PO2_LINE\",\"quantity\":\"5\"}]}")
check "GET /api/goods-receipts" 200 $(req GET /api/goods-receipts "$KEY")
check "GET /api/goods-receipts/:id" 200 $(req GET "/api/goods-receipts/$GR1" "$KEY")
check "GET /api/goods-receipts?po_id=" 200 $(req GET "/api/goods-receipts?po_id=$PO1" "$KEY")

# INVOICES
echo; echo "### INVOICES"
check "POST /api/invoices (perfect match)" 201 $(req POST /api/invoices "$KEY" "{\"vendor_id\":\"$V1\",\"invoice_number\":\"INV-001\",\"invoice_date\":\"2026-04-10\",\"po_reference\":\"PO-2026-001\",\"currency\":\"EUR\",\"subtotal\":99900,\"tax_amount\":0,\"total_amount\":99900,\"lines\":[{\"line_number\":1,\"item_code\":\"WIDGET-A\",\"description\":\"Widget A\",\"quantity\":\"10\",\"unit_price\":9990}]}")
INV1=$(jget "['id']")

check "POST /api/invoices (price mismatch)" 201 $(req POST /api/invoices "$KEY" "{\"vendor_id\":\"$V1\",\"invoice_number\":\"INV-002\",\"invoice_date\":\"2026-04-11\",\"po_reference\":\"PO-2026-002\",\"currency\":\"EUR\",\"subtotal\":55000,\"tax_amount\":0,\"total_amount\":55000,\"lines\":[{\"line_number\":1,\"item_code\":\"GADGET-X\",\"description\":\"Gadget X\",\"quantity\":\"5\",\"unit_price\":11000}]}")
INV2=$(jget "['id']")

check "POST /api/invoices (no matching PO)" 201 $(req POST /api/invoices "$KEY" "{\"vendor_id\":\"$V1\",\"invoice_number\":\"INV-003\",\"invoice_date\":\"2026-04-12\",\"po_reference\":\"PO-NONEXISTENT\",\"currency\":\"EUR\",\"subtotal\":10000,\"tax_amount\":0,\"total_amount\":10000,\"lines\":[{\"line_number\":1,\"description\":\"Unknown\",\"quantity\":\"1\",\"unit_price\":10000}]}")
INV3=$(jget "['id']")

check "Duplicate invoice → 409" 409 $(req POST /api/invoices "$KEY" "{\"vendor_id\":\"$V1\",\"invoice_number\":\"INV-001\",\"invoice_date\":\"2026-04-10\",\"currency\":\"EUR\",\"subtotal\":99900,\"tax_amount\":0,\"total_amount\":99900,\"lines\":[{\"line_number\":1,\"description\":\"X\",\"quantity\":\"1\",\"unit_price\":99900}]}")

check "GET /api/invoices" 200 $(req GET /api/invoices "$KEY")
check "GET /api/invoices/:id" 200 $(req GET "/api/invoices/$INV1" "$KEY")
check "GET /api/invoices?status=pending" 200 $(req GET "/api/invoices?status=pending" "$KEY")

# MATCHING
echo; echo "### MATCHING"
check "POST /api/match/run" 200 $(req POST /api/match/run "$KEY" "{\"invoice_ids\":[\"$INV1\",\"$INV2\",\"$INV3\"]}")
RUN=$(jget "['match_run_id']")

sleep 3

check "GET /api/match/runs" 200 $(req GET /api/match/runs "$KEY")
check "GET /api/match/runs/:id" 200 $(req GET "/api/match/runs/$RUN" "$KEY")

# Verify invoice outcomes
req GET "/api/invoices/$INV1" "$KEY" > /dev/null; STATUS1=$(jget "['status']"); CONF1=$(jget "['match_confidence']")
req GET "/api/invoices/$INV2" "$KEY" > /dev/null; STATUS2=$(jget "['status']"); CONF2=$(jget "['match_confidence']")
req GET "/api/invoices/$INV3" "$KEY" > /dev/null; STATUS3=$(jget "['status']"); CONF3=$(jget "['match_confidence']")
echo "  INV1 perfect match     → status=$STATUS1 confidence=$CONF1"
echo "  INV2 price mismatch    → status=$STATUS2 confidence=$CONF2"
echo "  INV3 no matching PO    → status=$STATUS3 confidence=$CONF3"

if [ "$STATUS1" = "matched" ] || [ "$STATUS1" = "approved" ]; then echo "  PASS INV1 match outcome ($STATUS1)"; PASS=$((PASS+1)); else echo "  FAIL INV1 status=$STATUS1 (expected matched or approved)"; FAIL=$((FAIL+1)); FAILED+=("INV1 match outcome"); fi
[ "$STATUS3" = "unmatched" ] && { echo "  PASS INV3 unmatched correctly"; PASS=$((PASS+1)); } || { echo "  FAIL INV3 status=$STATUS3 (expected unmatched)"; FAIL=$((FAIL+1)); FAILED+=("INV3 match outcome"); }

# DISCREPANCIES
echo; echo "### DISCREPANCIES"
check "GET /api/discrepancies" 200 $(req GET /api/discrepancies "$KEY")
DCOUNT=$(python -c "import sys,json; d=json.load(sys.stdin); print(len(d.get('items',[])))" < "$BODYFILE" 2>/dev/null)
echo "  → Discrepancies created: $DCOUNT"
if [ "$DCOUNT" != "0" ] && [ -n "$DCOUNT" ]; then
    D1=$(python -c "import sys,json; d=json.load(sys.stdin); print(d['items'][0]['id'])" < "$BODYFILE" 2>/dev/null)
    check "GET /api/discrepancies/:id" 200 $(req GET "/api/discrepancies/$D1" "$KEY")
    check "PATCH /api/discrepancies/:id (waive)" 200 $(req PATCH "/api/discrepancies/$D1" "$KEY" '{"status":"waived","resolution_notes":"CFO signoff","resolved_by":"cfo@acme.com"}')
fi
check "GET /api/discrepancies?severity=high" 200 $(req GET "/api/discrepancies?severity=high" "$KEY")

# APPROVALS
echo; echo "### APPROVALS"
check "GET /api/approvals" 200 $(req GET /api/approvals "$KEY")
ACOUNT=$(python -c "import sys,json; d=json.load(sys.stdin); print(len(d.get('items',[])))" < "$BODYFILE" 2>/dev/null)
echo "  → Approvals created: $ACOUNT"
if [ "$ACOUNT" != "0" ] && [ -n "$ACOUNT" ]; then
    A1=$(python -c "import sys,json; d=json.load(sys.stdin); print(d['items'][0]['id'])" < "$BODYFILE" 2>/dev/null)
    check "POST /api/approvals/:id/approve" 200 $(req POST "/api/approvals/$A1/approve" "$KEY" '{"reason":"looks good"}')
fi

# REPORTS
echo; echo "### REPORTS"
check "GET /api/reports/aging" 200 $(req GET /api/reports/aging "$KEY")
check "GET /api/reports/vendor-performance" 200 $(req GET /api/reports/vendor-performance "$KEY")
check "GET /api/reports/match-summary" 200 $(req GET /api/reports/match-summary "$KEY")
check "GET /api/stats" 200 $(req GET /api/stats "$KEY")
echo "  Stats: $(cat $BODYFILE)"

# RATE LIMITING
echo; echo "### RATE LIMITING"
RL_HIT=0
for i in 1 2 3 4 5 6 7 8 9 10; do
    S=$(req POST /api/tenants/register "" "{\"name\":\"Rate$i\"}")
    if [ "$S" = "429" ]; then RL_HIT=1; echo "  Hit 429 on call $i"; break; fi
done
if [ "$RL_HIT" = "1" ]; then
    echo "  PASS Rate limit triggers HTTP 429"
    PASS=$((PASS+1))
else
    echo "  FAIL Rate limit never triggered in 10 calls"
    FAIL=$((FAIL+1)); FAILED+=("Rate limiting")
fi

# SUMMARY
echo
echo "========================================"
echo "RESULTS: $PASS passed / $FAIL failed"
echo "========================================"
if [ $FAIL -gt 0 ]; then
    echo "Failed:"
    for t in "${FAILED[@]}"; do echo "  - $t"; done
    exit 1
fi

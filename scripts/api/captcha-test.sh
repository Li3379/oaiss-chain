#!/bin/bash
# Captcha - Generate, Verify
# Covers: CaptchaController [/captcha/*]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
source "$SCRIPT_DIR/test-helpers.sh"

echo "=== Captcha Test ==="
echo ""

# --- Generate captcha ---
echo "[1/2] Generate captcha..."
RESP_GEN=$(curl -s $CURL_OPTS "$BASE_URL/captcha/generate")
TEST_ID=$((TEST_ID + 1))
if echo "$RESP_GEN" | grep -qF '"data"'; then
    echo "  [PASS] Test $TEST_ID: Captcha generate returns data"
    PASS=$((PASS + 1))
else
    echo "  [INFO] Test $TEST_ID: Captcha generate response: $(echo "$RESP_GEN" | head -c 200)"
    FAIL=$((FAIL + 1))
fi
echo ""

# --- Verify captcha (expected to fail with random code) ---
echo "[2/2] Verify captcha (negative test)..."
RESP_VERIFY=$(curl -s $CURL_OPTS -X POST "$BASE_URL/captcha/verify" \
    -H "Content-Type: application/json" \
    -d '{"captchaKey":"test-uuid","captchaCode":"000000"}')
TEST_ID=$((TEST_ID + 1))
VERIFY_DATA=$(extract_field "$RESP_VERIFY" "data")
if [[ "$VERIFY_DATA" == "false" ]]; then
    echo "  [PASS] Test $TEST_ID: Invalid captcha correctly rejected (data=false)"
    PASS=$((PASS + 1))
else
    echo "  [FAIL] Test $TEST_ID: Invalid captcha expected data=false, got $VERIFY_DATA"
    FAIL=$((FAIL + 1))
fi
echo ""

print_summary
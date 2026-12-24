#!/usr/bin/env bash
# Local end-to-end smoke test for CozyTing webhook router.
# Usage: smoke-test.sh [--dry-run]
# Never prints GITHUB_WEBHOOK_SECRET or GitHub App tokens.

set -euo pipefail

DRY_RUN=true
for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=true ;;
    *) echo "Usage: $0 [--dry-run]" >&2; exit 2 ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${COZYTING_WEBHOOK_ENV:-$HOME/.config/cozyting/webhook.env}"
if [ ! -f "$ENV_FILE" ]; then
  echo "FAIL: missing $ENV_FILE" >&2
  exit 1
fi

# shellcheck disable=SC1090
source "$ENV_FILE"

HOST="${LISTEN_HOST:-127.0.0.1}"
PORT="${LISTEN_PORT:-18765}"
BASE_URL="http://${HOST}:${PORT}"
REPO="${GITHUB_REPO:-JasirVoriya/cozyting}"
ALLOWED_USER="${CHATOPS_ALLOWED_USERS%%,*}"
ALLOWED_USER="${ALLOWED_USER:-JasirVoriya}"
GH_APP_TOKEN_SCRIPT="${GH_APP_TOKEN_SCRIPT:-$SCRIPT_DIR/gh-app-token.sh}"
GH_BIN="${GH_BIN:-gh}"
case "$GH_BIN" in
  /*) export PATH="$(dirname "$GH_BIN"):$PATH" ;;
esac

PASS_COUNT=0
FAIL_COUNT=0

sign_payload() {
  local payload="$1"
  python3 - "$payload" <<'PY'
import hashlib, hmac, os, sys
secret = os.environ["GITHUB_WEBHOOK_SECRET"].encode("utf-8")
body = sys.argv[1].encode("utf-8")
print("sha256=" + hmac.new(secret, body, hashlib.sha256).hexdigest())
PY
}

send_webhook() {
  local event="$1"
  local delivery="$2"
  local sig="$3"
  local body="$4"
  local dry_header=()
  if [ "$DRY_RUN" = true ]; then
    dry_header=(-H "X-Cozyting-Dry-Run: 1")
  fi
  curl -sS -w '\n%{http_code}' -X POST "${BASE_URL}/webhook" \
    -H "Content-Type: application/json" \
    -H "X-GitHub-Event: ${event}" \
    -H "X-GitHub-Delivery: ${delivery}" \
    -H "X-Hub-Signature-256: ${sig}" \
    "${dry_header[@]}" \
    --data-binary "$body"
}

run_id="$(date +%s)-$$"

echo "=== CozyTing Webhook Router Smoke Test (dry_run=${DRY_RUN}) ==="

# Pre-check /healthz
health_resp=$(curl -fsS "${BASE_URL}/healthz")
echo "[healthz] ${health_resp}"

# 1. Invalid signature -> 401
payload_1="{\"repository\":{\"full_name\":\"${REPO}\"}}"
resp_1=$(send_webhook "ping" "smoke-${run_id}-1" "sha256=0000000000000000000000000000000000000000000000000000000000000000" "$payload_1")
code_1=$(printf '%s\n' "$resp_1" | tail -n 1)
body_1=$(printf '%s\n' "$resp_1" | sed '$d')
if [ "$code_1" = "401" ]; then
  echo "[1/10] PASS: invalid signature rejected with HTTP 401 (${body_1})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[1/10] FAIL: expected HTTP 401, got ${code_1} (${body_1})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 2. Non-whitelisted user @cozyting-developer -> ignored (sender_not_whitelisted)
payload_2="{\"action\":\"created\",\"repository\":{\"full_name\":\"${REPO}\"},\"issue\":{\"number\":999},\"comment\":{\"user\":{\"login\":\"random-user\"},\"body\":\"@cozyting-developer please fix this\"}}"
sig_2=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_2")
resp_2=$(send_webhook "issue_comment" "smoke-${run_id}-2" "$sig_2" "$payload_2")
code_2=$(printf '%s\n' "$resp_2" | tail -n 1)
body_2=$(printf '%s\n' "$resp_2" | sed '$d')
if [ "$code_2" = "200" ] && printf '%s' "$body_2" | jq -e '.status == "ignored" and .reason == "sender_not_whitelisted"' >/dev/null; then
  echo "[2/10] PASS: non-whitelisted @cozyting-developer blocked (${body_2})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[2/10] FAIL: unexpected response HTTP ${code_2} (${body_2})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 3. Whitelisted user @cozyting-developer -> dispatched to developer
payload_3="{\"action\":\"created\",\"repository\":{\"full_name\":\"${REPO}\"},\"issue\":{\"number\":999},\"comment\":{\"user\":{\"login\":\"${ALLOWED_USER}\"},\"body\":\"@cozyting-developer 请修复此问题\"}}"
sig_3=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_3")
delivery_3="smoke-${run_id}-3"
resp_3=$(send_webhook "issue_comment" "$delivery_3" "$sig_3" "$payload_3")
code_3=$(printf '%s\n' "$resp_3" | tail -n 1)
body_3=$(printf '%s\n' "$resp_3" | sed '$d')
if [ "$code_3" = "200" ] && printf '%s' "$body_3" | jq -e '.status == "dispatched" and .route == "chatops_developer" and .role == "developer"' >/dev/null; then
  echo "[3/10] PASS: whitelisted @cozyting-developer routed to developer (${body_3})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[3/10] FAIL: unexpected response HTTP ${code_3} (${body_3})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 4. Duplicate X-GitHub-Delivery -> duplicate
resp_4=$(send_webhook "issue_comment" "$delivery_3" "$sig_3" "$payload_3")
code_4=$(printf '%s\n' "$resp_4" | tail -n 1)
body_4=$(printf '%s\n' "$resp_4" | sed '$d')
if [ "$code_4" = "200" ] && printf '%s' "$body_4" | jq -e '.status == "duplicate"' >/dev/null; then
  echo "[4/10] PASS: duplicate X-GitHub-Delivery deduplicated (${body_4})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[4/10] FAIL: unexpected response HTTP ${code_4} (${body_4})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 5. pull_request (closed && merged + Fixes #456 / Refs #123; Related to #789 ignored) -> pr_merged_writeback
payload_5="{\"action\":\"closed\",\"repository\":{\"full_name\":\"${REPO}\"},\"pull_request\":{\"number\":888,\"merged\":true,\"body\":\"Fix audio routing edge case.\\n\\nFixes #456\\nRefs #123\\nRelated to #789\"}}"
sig_5=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_5")
resp_5=$(send_webhook "pull_request" "smoke-${run_id}-5" "$sig_5" "$payload_5")
code_5=$(printf '%s\n' "$resp_5" | tail -n 1)
body_5=$(printf '%s\n' "$resp_5" | sed '$d')
if [ "$code_5" = "200" ] && printf '%s' "$body_5" | jq -e '.status == "dispatched" and .route == "pr_merged_writeback" and .role == "triage" and (.meta.refs_issues | index(456) != null) and (.meta.refs_issues | index(123) != null) and (.meta.refs_issues | index(789) == null)' >/dev/null; then
  echo "[5/10] PASS: merged PR with Fixes #456 and Refs #123 routed to writeback/auto-close (${body_5})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[5/10] FAIL: unexpected response HTTP ${code_5} (${body_5})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 6. All three gh-app-token.sh roles mint tokens and reach target repository
roles_ok=true
role_results=()
for role in triage developer reviewer; do
  if repo_out=$("$GH_APP_TOKEN_SCRIPT" "$role" --gh api "repos/${REPO}" --jq '.full_name' 2>/dev/null) && [ "$repo_out" = "$REPO" ]; then
    role_results+=("${role}=OK")
  else
    role_results+=("${role}=FAIL")
    roles_ok=false
  fi
done
if [ "$roles_ok" = true ]; then
  echo "[6/10] PASS: GitHub App token exchange verified (${role_results[*]})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[6/10] FAIL: GitHub App token exchange failed (${role_results[*]})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

TRIAGE_ENABLED="$(printf '%s' "$health_resp" | jq -r '.issue_triage_enabled')"

# 7. issues (opened) -> issue_triage when enabled, ignored when disabled
payload_7="{\"action\":\"opened\",\"repository\":{\"full_name\":\"${REPO}\"},\"issue\":{\"number\":997,\"state\":\"open\"}}"
sig_7=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_7")
resp_7=$(send_webhook "issues" "smoke-${run_id}-7" "$sig_7" "$payload_7")
code_7=$(printf '%s\n' "$resp_7" | tail -n 1)
body_7=$(printf '%s\n' "$resp_7" | sed '$d')
if [ "$TRIAGE_ENABLED" = "true" ]; then
  if [ "$code_7" = "200" ] && printf '%s' "$body_7" | jq -e '.status == "dispatched" and .route == "issue_triage" and .role == "triage"' >/dev/null; then
    echo "[7/10] PASS: issues.opened routed to triage (${body_7})"
    PASS_COUNT=$((PASS_COUNT + 1))
  else
    echo "[7/10] FAIL: unexpected response HTTP ${code_7} (${body_7})"
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
else
  if [ "$code_7" = "200" ] && printf '%s' "$body_7" | jq -e '.status == "ignored" and .reason == "issue_triage_disabled"' >/dev/null; then
    echo "[7/10] PASS: issues.opened ignored while triage disabled (${body_7})"
    PASS_COUNT=$((PASS_COUNT + 1))
  else
    echo "[7/10] FAIL: unexpected response HTTP ${code_7} (${body_7})"
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
fi

# 8. Non-ChatOps community comment on closed issue -> issue_comment_triage when enabled
payload_8="{\"action\":\"created\",\"repository\":{\"full_name\":\"${REPO}\"},\"issue\":{\"number\":996,\"state\":\"closed\"},\"comment\":{\"user\":{\"login\":\"community-user\",\"type\":\"User\"},\"body\":\"Still reproducing on v1.5.2\"}}"
sig_8=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_8")
resp_8=$(send_webhook "issue_comment" "smoke-${run_id}-8" "$sig_8" "$payload_8")
code_8=$(printf '%s\n' "$resp_8" | tail -n 1)
body_8=$(printf '%s\n' "$resp_8" | sed '$d')
if [ "$TRIAGE_ENABLED" = "true" ]; then
  if [ "$code_8" = "200" ] && printf '%s' "$body_8" | jq -e '.status == "dispatched" and .route == "issue_comment_triage" and .role == "triage" and .meta.issue_state == "closed"' >/dev/null; then
    echo "[8/10] PASS: community issue comment routed to triage (${body_8})"
    PASS_COUNT=$((PASS_COUNT + 1))
  else
    echo "[8/10] FAIL: unexpected response HTTP ${code_8} (${body_8})"
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
else
  if [ "$code_8" = "200" ] && printf '%s' "$body_8" | jq -e '.status == "ignored" and .reason == "issue_triage_disabled"' >/dev/null; then
    echo "[8/10] PASS: community issue comment ignored while triage disabled (${body_8})"
    PASS_COUNT=$((PASS_COUNT + 1))
  else
    echo "[8/10] FAIL: unexpected response HTTP ${code_8} (${body_8})"
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
fi

# 9. Bot comment on issue -> ignored to prevent self-trigger loop
payload_9="{\"action\":\"created\",\"repository\":{\"full_name\":\"${REPO}\"},\"issue\":{\"number\":996,\"state\":\"open\"},\"comment\":{\"user\":{\"login\":\"cozyting-triage[bot]\",\"type\":\"Bot\"},\"body\":\"Automated triage summary\"}}"
sig_9=$(GITHUB_WEBHOOK_SECRET="$GITHUB_WEBHOOK_SECRET" sign_payload "$payload_9")
resp_9=$(send_webhook "issue_comment" "smoke-${run_id}-9" "$sig_9" "$payload_9")
code_9=$(printf '%s\n' "$resp_9" | tail -n 1)
body_9=$(printf '%s\n' "$resp_9" | sed '$d')
if [ "$TRIAGE_ENABLED" = "true" ]; then
  expected_reason_9="bot_comment_ignored"
else
  expected_reason_9="issue_triage_disabled"
fi
if [ "$code_9" = "200" ] && printf '%s' "$body_9" | jq -e --arg reason "$expected_reason_9" '.status == "ignored" and .reason == $reason' >/dev/null; then
  echo "[9/10] PASS: bot comment blocked to prevent loop (${body_9})"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[9/10] FAIL: unexpected response HTTP ${code_9} (${body_9})"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

# 10. Validate /healthz exposes auto_developer_handoff_enabled and handoff validator guards
if printf '%s' "$health_resp" | jq -e 'has("auto_developer_handoff_enabled")' >/dev/null && \
   python3 - "$SCRIPT_DIR/server.py" <<'PY'
import importlib.util, sys
spec = importlib.util.spec_from_file_location("srv", sys.argv[1])
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)
ok, out = mod.validate_triage_handoff({
    "action": "dispatch_developer",
    "issue_number": 72,
    "category": "product_ux",
    "summary": "Sync quick-switch highlight when global media is enabled",
    "scope_paths": ["android/app/src/main/java/com/cozyting/app/MainActivity.kt"],
    "acceptance_criteria": ["Single-app chip switches scope back to SINGLE_APP"],
    "touches_dev_forbidden_gate": False,
}, 72)
assert ok and isinstance(out, dict) and out["category"] == "product_ux", (ok, out)
ok_bad, reason_bad = mod.validate_triage_handoff({
    "action": "dispatch_developer",
    "issue_number": 72,
    "category": "bug",
    "summary": "Attempt CI edit",
    "scope_paths": [".github/workflows/ci.yml"],
    "acceptance_criteria": ["nope"],
    "touches_dev_forbidden_gate": False,
}, 72)
assert not ok_bad and "forbidden_scope_prefix" in str(reason_bad), (ok_bad, reason_bad)
for tricky in ("./scripts/webhook-router/server.py", "a/../.github/workflows/ci.yml", "..\\scripts\\x.sh"):
    ok_t, reason_t = mod.validate_triage_handoff({
        "action": "dispatch_developer",
        "issue_number": 72,
        "category": "bug",
        "summary": "Tricky path",
        "scope_paths": [tricky],
        "acceptance_criteria": ["nope"],
        "touches_dev_forbidden_gate": False,
    }, 72)
    assert not ok_t, (tricky, ok_t, reason_t)
PY
then
  echo "[10/10] PASS: auto_developer_handoff_enabled healthz & deterministic handoff guards verified"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "[10/10] FAIL: handoff healthz or validator guard check failed"
  FAIL_COUNT=$((FAIL_COUNT + 1))
fi

echo "=== Summary: PASS=${PASS_COUNT} FAIL=${FAIL_COUNT} ==="
[ "$FAIL_COUNT" -eq 0 ]

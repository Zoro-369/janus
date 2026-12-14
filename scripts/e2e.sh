#!/usr/bin/env bash
#
# Gatekeeper end-to-end smoke test.
#
# Provisions a throw-away organization through the management API, creates routes pointing at a
# local mock upstream, then drives requests through the gateway and checks what comes back.
#
# Needs: bash, curl, python3 (or python); docker infra + the three services already running.
# Usage: scripts/e2e.sh [--keep]      --keep: don't delete the test organization at the end
#
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

MGMT="${MGMT_URL:-http://localhost:8081}"
GW="${GATEWAY_URL:-http://localhost:8080}"
ANALYTICS="${ANALYTICS_URL:-http://localhost:8082}"
MOCK_PORT="${MOCK_PORT:-9000}"
MOCK_URL="http://127.0.0.1:$MOCK_PORT"
WAIT_TRIES="${WAIT_TRIES:-40}" # 40 x 0.5s = 20s for config changes to reach the gateway
KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

PY="$(command -v python3 || command -v python || true)"
MOCK_PID=""
PASS=0
FAIL=0
SKIP=0

# ------------------------------------------------------------------ output helpers

if [ -t 1 ]; then
  GREEN=$'\033[32m'
  RED=$'\033[31m'
  YELLOW=$'\033[33m'
  BOLD=$'\033[1m'
  RESET=$'\033[0m'
else
  GREEN=""
  RED=""
  YELLOW=""
  BOLD=""
  RESET=""
fi

section() { printf '\n%s%s%s\n' "$BOLD" "$1" "$RESET"; }
pass() {
  PASS=$((PASS + 1))
  printf '  %sPASS%s  %s\n' "$GREEN" "$RESET" "$1"
}
fail() {
  FAIL=$((FAIL + 1))
  printf '  %sFAIL%s  %s\n        %s\n' "$RED" "$RESET" "$1" "${2:-}"
}
skip() {
  SKIP=$((SKIP + 1))
  printf '  %sSKIP%s  %s\n        %s\n' "$YELLOW" "$RESET" "$1" "${2:-}"
}
die() {
  printf '%sSETUP FAILED:%s %s\n' "$RED" "$RESET" "$1" >&2
  exit 2
}

check() { if [ "$2" = "$3" ]; then pass "$1"; else fail "$1" "expected '$2', got '$3'"; fi; }
check_empty() { if [ -z "$2" ]; then pass "$1"; else fail "$1" "expected nothing, got '$2'"; fi; }
check_nonempty() { if [ -n "$2" ]; then pass "$1"; else fail "$1" "expected a value, got nothing"; fi; }

# ------------------------------------------------------------------ http / json helpers

http_status() { curl -s -o /dev/null -w '%{http_code}' --max-time 15 "$@"; }
http_body() { curl -s --max-time 15 "$@"; }
http_headers() { curl -s -D - -o /dev/null --max-time 15 "$@" | tr -d '\r'; }

# header_value <name>   reads a block of response headers on stdin, prints that header's value
header_value() {
  awk -v want="$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')" '
    { i = index($0, ":"); if (i == 0) next
      name = tolower(substr($0, 1, i - 1))
      if (name == want) { v = substr($0, i + 1); sub(/^[ \t]+/, "", v); print v; exit } }'
}

# jget '<python expression using d>'   reads JSON on stdin
jget() { "$PY" -c 'import sys, json; d = json.load(sys.stdin); print(eval(sys.argv[1]))' "$1" 2>/dev/null; }

# echoed_header <name>   reads the mock's JSON echo on stdin, prints that request header's value
echoed_header() {
  "$PY" -c 'import sys, json
d = json.load(sys.stdin)
h = {k.lower(): v for k, v in d["headers"].items()}
print(h.get(sys.argv[1].lower(), ""))' "$1" 2>/dev/null
}

# api METHOD URL TOKEN [JSON]   prints the response body, fails (and explains) on HTTP >= 400
api() {
  local method=$1 url=$2 token=$3 data=${4:-} out code body
  if [ -n "$data" ]; then
    out=$(curl -s --max-time 15 -w '\n%{http_code}' -X "$method" "$url" \
      -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -d "$data")
  else
    out=$(curl -s --max-time 15 -w '\n%{http_code}' -X "$method" "$url" -H "Authorization: Bearer $token")
  fi
  code=${out##*$'\n'}
  body=${out%$'\n'*}
  if [ -z "$code" ] || [ "$code" -ge 400 ] 2>/dev/null; then
    echo "$method $url -> HTTP ${code:-???}: $body" >&2
    return 1
  fi
  printf '%s' "$body"
}

login() { # login USER PASSWORD -> prints the JWT
  local out code body
  out=$(curl -s --max-time 15 -w '\n%{http_code}' -X POST "$MGMT/api/auth/login" \
    -H 'Content-Type: application/json' -d "{\"username\":\"$1\",\"password\":\"$2\"}")
  code=${out##*$'\n'}
  body=${out%$'\n'*}
  [ "$code" = "200" ] || {
    echo "login as $1 -> HTTP $code: $body" >&2
    return 1
  }
  printf '%s' "$body" | jget 'd["token"]'
}

# wait_for_status URL EXPECTED   polls until the gateway answers with that status
wait_for_status() {
  local url=$1 want=$2 i=0
  while [ "$i" -lt "$WAIT_TRIES" ]; do
    [ "$(http_status "$url")" = "$want" ] && return 0
    sleep 0.5
    i=$((i + 1))
  done
  return 1
}

# ------------------------------------------------------------------ mock upstream

start_mock() {
  if curl -s -o /dev/null --max-time 2 "$MOCK_URL/api/ping"; then
    echo "  using the mock upstream that is already running on port $MOCK_PORT"
    return 0
  fi
  MOCK_PORT="$MOCK_PORT" "$PY" "$SCRIPT_DIR/mock_upstream.py" >/dev/null 2>&1 &
  MOCK_PID=$!
  local i
  for i in $(seq 1 20); do
    curl -s -o /dev/null --max-time 2 "$MOCK_URL/api/ping" && return 0
    sleep 0.25
  done
  die "the mock upstream did not start on port $MOCK_PORT (is the port taken?)"
}

cleanup() {
  [ -n "$MOCK_PID" ] && kill "$MOCK_PID" 2>/dev/null
  return 0
}
trap cleanup EXIT

# ------------------------------------------------------------------ setup

create_route() { # create_route ID TARGET RPM TIMEOUT_MS METHODS_JSON RULES_JSON
  local id=$1 target=$2 rpm=$3 timeout=$4 methods=$5 rules=$6
  api POST "$MGMT/api/tenant/routes" "$TA" "{
      \"routeId\":\"$id\",\"name\":\"$id\",\"pathPattern\":\"/$SLUG/$id/**\",
      \"targetBaseUrl\":\"$target\",\"targetPathPrefix\":\"/api\",
      \"requestsPerMinute\":$rpm,\"responseTimeoutMs\":$timeout,\"active\":true,
      \"allowedMethods\":$methods,\"headerRules\":$rules}" >/dev/null ||
    die "could not create route '$id'"
}

setup() {
  section "Setup"
  [ -n "$PY" ] || die "python3 (or python) is required"

  [ "$(http_status "$MGMT/health")" = "200" ] || die "management service is not answering on $MGMT"
  [ "$(http_status "$GW/health")" = "200" ] || die "gateway is not answering on $GW"
  if [ "$(http_status "$ANALYTICS/health")" = "200" ]; then
    pass "all three services are up"
  else skip "analytics service is not up" "not needed for these tests yet"; fi

  local admin_password="${E2E_PLATFORM_ADMIN_PASSWORD:-}"
  if [ -z "$admin_password" ] && [ -f "$ROOT_DIR/.env" ]; then
    admin_password=$(grep -E '^E2E_PLATFORM_ADMIN_PASSWORD=' "$ROOT_DIR/.env" | head -1 | cut -d= -f2-)
  fi
  if [ -z "$admin_password" ] && [ -t 0 ]; then
    read -r -s -p "  platform-admin password: " admin_password
    echo
  fi
  [ -n "$admin_password" ] || die "set E2E_PLATFORM_ADMIN_PASSWORD (env var or .env) for the platform-admin account"

  start_mock

  PA=$(login platform-admin "$admin_password") || die "platform-admin login failed"
  SLUG="e2e$(date +%s)"
  local tenant_user="admin-$SLUG" tenant_pass="E2e-pass-$RANDOM$RANDOM" resp

  resp=$(api POST "$MGMT/api/platform/organizations" "$PA" "{\"name\":\"E2E $SLUG\",\"slug\":\"$SLUG\"}") ||
    die "could not create the organization"
  ORG_ID=$(printf '%s' "$resp" | jget 'd["id"]')
  api POST "$MGMT/api/platform/organizations/$ORG_ID/tenant-admin" "$PA" \
    "{\"username\":\"$tenant_user\",\"password\":\"$tenant_pass\"}" >/dev/null || die "could not create the tenant admin"
  api PATCH "$MGMT/api/platform/organizations/$ORG_ID/status" "$PA" '{"status":"ACTIVE"}' >/dev/null ||
    die "could not activate the organization"
  TA=$(login "$tenant_user" "$tenant_pass") || die "tenant admin login failed"
  pass "organization '$SLUG' created, activated, tenant admin can log in"
  TENANT_USER=$tenant_user
  TENANT_PASS=$tenant_pass

  local all_methods='["GET","POST","PUT","PATCH","DELETE","HEAD","OPTIONS"]'
  local rules='[
    {"direction":"REQUEST","action":"ADD","headerName":"X-Tenant","headerValue":"acme"},
    {"direction":"REQUEST","action":"REMOVE","headerName":"Cookie"},
    {"direction":"RESPONSE","action":"ADD","headerName":"X-Frame-Options","headerValue":"DENY"},
    {"direction":"RESPONSE","action":"REMOVE","headerName":"X-Powered-By"},
    {"direction":"REQUEST","action":"ADD","headerName":"Host","headerValue":"evil"}]'

  create_route basic "$MOCK_URL" 1000 1000 '["GET"]' '[]'
  create_route all "$MOCK_URL" 1000 1000 "$all_methods" '[]'
  create_route rules "$MOCK_URL" 1000 1000 '["GET"]' "$rules"
  create_route limited "$MOCK_URL" 3 1000 '["GET"]' '[]'
  create_route dead "http://127.0.0.1:9" 1000 1000 '["GET"]' '[]'

  # the last route is created last, so once the gateway knows it, it knows all of them
  if wait_for_status "$GW/$SLUG/dead/x" 502; then
    pass "routes reached the gateway (Kafka config propagation)"
  else die "the gateway never picked up the new routes within $((WAIT_TRIES / 2))s (is Kafka up? check the gateway log)"; fi
}

# ------------------------------------------------------------------ tests

test_routing() {
  section "Routing"
  check "unknown path returns 404" "404" "$(http_status "$GW/$SLUG/nothing-here/x")"
  check "path outside any tenant returns 404" "404" "$(http_status "$GW/definitely-not-a-route")"

  local resp
  resp=$(http_body "$GW/$SLUG/basic/users/42?x=1&n=a%20b")
  check "path is rewritten and the query string kept" "/api/users/42?x=1&n=a%20b" "$(printf '%s' "$resp" | jget 'd["path"]')"

  check "method not in allowedMethods returns 405" "405" "$(http_status -X POST "$GW/$SLUG/basic/x")"
  check "405 carries an Allow header" "GET" "$(http_headers -X POST "$GW/$SLUG/basic/x" | header_value allow)"
}

test_methods_and_bodies() {
  section "Methods and bodies"
  local resp json='{"item":"book"}'
  resp=$(http_body -X POST "$GW/$SLUG/all/orders" -H 'Content-Type: application/json' -d "$json")
  check "POST body arrives intact" "POST|$json" "$(printf '%s' "$resp" | jget 'd["method"] + "|" + d["body"]')"

  local m
  for m in PUT PATCH; do
    resp=$(http_body -X "$m" "$GW/$SLUG/all/orders/1" -H 'Content-Type: application/json' -d "{\"v\":\"$m\"}")
    check "$m body arrives intact" "$m|{\"v\":\"$m\"}" "$(printf '%s' "$resp" | jget 'd["method"] + "|" + d["body"]')"
  done

  resp=$(http_body -X PUT "$GW/$SLUG/all/orders/1" -d 'a=1&b=2') # curl sends this as a form post
  check "form-encoded PUT body survives" "a=1&b=2" "$(printf '%s' "$resp" | jget 'd["body"]')"
  [ "$(printf '%s' "$resp" | jget 'd["body"]')" = "" ] &&
    echo "        hint: Spring's form-content filter likely consumed the body before the proxy read it"

  resp=$(http_body -X DELETE "$GW/$SLUG/all/orders/1")
  check "DELETE is forwarded" "DELETE" "$(printf '%s' "$resp" | jget 'd["method"]')"
  check "OPTIONS is forwarded" "200" "$(http_status -X OPTIONS "$GW/$SLUG/all/orders")"
  check "HEAD works" "200" "$(http_status -I "$GW/$SLUG/all/orders")"

  local big
  big=$(head -c 11000000 /dev/zero | http_status -X POST "$GW/$SLUG/all/upload" \
    -H 'Content-Type: application/octet-stream' --data-binary @-)
  case "$big" in
  413) pass "a body over 10 MB is rejected with 413" ;;
  000) skip "a body over 10 MB is rejected" "the server closed the connection while curl was still uploading (normal for 413)" ;;
  *) fail "a body over 10 MB is rejected with 413" "got HTTP $big" ;;
  esac
}

test_headers() {
  section "Forwarding headers"
  local resp
  resp=$(http_body "$GW/$SLUG/basic/h" -H 'X-Forwarded-For: 6.6.6.6' -H 'X-Forwarded-Proto: https' \
    -H 'X-Correlation-Id: e2e-123')
  local xff
  xff=$(printf '%s' "$resp" | echoed_header x-forwarded-for)
  case "$xff" in "6.6.6.6, "*) pass "X-Forwarded-For is appended to, not replaced" ;;
  *) fail "X-Forwarded-For is appended to, not replaced" "upstream saw '$xff'" ;; esac
  check "a spoofed X-Forwarded-Proto is overwritten" "${GW%%://*}" "$(printf '%s' "$resp" | echoed_header x-forwarded-proto)"
  check_nonempty "X-Forwarded-Host is set" "$(printf '%s' "$resp" | echoed_header x-forwarded-host)"
  check "the correlation id reaches the upstream" "e2e-123" "$(printf '%s' "$resp" | echoed_header x-correlation-id)"
  check "the correlation id comes back to the client" "e2e-123" \
    "$(http_headers "$GW/$SLUG/basic/h" -H 'X-Correlation-Id: e2e-123' | header_value x-correlation-id)"
  check_nonempty "a correlation id is generated when the client sends none" \
    "$(http_headers "$GW/$SLUG/basic/h" | header_value x-correlation-id)"
}

test_header_rules() {
  section "Header rules"
  local resp
  resp=$(http_body "$GW/$SLUG/rules/h" -H 'Cookie: session=abc' -H 'X-Tenant: hacker')
  check "request ADD replaces the client's value" "acme" "$(printf '%s' "$resp" | echoed_header x-tenant)"
  check_empty "request REMOVE strips the header" "$(printf '%s' "$resp" | echoed_header cookie)"
  check "a rule targeting Host is ignored" "127.0.0.1:$MOCK_PORT" "$(printf '%s' "$resp" | echoed_header host)"

  local headers
  headers=$(http_headers "$GW/$SLUG/rules/h")
  check "upstream response headers pass through (route without rules)" "mock-upstream" \
    "$(http_headers "$GW/$SLUG/basic/h" | header_value x-powered-by)"
  check "response ADD sets the header" "DENY" "$(printf '%s' "$headers" | header_value x-frame-options)"
  check_empty "response REMOVE strips the upstream's X-Powered-By" "$(printf '%s' "$headers" | header_value x-powered-by)"
}

test_upstream_behaviour() {
  section "Upstream responses and failures"
  check "404 passes through" "404" "$(http_status "$GW/$SLUG/basic/status/404")"
  check "404 body passes through" "404" "$(http_body "$GW/$SLUG/basic/status/404" | jget 'd["status"]')"
  check "302 is passed through, not followed" "302" "$(http_status "$GW/$SLUG/basic/status/302")"
  check "302 keeps its Location header" "/api/somewhere-else" \
    "$(http_headers "$GW/$SLUG/basic/status/302" | header_value location)"
  check "204 passes through" "204" "$(http_status "$GW/$SLUG/basic/status/204")"

  local out status secs
  out=$(curl -s -o /dev/null --max-time 15 -w '%{http_code} %{time_total}' "$GW/$SLUG/basic/slow")
  status=${out% *}
  secs=${out#* }
  check "a slow upstream gives 504" "504" "$status"
  if awk -v t="$secs" 'BEGIN { exit !(t < 4) }'; then
    pass "...after about the route timeout (${secs}s), not the upstream's 5s"
  else fail "...after about the route timeout" "took ${secs}s"; fi

  check "an unreachable upstream gives 502" "502" "$(http_status "$GW/$SLUG/dead/x")"
}

test_rate_limit() {
  section "Rate limiting"
  local i codes=""
  for i in 1 2 3 4; do codes="$codes $(http_status "$GW/$SLUG/limited/x")"; done
  check "limit of 3/min: three pass, the fourth is rejected" "200 200 200 429" "${codes# }"
  check_nonempty "429 carries Retry-After" "$(http_headers "$GW/$SLUG/limited/x" | header_value retry-after)"
}

test_lifecycle() {
  section "Organization lifecycle reaches the gateway"
  local url="$GW/$SLUG/basic/ping"
  api PATCH "$MGMT/api/platform/organizations/$ORG_ID/status" "$PA" '{"status":"SUSPENDED"}' >/dev/null ||
    {
      fail "suspend the organization" "management call failed"
      return
    }
  if wait_for_status "$url" 404; then
    pass "suspending the organization stops its traffic"
  else fail "suspending the organization stops its traffic" "still not 404 after $((WAIT_TRIES / 2))s"; fi

  api PATCH "$MGMT/api/platform/organizations/$ORG_ID/status" "$PA" '{"status":"ACTIVE"}' >/dev/null ||
    {
      fail "reactivate the organization" "management call failed"
      return
    }
  if wait_for_status "$url" 200; then
    pass "reactivating restores it"
  else fail "reactivating restores it" "still not 200 after $((WAIT_TRIES / 2))s"; fi

  if [ "$KEEP" = "1" ]; then
    echo "  --keep: leaving organization '$SLUG' in place (tenant admin: $TENANT_USER / $TENANT_PASS)"
    return
  fi
  api DELETE "$MGMT/api/platform/organizations/$ORG_ID" "$PA" >/dev/null ||
    {
      fail "delete the organization" "management call failed"
      return
    }
  if wait_for_status "$url" 404; then
    pass "deleting the organization removes its routes"
  else fail "deleting the organization removes its routes" "still not 404 after $((WAIT_TRIES / 2))s"; fi
}

main() {
  setup
  test_routing
  test_methods_and_bodies
  test_headers
  test_header_rules
  test_upstream_behaviour
  test_rate_limit
  test_lifecycle

  printf '\n%sResult:%s %s%d passed%s, %s%d failed%s, %d skipped\n' \
    "$BOLD" "$RESET" "$GREEN" "$PASS" "$RESET" "$RED" "$FAIL" "$RESET" "$SKIP"
  [ "$FAIL" -eq 0 ]
}

# run only when executed, so the helpers can be sourced for testing
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main
  exit $?
fi

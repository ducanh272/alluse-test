#!/usr/bin/env bash
# End-to-end check of the happy path and a business failure.
# Needs: docker compose up -d --wait, and both services running (see README.md).
set -euo pipefail

cd "$(dirname "$0")/.."

ORDER_URL="${ORDER_URL:-http://localhost:8081}"
IN_STOCK="33333333-3333-3333-3333-333333333333"
NO_STOCK="22222222-2222-2222-2222-222222222222"
TIMEOUT_SECONDS=15

failures=0
pass() { echo "PASS  $1"; }
fail() { echo "FAIL  $1"; failures=$((failures + 1)); }

# Runs one SQL query and prints the result without headers or padding.
sql() {
  docker compose exec -T postgres psql -U app -d "$1" -tAc "$2"
}

# Retries a query until it returns the expected value or the timeout passes.
wait_for() {
  local db="$1" query="$2" expected="$3" description="$4" actual=""
  for _ in $(seq 1 "$TIMEOUT_SECONDS"); do
    actual="$(sql "$db" "$query")"
    if [[ "$actual" == "$expected" ]]; then
      pass "$description"
      return
    fi
    sleep 1
  done
  fail "$description (expected '$expected', got '$actual')"
}

create_order() {
  local product="$1" quantity="$2" response
  response="$(curl -sf -X POST "$ORDER_URL/orders" -H 'Content-Type: application/json' \
    -d "{\"productId\":\"$product\",\"quantity\":$quantity}")" || {
    echo "Could not reach order-service at $ORDER_URL. Is it running?" >&2
    exit 1
  }
  sed -E 's/.*"id":"([^"]+)".*/\1/' <<<"$response"
}

echo "Checking prerequisites..."
docker compose exec -T postgres pg_isready -U app >/dev/null \
  || { echo "Postgres is not running. Run: docker compose up -d --wait" >&2; exit 1; }
# Any HTTP response (even 404) means the service is up; curl fails only if nothing is listening.
curl -s -o /dev/null "http://localhost:8082/" \
  || { echo "inventory-service is not running on :8082." >&2; exit 1; }

stock_before="$(sql inventory "select available_qty from inventory where product_id = '$IN_STOCK'")"
if [[ -z "$stock_before" || "$stock_before" -lt 1 ]]; then
  echo "Product $IN_STOCK has no stock left. Reset with: docker compose down -v" >&2
  exit 1
fi

echo
echo "Happy path: order 1 x $IN_STOCK"
order="$(create_order "$IN_STOCK" 1)"
echo "      order $order"
[[ "$(sql orders "select status from orders where id = '$order'")" == "CREATED" ]] \
  && pass "order saved with status CREATED" || fail "order saved with status CREATED"
[[ "$(sql orders "select count(*) from outbox where aggregate_id = '$order'")" == "1" ]] \
  && pass "one outbox row written" || fail "one outbox row written"
wait_for orders "select published_at is not null from outbox where aggregate_id = '$order'" "t" \
  "outbox row published to Kafka"
wait_for inventory "select status from inventory_reservations where order_id = '$order'" "RESERVED" \
  "reservation RESERVED"
wait_for inventory "select available_qty from inventory where product_id = '$IN_STOCK'" \
  "$((stock_before - 1))" "stock reduced from $stock_before to $((stock_before - 1))"
event_id="$(sql orders "select event_id from outbox where aggregate_id = '$order'")"
wait_for inventory "select count(*) from processed_events where event_id = '$event_id'" "1" \
  "event recorded once in processed_events"

echo
echo "Business failure: order 1 x $NO_STOCK (no stock)"
order="$(create_order "$NO_STOCK" 1)"
echo "      order $order"
wait_for inventory "select status || '/' || failure_reason from inventory_reservations where order_id = '$order'" \
  "FAILED/INSUFFICIENT_STOCK" "reservation FAILED with INSUFFICIENT_STOCK"
wait_for inventory "select available_qty || '/' || reserved_qty from inventory where product_id = '$NO_STOCK'" \
  "0/0" "stock of $NO_STOCK unchanged"

echo
if [[ "$failures" -eq 0 ]]; then
  echo "All checks passed."
else
  echo "$failures check(s) failed."
  exit 1
fi

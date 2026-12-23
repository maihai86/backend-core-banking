#!/usr/bin/env bash
# P4 end to end on the real services: five transfers to another bank, one per behaviour of rail-simulator, then a rail
# that contradicts itself. Takes about 75 s, because the silent rail is asked again after 5, 15 and 45 s.
# Needs what e2e-p3.sh needs plus rail-simulator, and alice onboarded (run e2e-p3.sh once).
set -euo pipefail

PAY=${PAY:-http://localhost:8084}
TOKEN_URL=${TOKEN_URL:-http://localhost:18081/realms/cbs/protocol/openid-connect/token}
ALICE=a11ce000-0000-4000-8000-000000000001   # fixed in docker/keycloak/cbs-realm.json
AMOUNT=100000
FEE=2000

compose() { docker compose -f "$(dirname "$0")/compose.yml" "$@"; }
psql_in() { compose exec -T postgres psql -U postgres -d "$1" -tAc "$2"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*).*/\1/"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [ "$2" = "$3" ] || fail "$1: expected $3, got $2"; echo "ok   $1 = $3"; }
uuid() { psql_in payment "SELECT gen_random_uuid()"; }
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
booked() {
  psql_in ledger "SELECT sum(b.booked) FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                  WHERE a.code = '$1'"
}
state() { psql_in payment "SELECT status FROM payment_orders WHERE id = '$1'"; }
steps() { psql_in ledger "SELECT string_agg(entry_type, ',' ORDER BY id) FROM journal_entries WHERE order_ref = '$1'"; }
used_today() {
  psql_in payment "SELECT COALESCE(sum(l.used_amount), 0) FROM limit_counters l JOIN party_view p USING (party_id)
                   WHERE p.user_id = '$ALICE' AND l.period LIKE 'D:%'"
}
# await <order> <status> <seconds>
await() {
  local end=$((SECONDS + $3))
  while [ "$(state "$1")" != "$2" ]; do
    [ $SECONDS -lt $end ] || fail "order $1 is $(state "$1") after $3 s, expected $2"
    sleep 1
  done
}

a=$(psql_in payment "SELECT a.account_id FROM account_view a JOIN party_view p USING (party_id) WHERE p.user_id = '$ALICE'")
[ -n "$a" ] || fail "alice has no account yet, run e2e-p3.sh first"
rail=$(curl -fsS "$TOKEN_URL" -d grant_type=client_credentials -d client_id=rail-simulator \
  -d client_secret=rail-simulator | field access_token)
alice=$(curl -fsS "$TOKEN_URL" -d grant_type=password -d client_id=channel-demo -d username=alice -d password=alice |
  field access_token)

expect "deposit" "$(status -X POST "$PAY/rail/credits" -H "Authorization: Bearer $rail" -H 'Content-Type: application/json' \
  -d "{\"railRef\":\"$(uuid)\",\"creditorAccountId\":\"$a\",\"amount\":1000000,\"currency\":\"VND\"}")" 201
a0=$(booked "2101:CASA:$a"); clearing0=$(booked 2301:Outbound-Clearing); napas0=$(booked 1102:Settlement-NAPAS)
fee0=$(booked 4101:Fee-Income); used0=$(used_today)

# send <key> <creditor account number>: prints the HTTP status
send() {
  status -X POST "$PAY/payments/outbound" -H "Authorization: Bearer $alice" -H "Idempotency-Key: $1" \
    -H 'Content-Type: application/json' \
    -d "{\"debtorAccountId\":\"$a\",\"creditorBank\":\"BANKX\",\"creditorAccountNo\":\"$2\",\"amount\":$AMOUNT,\"currency\":\"VND\"}"
}
run=$(uuid)
declare -A order
for kind in GOOD FAIL TWICE LATE LOST; do
  expect "$kind accepted" "$(send "$run-$kind" "$kind-001")" 202
  order[$kind]=$(psql_in payment "SELECT id FROM payment_orders WHERE idempotency_key = '$run-$kind'")
done
expect "GOOD sent again by the client" "$(send "$run-GOOD" GOOD-001)" 202

# Silence: the money waits in clearing, it is neither paid out nor given back.
await "${order[LATE]}" UNKNOWN_AT_RAIL 30
expect "LATE while the rail is silent" "$(steps "${order[LATE]}")" OUTBOUND_INIT

await "${order[FAIL]}" REVERSED 60
expect "FAIL is given back" "$(steps "${order[FAIL]}")" OUTBOUND_INIT,OUTBOUND_REVERSE
for kind in GOOD TWICE LOST LATE; do
  await "${order[$kind]}" COMPLETED 120
  expect "$kind is settled once" "$(steps "${order[$kind]}")" OUTBOUND_INIT,OUTBOUND_SETTLE
done

expect "alice paid four transfers and four fees" "$(booked "2101:CASA:$a")" $((a0 - 4 * (AMOUNT + FEE)))
expect "nothing left in clearing" "$(booked 2301:Outbound-Clearing)" "$clearing0"
expect "NAPAS settlement" "$(booked 1102:Settlement-NAPAS)" $((napas0 - 4 * AMOUNT))
expect "fee income" "$(booked 4101:Fee-Income)" $((fee0 + 4 * FEE))
expect "daily limit used, without the failed one" "$(used_today)" $((used0 + 4 * AMOUNT))

# The rail changes its mind after the money has left: the first booked outcome wins, people have to look at it.
callback() {
  status -X POST "$PAY/rail/callbacks" -H "Authorization: Bearer $1" -H 'Content-Type: application/json' \
    -d "{\"endToEndId\":\"${order[GOOD]}\",\"status\":\"FAILED\",\"code\":\"TEST\"}"
}
expect "a customer faking a rail callback" "$(callback "$alice")" 403
expect "contradicting callback is taken" "$(callback "$rail")" 200
expect "GOOD stays settled" "$(state "${order[GOOD]}") $(steps "${order[GOOD]}")" "COMPLETED OUTBOUND_INIT,OUTBOUND_SETTLE"
expect "and is flagged for people" \
  "$(psql_in payment "SELECT recon_break IS NOT NULL FROM payment_orders WHERE id = '${order[GOOD]}'")" t

expect "sum of debits minus credits" \
  "$(psql_in ledger "SELECT sum(CASE side WHEN 'DR' THEN amount ELSE -amount END) FROM postings")" 0
echo "OK: P4 end to end"

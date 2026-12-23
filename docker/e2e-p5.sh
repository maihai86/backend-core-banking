#!/usr/bin/env bash
# P5 end to end on the real services: closes every booking day up to today while alice keeps paying, then checks the
# interest against a calculation made here from the ledger alone. Can be repeated; a day that is closed stays closed.
# Needs docker/compose.yml, Kafka, ledger, payment and eod-recon-service, and e2e-p3.sh run once before.
set -euo pipefail

PAY=${PAY:-http://localhost:8084}
EOD=${EOD:-http://localhost:8086}
TOKEN_URL=${TOKEN_URL:-http://localhost:18081/realms/cbs/protocol/openid-connect/token}
RATE_BPS=${RATE_BPS:-10}                      # cbpoc.eod.casa-rate-bps
ALICE=a11ce000-0000-4000-8000-000000000001    # fixed in docker/keycloak/cbs-realm.json
BOB=b0b00000-0000-4000-8000-000000000002

compose() { docker compose -f "$(dirname "$0")/compose.yml" "$@"; }
psql_in() { compose exec -T postgres psql -U postgres -d "$1" -tAc "$2"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*).*/\1/"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [ "$2" = "$3" ] || fail "$1: expected $3, got $2"; echo "ok   $1 = $3"; }
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
account_of() {
  psql_in payment "SELECT a.account_id FROM account_view a JOIN party_view p USING (party_id) WHERE p.user_id = '$1'"
}
open_day() { psql_in ledger "SELECT business_date FROM business_days WHERE status = 'OPEN'"; }
run_eod() { status -X POST "$EOD/eod/$1/run" -H "Authorization: Bearer $2"; }
eod_entries() {
  psql_in ledger "SELECT count(*) || ' entries, last ' || COALESCE(max(id), 0) FROM journal_entries
                  WHERE entry_type LIKE 'INTEREST%'"
}

a=$(account_of "$ALICE"); b=$(account_of "$BOB")
[ -n "$a" ] && [ -n "$b" ] || fail "alice and bob have no accounts yet, run e2e-p3.sh first"
operator=$(curl -fsS "$TOKEN_URL" -d grant_type=client_credentials -d client_id=eod-operator \
  -d client_secret=eod-operator | field access_token)
alice=$(curl -fsS "$TOKEN_URL" -d grant_type=password -d client_id=channel-demo -d username=alice -d password=alice |
  field access_token)
today=$(psql_in ledger "SELECT (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date")
tomorrow=$(psql_in ledger "SELECT DATE '$today' + 1")
run=$(psql_in ledger "SELECT gen_random_uuid()")

pay() { # pay <key>: alice -> bob 1000, fee 1000
  status -X POST "$PAY/payments" -H "Authorization: Bearer $alice" -H "Idempotency-Key: $run-$1" \
    -H 'Content-Type: application/json' \
    -d "{\"debtorAccountId\":\"$a\",\"creditorAccountId\":\"$b\",\"amount\":1000,\"currency\":\"VND\"}"
}

expect "a customer closing the day" "$(run_eod "$today" "$alice")" 401
expect "closing tomorrow" "$(run_eod "$tomorrow" "$operator")" 409

day=$(open_day)
echo "today is $today, the open booking day is $day"
if [[ "$day" > "$today" ]]; then echo "note: everything up to today is closed already, only the checks run"; fi
while [[ ! "$day" > "$today" ]]; do
  results=$(mktemp)
  (for i in 1 2 3 4 5; do pay "$day-$i"; echo; done > "$results") &
  code=$(run_eod "$day" "$operator")
  wait
  [ "$code" = 200 ] ||
    fail "EOD $day: HTTP $code, $(psql_in eod "SELECT status, last_error FROM eod_runs WHERE business_date = '$day'")"
  expect "payments accepted while $day was closed" "$(grep -c '^201$' "$results" || true)" 5
  rm -f "$results"
  next=$(open_day)
  expect "status of $day" "$(psql_in ledger "SELECT status FROM business_days WHERE business_date = '$day'")" CLOSED
  echo "     the open booking day is now $next"
  day=$next
done
last=$(psql_in ledger "SELECT max(business_date) FROM business_days WHERE status = 'CLOSED'")

before=$(eod_entries)
expect "EOD of $last a second time" "$(run_eod "$last" "$operator")" 200
expect "interest entries after the second run" "$(eod_entries)" "$before"

# Independent calculation: balance by value date x days x rate / 365, from the postings of all closed days.
expected=$(psql_in ledger "
  SELECT string_agg(code || '=' || interest, ' ' ORDER BY code) FROM (
    SELECT a.code, floor(sum((CASE p.side WHEN 'CR' THEN p.amount ELSE -p.amount END)
                             * greatest(DATE '$last' - e.value_date + 1, 0)) * $RATE_BPS / 3650000.0 + 0.5)::bigint AS interest
    FROM postings p JOIN journal_entries e ON e.id = p.entry_id JOIN ledger_accounts a ON a.id = p.ledger_account_id
    WHERE a.code LIKE '2101:CASA:%' AND p.booking_date <= '$last' GROUP BY a.code) t")
expect "interest per account up to $last" "$(psql_in eod "
  SELECT string_agg(account_code || '=' || posted, ' ' ORDER BY account_code) FROM (
    SELECT account_code, sum(posted_amount) AS posted FROM accrual_runs GROUP BY account_code) t")" "$expected"
expect "accrued interest payable in the ledger" \
  "$(psql_in ledger "SELECT booked FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                     WHERE a.code = '2201:Accrued-Interest-Payable'")" \
  "$(psql_in eod "SELECT sum(posted_amount - capitalized) FROM accrual_runs")"
expect "author of all interest entries" \
  "$(psql_in ledger "SELECT string_agg(DISTINCT created_by, ',') FROM journal_entries
                     WHERE entry_type LIKE 'INTEREST%'")" eod-recon-service
expect "accounts whose snapshot of $last differs from the journal" "$(psql_in ledger "
  SELECT count(*) FROM balance_snapshots s JOIN ledger_accounts a ON a.id = s.ledger_account_id
  WHERE s.as_of_date = '$last' AND s.booked <> COALESCE((
    SELECT sum(CASE WHEN p.side = a.normal_side THEN p.amount ELSE -p.amount END) FROM postings p
    WHERE p.ledger_account_id = a.id AND p.booking_date <= '$last'), 0)")" 0

# After the cut-off: customers still pay today, the books already write the next business day.
expect "payment after the cut-off" "$(pay late)" 201
expect "its value date and booking date" "$(psql_in ledger "
  SELECT value_date || ' / ' || booking_date FROM journal_entries ORDER BY id DESC LIMIT 1")" "$today / $(open_day)"
expect "sum of debits minus credits" \
  "$(psql_in ledger "SELECT sum(CASE side WHEN 'DR' THEN amount ELSE -amount END) FROM postings")" 0
echo "OK: P5 end to end"

#!/usr/bin/env bash
# P6 end to end on the real services: a bank statement with matching money, a wrong amount, money nobody announced and
# money whose notification comes late. Then the unannounced money is released to bob by two different people.
# Can be repeated: only one statement per day is accepted, so each run uses the latest day that has none yet.
# Needs docker/compose.yml, Kafka, ledger, payment, rail-simulator, eod-recon-service, and e2e-p3.sh run once before.
set -euo pipefail

PAY=${PAY:-http://localhost:8084}
LEDGER=${LEDGER:-http://localhost:8083}
RAIL=${RAIL:-http://localhost:8085}
EOD=${EOD:-http://localhost:8086}
TOKEN_URL=${TOKEN_URL:-http://localhost:18081/realms/cbs/protocol/openid-connect/token}
ALICE=a11ce000-0000-4000-8000-000000000001    # user ids fixed in docker/keycloak/cbs-realm.json
BOB=b0b00000-0000-4000-8000-000000000002
OSCAR=05ca0000-0000-4000-8000-000000000004
OTTO=0077e000-0000-4000-8000-000000000005

compose() { docker compose -f "$(dirname "$0")/compose.yml" "$@"; }
psql_in() { compose exec -T postgres psql -U postgres -d "$1" -tAc "$2"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*).*/\1/"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [ "$2" = "$3" ] || fail "$1: expected $3, got $2"; echo "ok   $1 = $3"; }
# post <token> <url> <json>: prints the HTTP status
post() {
  curl -s -o /dev/null -w '%{http_code}' -X POST "$2" -H "Authorization: Bearer $1" \
    -H 'Content-Type: application/json' -d "$3"
}
service_token() {
  curl -fsS "$TOKEN_URL" -d grant_type=client_credentials -d "client_id=$1" -d "client_secret=$1" | field access_token
}
user_token() { # user_token <client> <user>
  curl -fsS "$TOKEN_URL" -d grant_type=password -d "client_id=$1" -d "username=$2" -d "password=$2" | field access_token
}
account_of() {
  psql_in payment "SELECT a.account_id FROM account_view a JOIN party_view p USING (party_id) WHERE p.user_id = '$1'"
}
booked() {
  psql_in ledger "SELECT sum(b.booked) FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                  WHERE a.code = '$1'"
}
break_id() { psql_in eod "SELECT id FROM recon_breaks WHERE ref = '$1'"; }
break_state() { psql_in eod "SELECT type || ' ' || status FROM recon_breaks WHERE ref = '$1'"; }
steps() {
  psql_in ledger "SELECT COALESCE(string_agg(entry_type, ',' ORDER BY id), 'none') FROM journal_entries
                  WHERE order_ref = 'recon-break:$1'"
}

a=$(account_of "$ALICE"); b=$(account_of "$BOB")
[ -n "$a" ] && [ -n "$b" ] || fail "alice and bob have no accounts yet, run e2e-p3.sh first"
operator=$(service_token eod-operator); rail=$(service_token rail-simulator); payment=$(service_token payment-service)
alice=$(user_token channel-demo alice)
olga=$(user_token ops-console olga)      # may propose
oscar=$(user_token ops-console oscar)    # may approve
otto=$(user_token ops-console otto)      # has both roles

run=p6-$(psql_in eod "SELECT gen_random_uuid()")
date=$(psql_in eod "SELECT max(d)::date FROM generate_series((now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date - 60,
  (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date, interval '1 day') d
  WHERE NOT EXISTS (SELECT 1 FROM statements s WHERE s.source = 'rail-simulator' AND s.statement_date = d::date)")
echo "statement of $date"
alice0=$(booked "2101:CASA:$a"); bob0=$(booked "2101:CASA:$b"); suspense0=$(booked 2901:Suspense)

# What Payment knows: two deposits and one transfer to another bank.
credit() { post "$rail" "$PAY/rail/credits" \
  "{\"railRef\":\"$run-$1\",\"creditorAccountId\":\"$a\",\"amount\":$2,\"currency\":\"VND\"}"; }
expect "deposit of 50000" "$(credit good 50000)" 201
expect "deposit of 30000" "$(credit off 30000)" 201
expect "transfer to another bank" "$(curl -s -o /dev/null -w '%{http_code}' -X POST "$PAY/payments/outbound" \
  -H "Authorization: Bearer $alice" -H "Idempotency-Key: $run" -H 'Content-Type: application/json' \
  -d "{\"debtorAccountId\":\"$a\",\"creditorBank\":\"BANKX\",\"creditorAccountNo\":\"GOOD-006\",\"amount\":100000,\"currency\":\"VND\"}")" 202
order=$(psql_in payment "SELECT id FROM payment_orders WHERE idempotency_key = '$run'")
for _ in $(seq 1 30); do
  [ "$(psql_in payment "SELECT status FROM payment_orders WHERE id = '$order'")" = COMPLETED ] && break
  sleep 1
done
expect "its status" "$(psql_in payment "SELECT status FROM payment_orders WHERE id = '$order'")" COMPLETED

# What the bank says. The outgoing line comes from the rail itself; "off" is 1 VND more than Payment was told.
paid_out=$(curl -fsS "$RAIL/statement-lines" | grep -o "{[^}]*$order[^}]*}" |
  sed -E "s/\"valueDate\":\"[^\"]*\"/\"valueDate\":\"$date\"/") || fail "the rail does not know order $order"
line() { echo "{\"ref\":\"$run-$1\",\"direction\":\"IN\",\"amount\":$2,\"currency\":\"VND\",\"valueDate\":\"$date\"}"; }
statement() { echo "{\"source\":\"rail-simulator\",\"statementDate\":\"$date\",\"lines\":[$paid_out,$(line good 50000),$(line off 30001),$(line mystery "$1"),$(line late 40000)]}"; }
reconcile() { post "$1" "$EOD/recon/statements" "$(statement "$2")"; }

expect "a customer sending a statement" "$(reconcile "$alice" 300000)" 401
expect "statement" "$(reconcile "$operator" 300000)" 200
expect "movements of this run that differ" "$(psql_in eod "SELECT count(*) FROM recon_breaks
  WHERE ref LIKE '$run%' OR ref = '$order'")" 3
expect "wrong amount" "$(break_state "$run-off")" "AMOUNT_MISMATCH OPEN"
expect "unannounced money" "$(break_state "$run-mystery")" "MISSING_INTERNAL PARKED"
expect "money announced late" "$(break_state "$run-late")" "MISSING_INTERNAL PARKED"
expect "suspense" "$(booked 2901:Suspense)" $((suspense0 + 340000))
expect "the same statement again" "$(reconcile "$operator" 300000)" 200
expect "suspense is unchanged" "$(booked 2901:Suspense)" $((suspense0 + 340000))
expect "another statement for the same day" "$(reconcile "$operator" 1)" 409

# The late notification arrives: alice gets the money the normal way, so it has to leave suspense again.
expect "late notification" "$(credit late 40000)" 201
expect "reconciling again" "$(reconcile "$operator" 300000)" 200
expect "money announced late, now" "$(break_state "$run-late")" "MISSING_INTERNAL RESOLVED"
expect "its suspense entries" "$(steps "$(break_id "$run-late")")" SUSPENSE_PARK,SUSPENSE_REVERSE
expect "suspense" "$(booked 2901:Suspense)" $((suspense0 + 300000))

# Four eyes.
id=$(break_id "$run-mystery")
proposal="{\"creditorAccountId\":\"$b\",\"reason\":\"the transfer note names Bob\"}"
expect "proposal by somebody who may only approve" "$(post "$oscar" "$EOD/recon/breaks/$id/proposals" "$proposal")" 403
expect "proposal by otto" "$(post "$otto" "$EOD/recon/breaks/$id/proposals" "$proposal")" 200
approval=$(psql_in eod "SELECT id FROM recon_approvals WHERE break_id = $id")
expect "otto approving otto's proposal" "$(post "$otto" "$EOD/recon/approvals/$approval/approve" '{}')" 403
expect "approval by somebody who may only propose" "$(post "$olga" "$EOD/recon/approvals/$approval/approve" '{}')" 403
expect "payment-service going around it" "$(post "$payment" "$LEDGER/ledger/entries" '{"entryType":"SUSPENSE_SETTLE"}')" 403
expect "bob so far" "$(booked "2101:CASA:$b")" "$bob0"
expect "approval by oscar" "$(post "$oscar" "$EOD/recon/approvals/$approval/approve" '{}')" 200
expect "approval by oscar, sent again" "$(post "$oscar" "$EOD/recon/approvals/$approval/approve" '{}')" 200
expect "bob" "$(booked "2101:CASA:$b")" $((bob0 + 300000))
expect "its suspense entries" "$(steps "$id")" SUSPENSE_PARK,SUSPENSE_SETTLE
expect "maker, checker and result on record" "$(psql_in eod "SELECT maker || ' ' || checker || ' ' || status
  FROM recon_approvals WHERE id = $approval")" "$OTTO $OSCAR EXECUTED"

# A difference without money in suspense is closed by two people too, and never touches the ledger.
id=$(break_id "$run-off")
expect "proposal to close the wrong amount" "$(post "$olga" "$EOD/recon/breaks/$id/proposals" \
  '{"reason":"bank confirmed a typing error"}')" 200
approval=$(psql_in eod "SELECT id FROM recon_approvals WHERE break_id = $id")
expect "approval by oscar" "$(post "$oscar" "$EOD/recon/approvals/$approval/approve" '{}')" 200
expect "ledger entries for it" "$(steps "$id")" none

expect "suspense at the end" "$(booked 2901:Suspense)" "$suspense0"
expect "alice" "$(booked "2101:CASA:$a")" $((alice0 + 50000 + 30000 + 40000 - 102000))
expect "unresolved differences of this run" "$(psql_in eod "SELECT count(*) FROM recon_breaks
  WHERE ref LIKE '$run%' AND status <> 'RESOLVED'")" 0
expect "sum of debits minus credits" \
  "$(psql_in ledger "SELECT sum(CASE side WHEN 'DR' THEN amount ELSE -amount END) FROM postings")" 0
others=$(psql_in eod "SELECT count(*) FROM recon_breaks WHERE status <> 'RESOLVED'")
[ "$others" = 0 ] || echo "note: $others unresolved differences from before this run (GET /recon/breaks)"
echo "OK: P6 end to end"

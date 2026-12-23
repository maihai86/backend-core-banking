#!/usr/bin/env bash
# P3 end to end on the real services: onboard alice and bob (KYC events), deposit, transfer with retries, then check the
# ledger itself. Needs Kafka (banking-dev compose), docker/compose.yml, and ledger, party, account, payment running.
set -euo pipefail

PAY=${PAY:-http://localhost:8084}
LEDGER=${LEDGER:-http://localhost:8083}
TOKEN_URL=${TOKEN_URL:-http://localhost:18081/realms/cbs/protocol/openid-connect/token}
KAFKA_CONTAINER=${KAFKA_CONTAINER:-banking-kafka}
ALICE=a11ce000-0000-4000-8000-000000000001   # user ids fixed in docker/keycloak/cbs-realm.json
BOB=b0b00000-0000-4000-8000-000000000002

compose() { docker compose -f "$(dirname "$0")/compose.yml" "$@"; }
psql_in() { compose exec -T postgres psql -U postgres -d "$1" -tAc "$2"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*).*/\1/"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [ "$2" = "$3" ] || fail "$1: expected $3, got $2"; echo "ok   $1 = $3"; }
uuid() { psql_in payment "SELECT gen_random_uuid()"; }  # Git Bash has no uuidgen
status() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

onboard() {
  printf '{"kycCaseId":"%s","userId":"%s","riskLevel":"Low","approvedAt":"%s"}\n' \
    "$(uuid)" "$1" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" |
    docker exec -i "$KAFKA_CONTAINER" kafka-console-producer --bootstrap-server localhost:9092 --topic kyc.approved
}
account_of() {
  psql_in payment "SELECT a.account_id FROM account_view a JOIN party_view p USING (party_id) WHERE p.user_id = '$1'"
}
available() {
  psql_in ledger "SELECT sum(b.available) FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                  WHERE a.code = '2101:CASA:$1'"
}

onboard "$ALICE"; onboard "$BOB"
for _ in $(seq 1 60); do
  a=$(account_of "$ALICE"); b=$(account_of "$BOB")
  [ -n "$a" ] && [ -n "$b" ] && break
  sleep 1
done
[ -n "$a" ] && [ -n "$b" ] || fail "accounts never reached payment-service"
echo "alice $a, bob $b"

user_token() {
  curl -fsS "$TOKEN_URL" -d grant_type=password -d client_id=channel-demo -d "username=$1" -d "password=$1" |
    field access_token
}
rail=$(curl -fsS "$TOKEN_URL" -d grant_type=client_credentials -d client_id=rail-simulator \
  -d client_secret=rail-simulator | field access_token)
alice=$(user_token alice); bob=$(user_token bob)
a0=$(available "$a"); b0=$(available "$b")

ref=$(uuid)
credit="{\"railRef\":\"$ref\",\"creditorAccountId\":\"$a\",\"amount\":1000000,\"currency\":\"VND\"}"
for i in 1 2; do
  expect "deposit, attempt $i" "$(status -X POST "$PAY/rail/credits" -H "Authorization: Bearer $rail" \
    -H 'Content-Type: application/json' -d "$credit")" 201
done
expect "alice after one deposit" "$(available "$a")" $((a0 + 1000000))

key=$(uuid)
transfer="{\"debtorAccountId\":\"$a\",\"creditorAccountId\":\"$b\",\"amount\":200000,\"currency\":\"VND\"}"
pay() { status -X POST "$PAY/payments" -H "Authorization: Bearer $1" -H "Idempotency-Key: $key" \
  -H 'Content-Type: application/json' -d "$transfer"; }
for _ in 1 2 3 4 5; do pay "$alice" > /dev/null & done; wait
expect "transfer, retry after 5 parallel requests" "$(pay "$alice")" 201
expect "alice after one transfer and one fee" "$(available "$a")" $((a0 + 1000000 - 201000))
expect "bob after one transfer" "$(available "$b")" $((b0 + 200000))
order=$(psql_in payment "SELECT id FROM payment_orders WHERE idempotency_key = '$key'")
expect "ledger entries of the order" "$(psql_in ledger "SELECT count(*) FROM journal_entries WHERE order_ref = '$order'")" 1
expect "entry author" "$(psql_in ledger "SELECT created_by FROM journal_entries WHERE order_ref = '$order'")" payment-service

key=$(uuid)
expect "bob spending alice's money" "$(pay "$bob")" 404
expect "ledger without a token" "$(status -X POST "$LEDGER/ledger/entries" -H 'Content-Type: application/json' -d '{}')" 401
expect "ledger with a customer token" "$(status -X POST "$LEDGER/ledger/entries" -H "Authorization: Bearer $alice" \
  -H 'Content-Type: application/json' -d '{}')" 401
echo "OK: P3 end to end"

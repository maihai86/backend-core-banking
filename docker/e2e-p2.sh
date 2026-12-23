#!/usr/bin/env bash
# P2 end to end: register (IAM) -> approve (KYC, dev endpoint) -> party T1 -> CASA ACTIVE + ledger account.
# Needs both compose stacks plus iam, kyc, party, account and ledger running. See README "Chạy E2E P2".
set -euo pipefail

IAM=${IAM:-http://localhost:63283}
KYC=${KYC:-http://localhost:5207}
PARTY=${PARTY:-http://localhost:8081}
ACCOUNT=${ACCOUNT:-http://localhost:8082}
compose() { docker compose -f "$(dirname "$0")/compose.yml" "$@"; }
psql_in() { compose exec -T postgres psql -U postgres -d "$1" -tAc "$2"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*).*/\1/"; }

# retry <description> <command...>: up to 60 s
retry() {
  local what=$1; shift
  for _ in $(seq 1 60); do "$@" && return 0; sleep 1; done
  echo "FAIL: $what" >&2; exit 1
}

email="e2e-$(date +%s)@example.com"
user=$(curl -fsS -X POST "$IAM/api/v1/auth/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$email\",\"phoneNumber\":\"+84901234567\",\"password\":\"P@ssword1234!\"}" | field userId)
echo "registered user $user"

# 404 until kyc-service has consumed iam.user-registered: this proves the IAM fix.
approve() { curl -fs -o /dev/null -X POST "$KYC/dev/kyc/users/$user/approve?riskLevel=Low"; }
retry "KYC case never appeared (iam.user-registered not on Kafka?)" approve
echo "KYC approved"

party_is_t1() { curl -fs "$PARTY/parties/by-user/$user" | grep -q '"kycTier":"T1"'; }
retry "party did not reach T1" party_is_t1
party=$(curl -fsS "$PARTY/parties/by-user/$user" | field id)
echo "party $party is T1"

casa_active() { curl -fs "$ACCOUNT/accounts?partyId=$party" | grep -q '"status":"ACTIVE"'; }
retry "CASA did not become ACTIVE" casa_active
code=$(psql_in account "SELECT ledger_account_code FROM accounts WHERE party_id = '$party'")
[ "$(psql_in ledger "SELECT count(*) FROM ledger_accounts WHERE code = '$code'")" = 1 ] \
  || { echo "FAIL: no ledger account $code" >&2; exit 1; }
echo "CASA ACTIVE, ledger account $code"

# Redelivery: replay the very same party event by marking its outbox row unpublished.
psql_in party "UPDATE outbox SET published_at = NULL WHERE key = '$party'" > /dev/null
republished() { [ "$(psql_in party "SELECT count(*) FROM outbox WHERE key = '$party' AND published_at IS NULL")" = 0 ]; }
retry "outbox row was not republished" republished
sleep 5
[ "$(psql_in account "SELECT count(*) FROM accounts WHERE party_id = '$party'")" = 1 ] \
  || { echo "FAIL: redelivery opened a second CASA" >&2; exit 1; }
echo "OK: redelivered event did not open a second CASA"

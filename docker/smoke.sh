#!/usr/bin/env bash
# Verifies P0 done-criterion: 5 databases, 5 roles, no cross-database CONNECT.
set -euo pipefail
cd "$(dirname "$0")"

q() {
  docker compose -f compose.yml exec -T postgres psql -U postgres -tAc "$1" | tr -d '[:space:]'
}

dbs=$(q "SELECT count(*) FROM pg_database WHERE datname IN ('party','account','ledger','payment','eod')")
roles=$(q "SELECT count(*) FROM pg_roles WHERE rolname IN ('party_svc','account_svc','ledger_svc','payment_svc','eod_svc') AND rolcanlogin")
own=$(q "SELECT has_database_privilege('ledger_svc','ledger','CONNECT')")
cross=$(q "SELECT has_database_privilege('party_svc','ledger','CONNECT')")

if [[ "$dbs" == "5" && "$roles" == "5" && "$own" == "t" && "$cross" == "f" ]]; then
  echo "OK: 5 databases, 5 login roles, own CONNECT=t, cross CONNECT=f"
else
  echo "FAIL: dbs=$dbs roles=$roles own=$own cross=$cross" >&2
  exit 1
fi

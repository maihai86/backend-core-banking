--liquibase formatted sql

--changeset payment:001-payment-tables
-- Read models fed by party.kyc-tier-changed and account.opened. They answer "who owns this account" and "which limits".
CREATE TABLE party_view (
  party_id     UUID PRIMARY KEY,
  user_id      UUID NOT NULL UNIQUE,
  kyc_tier     TEXT NOT NULL,
  effective_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE account_view (
  account_id          UUID PRIMARY KEY,
  party_id            UUID NOT NULL,
  ledger_account_code TEXT NOT NULL,
  currency            CHAR(3) NOT NULL
);

-- 03, for INTERNAL and INBOUND. The row is also the idempotency record: UNIQUE(client_id, idempotency_key) plus
-- request_hash, and a final row fully determines the response, so there is no second table to keep in step.
CREATE TABLE payment_orders (
  id                  UUID PRIMARY KEY,
  client_id           TEXT NOT NULL,
  idempotency_key     TEXT NOT NULL,
  request_hash        TEXT NOT NULL,
  type                TEXT NOT NULL CHECK (type IN ('INTERNAL','INBOUND')),
  debtor_account_id   UUID,
  creditor_account_id UUID NOT NULL,
  debtor_party_id     UUID,
  debtor_code         TEXT,
  creditor_code       TEXT NOT NULL,
  amount              BIGINT NOT NULL CHECK (amount > 0),
  fee                 BIGINT NOT NULL CHECK (fee >= 0),
  currency            CHAR(3) NOT NULL,
  value_date          DATE NOT NULL,
  status              TEXT NOT NULL CHECK (status IN ('RECEIVED','VALIDATED','POSTED','REJECTED')),
  reject_code         TEXT,
  entry_id            BIGINT,
  lease_until         TIMESTAMPTZ,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (client_id, idempotency_key),
  CHECK ((type = 'INTERNAL') = (debtor_account_id IS NOT NULL AND debtor_party_id IS NOT NULL AND debtor_code IS NOT NULL)),
  CHECK ((status = 'POSTED') = (entry_id IS NOT NULL)),
  CHECK ((status = 'REJECTED') = (reject_code IS NOT NULL))
);
CREATE INDEX payment_orders_open ON payment_orders (created_at) WHERE status IN ('RECEIVED','VALIDATED');

CREATE TABLE limit_counters (
  party_id    UUID   NOT NULL,
  period      TEXT   NOT NULL,                 -- 'D:2026-12-22', 'M:2026-12'
  used_amount BIGINT NOT NULL DEFAULT 0 CHECK (used_amount >= 0),
  PRIMARY KEY (party_id, period)
);

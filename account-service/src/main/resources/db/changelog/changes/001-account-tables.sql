--liquibase formatted sql

--changeset account:001-account-tables
-- Subset of 02 plus the retry bookkeeping of the PENDING -> ACTIVE step. No balance column: money lives in the ledger.
CREATE TABLE accounts (
  id                  UUID PRIMARY KEY,
  party_id            UUID NOT NULL,
  product_code        TEXT NOT NULL,
  product_version     INT  NOT NULL,
  currency            CHAR(3) NOT NULL,
  ledger_account_code TEXT NOT NULL UNIQUE,
  status              TEXT NOT NULL CHECK (status IN ('PENDING','ACTIVE','DORMANT','FROZEN','CLOSED')),
  attempts            INT  NOT NULL DEFAULT 0,
  next_attempt_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_error          TEXT,
  opened_at           TIMESTAMPTZ,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX accounts_party_product_uk ON accounts (party_id, product_code) WHERE status <> 'CLOSED';
CREATE INDEX accounts_pending ON accounts (next_attempt_at) WHERE status = 'PENDING';

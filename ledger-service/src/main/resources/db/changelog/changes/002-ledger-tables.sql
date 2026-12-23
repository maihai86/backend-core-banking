--liquibase formatted sql

--changeset ledger:002-ledger-tables
CREATE TABLE ledger_accounts (
  id            BIGINT PRIMARY KEY,
  code          TEXT NOT NULL UNIQUE,
  type          TEXT NOT NULL CHECK (type IN ('ASSET','LIABILITY','INCOME','EXPENSE','EQUITY')),
  normal_side   CHAR(2) NOT NULL CHECK (normal_side IN ('DR','CR')),
  currency      CHAR(3) NOT NULL,
  owner_ref     TEXT,
  allow_negative BOOLEAN NOT NULL DEFAULT FALSE,
  bucket_count  SMALLINT NOT NULL DEFAULT 1 CHECK (bucket_count BETWEEN 1 AND 64),
  status        TEXT NOT NULL DEFAULT 'ACTIVE'
);

CREATE SEQUENCE ledger_account_id_seq;

CREATE TABLE journal_entries (
  id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  transaction_id    UUID NOT NULL UNIQUE,
  entry_type        TEXT NOT NULL,
  booking_date      DATE NOT NULL,
  value_date        DATE NOT NULL,
  reverses_entry_id BIGINT REFERENCES journal_entries(id),
  order_ref         TEXT,
  request_hash      TEXT NOT NULL,
  created_by        TEXT NOT NULL,
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX journal_reversed_once ON journal_entries(reverses_entry_id)
  WHERE reverses_entry_id IS NOT NULL;
CREATE UNIQUE INDEX journal_one_step_per_order ON journal_entries(order_ref, entry_type)
  WHERE order_ref IS NOT NULL;

CREATE TABLE postings (
  id                BIGINT GENERATED ALWAYS AS IDENTITY,
  entry_id          BIGINT NOT NULL REFERENCES journal_entries(id),
  ledger_account_id BIGINT NOT NULL REFERENCES ledger_accounts(id),
  bucket_no         SMALLINT NOT NULL DEFAULT 0,
  side              CHAR(2) NOT NULL CHECK (side IN ('DR','CR')),
  amount            BIGINT NOT NULL CHECK (amount > 0),
  currency          CHAR(3) NOT NULL,
  booking_date      DATE NOT NULL,
  PRIMARY KEY (id, booking_date)
) PARTITION BY RANGE (booking_date);
CREATE INDEX postings_by_entry   ON postings(entry_id);
CREATE INDEX postings_by_account ON postings(ledger_account_id, booking_date);
-- P1: single DEFAULT partition; the monthly partition job is a later phase.
CREATE TABLE postings_default PARTITION OF postings DEFAULT;

CREATE TABLE balances (
  ledger_account_id BIGINT NOT NULL REFERENCES ledger_accounts(id),
  bucket_no         SMALLINT NOT NULL,
  booked            BIGINT NOT NULL,
  available         BIGINT NOT NULL,
  version           BIGINT NOT NULL,
  PRIMARY KEY (ledger_account_id, bucket_no)
);

CREATE TABLE holds (
  id                BIGINT PRIMARY KEY,
  ledger_account_id BIGINT NOT NULL REFERENCES ledger_accounts(id),
  bucket_no         SMALLINT NOT NULL DEFAULT 0,
  amount            BIGINT NOT NULL CHECK (amount > 0),
  reason            TEXT NOT NULL,
  status            TEXT NOT NULL CHECK (status IN ('ACTIVE','CAPTURED','EXPIRED','RELEASED')),
  expires_at        TIMESTAMPTZ NOT NULL,
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE business_days (
  business_date DATE PRIMARY KEY,
  status        TEXT NOT NULL CHECK (status IN ('OPEN','CLOSING','CLOSED'))
);

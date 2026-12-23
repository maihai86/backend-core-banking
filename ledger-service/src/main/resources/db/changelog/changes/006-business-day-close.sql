--liquibase formatted sql

--changeset ledger:006-one-open-day
CREATE UNIQUE INDEX business_days_one_open ON business_days (status) WHERE status = 'OPEN';

--changeset ledger:006-balance-snapshots
CREATE TABLE balance_snapshots (
  ledger_account_id BIGINT NOT NULL REFERENCES ledger_accounts(id),
  as_of_date        DATE   NOT NULL REFERENCES business_days(business_date),
  booked            BIGINT NOT NULL,   -- all buckets, end of this booking day
  PRIMARY KEY (ledger_account_id, as_of_date)
);

--changeset ledger:006-business-day-grants
-- The day gate is operated through the API (scope ledger:eod), so ledger_svc needs these; snapshots stay append-only.
GRANT INSERT, UPDATE (status) ON business_days TO ledger_svc;
GRANT SELECT, INSERT ON balance_snapshots TO ledger_svc;

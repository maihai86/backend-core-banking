--liquibase formatted sql

--changeset eod:002-eod-role splitStatements:false
-- In docker/compose.yml the role already exists (init script); in Testcontainers it does not. Dev-only password.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'eod_svc') THEN
    CREATE ROLE eod_svc LOGIN PASSWORD 'eod_svc';
  END IF;
END $$;

--changeset eod:002-eod-grants
GRANT USAGE ON SCHEMA public TO eod_svc;
GRANT SELECT ON holidays TO eod_svc;
GRANT SELECT, INSERT, UPDATE ON eod_runs TO eod_svc;
GRANT SELECT, INSERT ON eod_steps, movements, accrual_runs TO eod_svc;
-- The calculated amounts are evidence: only the link to the ledger entry is filled in later.
GRANT UPDATE (accrual_entry_id, capital_entry_id) ON accrual_runs TO eod_svc;

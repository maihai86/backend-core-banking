--liquibase formatted sql

--changeset ledger:001-ledger-svc-role splitStatements:false
-- In docker/compose.yml the role already exists (init script); in Testcontainers and jOOQ codegen it does not.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ledger_svc') THEN
    CREATE ROLE ledger_svc LOGIN PASSWORD 'ledger_svc';
  END IF;
END $$;

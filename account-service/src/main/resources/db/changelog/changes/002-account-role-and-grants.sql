--liquibase formatted sql

--changeset account:002-account-role splitStatements:false
-- In docker/compose.yml the role already exists (init script); in Testcontainers it does not. Dev-only password.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'account_svc') THEN
    CREATE ROLE account_svc LOGIN PASSWORD 'account_svc';
  END IF;
END $$;

--changeset account:002-account-grants
GRANT USAGE ON SCHEMA public TO account_svc;
GRANT SELECT, INSERT, UPDATE ON accounts, outbox TO account_svc;
GRANT SELECT, INSERT ON processed_messages TO account_svc;

--liquibase formatted sql

--changeset party:002-party-role splitStatements:false
-- In docker/compose.yml the role already exists (init script); in Testcontainers it does not. Dev-only password.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'party_svc') THEN
    CREATE ROLE party_svc LOGIN PASSWORD 'party_svc';
  END IF;
END $$;

--changeset party:002-party-grants
GRANT USAGE ON SCHEMA public TO party_svc;
GRANT SELECT, INSERT, UPDATE ON parties, outbox TO party_svc;
GRANT SELECT, INSERT ON processed_messages TO party_svc;

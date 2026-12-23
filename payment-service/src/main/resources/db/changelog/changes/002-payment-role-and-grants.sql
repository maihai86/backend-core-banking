--liquibase formatted sql

--changeset payment:002-payment-role splitStatements:false
-- In docker/compose.yml the role already exists (init script); in Testcontainers it does not. Dev-only password.
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'payment_svc') THEN
    CREATE ROLE payment_svc LOGIN PASSWORD 'payment_svc';
  END IF;
END $$;

--changeset payment:002-payment-grants
GRANT USAGE ON SCHEMA public TO payment_svc;
GRANT SELECT, INSERT, UPDATE ON payment_orders, limit_counters, party_view, account_view, outbox TO payment_svc;
GRANT SELECT, INSERT ON processed_messages TO payment_svc;

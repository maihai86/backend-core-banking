--liquibase formatted sql

--changeset ledger:004-ledger-grants
GRANT USAGE ON SCHEMA public TO ledger_svc;
REVOKE UPDATE, DELETE, TRUNCATE ON journal_entries, postings FROM ledger_svc;
GRANT SELECT, INSERT ON journal_entries, postings TO ledger_svc;
GRANT SELECT, INSERT, UPDATE ON ledger_accounts, balances, holds TO ledger_svc;
GRANT SELECT ON business_days TO ledger_svc;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ledger_svc;

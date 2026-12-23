--liquibase formatted sql

--changeset ledger:005-seed-bank-chart-of-accounts
-- Bank-owned accounts from 01 "Chart of accounts dùng chung". Customer CASA accounts are opened via the API.
INSERT INTO ledger_accounts (id, code, type, normal_side, currency, allow_negative) VALUES
  (nextval('ledger_account_id_seq'), '1101:Settlement-Bank',          'ASSET',     'DR', 'VND', FALSE),
  (nextval('ledger_account_id_seq'), '1102:Settlement-NAPAS',         'ASSET',     'DR', 'VND', TRUE),
  (nextval('ledger_account_id_seq'), '2201:Accrued-Interest-Payable', 'LIABILITY', 'CR', 'VND', FALSE),
  (nextval('ledger_account_id_seq'), '2301:Outbound-Clearing',        'LIABILITY', 'CR', 'VND', FALSE),
  (nextval('ledger_account_id_seq'), '2901:Suspense',                 'LIABILITY', 'CR', 'VND', FALSE),
  (nextval('ledger_account_id_seq'), '4101:Fee-Income',               'INCOME',    'CR', 'VND', TRUE),
  (nextval('ledger_account_id_seq'), '5101:Interest-Expense',         'EXPENSE',   'DR', 'VND', TRUE);
INSERT INTO balances (ledger_account_id, bucket_no, booked, available, version)
  SELECT id, 0, 0, 0, 0 FROM ledger_accounts;

--changeset ledger:005-seed-open-business-day
INSERT INTO business_days (business_date, status) VALUES (CURRENT_DATE, 'OPEN');

--liquibase formatted sql

--changeset payment:003-outbound
ALTER TABLE payment_orders
  ALTER COLUMN creditor_account_id DROP NOT NULL,
  ALTER COLUMN creditor_code DROP NOT NULL,
  ADD COLUMN creditor_bank       TEXT,
  ADD COLUMN creditor_account_no TEXT,
  ADD COLUMN final_entry_id      BIGINT,                 -- E4 or E5
  ADD COLUMN rail_attempts       INT NOT NULL DEFAULT 0,
  ADD COLUMN next_rail_at        TIMESTAMPTZ,
  ADD COLUMN rail_code           TEXT,
  ADD COLUMN recon_break         TEXT,                   -- set when the rail contradicts a booked outcome
  DROP CONSTRAINT payment_orders_type_check,
  DROP CONSTRAINT payment_orders_status_check,
  DROP CONSTRAINT payment_orders_check,                  -- debtor columns
  DROP CONSTRAINT payment_orders_check1,                 -- entry_id
  ADD CONSTRAINT order_type CHECK (type IN ('INTERNAL','INBOUND','OUTBOUND')),
  ADD CONSTRAINT order_status CHECK (status IN ('RECEIVED','VALIDATED','IN_CLEARING','UNKNOWN_AT_RAIL','POSTED',
                                                'COMPLETED','REVERSED','REJECTED')),
  ADD CONSTRAINT order_debtor CHECK ((type = 'INBOUND') =
      (debtor_account_id IS NULL AND debtor_party_id IS NULL AND debtor_code IS NULL)),
  ADD CONSTRAINT order_creditor CHECK (CASE WHEN type = 'OUTBOUND'
      THEN creditor_bank IS NOT NULL AND creditor_account_no IS NOT NULL
      ELSE creditor_account_id IS NOT NULL AND creditor_code IS NOT NULL END),
  ADD CONSTRAINT order_first_entry CHECK ((status IN ('RECEIVED','VALIDATED','REJECTED')) = (entry_id IS NULL)),
  ADD CONSTRAINT order_final_entry CHECK ((status IN ('COMPLETED','REVERSED')) = (final_entry_id IS NOT NULL)),
  ADD CONSTRAINT order_status_fits_type CHECK (CASE WHEN type = 'OUTBOUND' THEN status <> 'POSTED'
      ELSE status IN ('RECEIVED','VALIDATED','POSTED','REJECTED') END);
CREATE INDEX payment_orders_at_rail ON payment_orders (next_rail_at) WHERE status IN ('IN_CLEARING','UNKNOWN_AT_RAIL');

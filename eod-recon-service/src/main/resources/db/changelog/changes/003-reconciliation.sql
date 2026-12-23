--liquibase formatted sql

--changeset eod:003-statements
-- What the bank or rail says happened. Never edited: a corrected statement is a new fact for people to look at.
CREATE TABLE statements (
  id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  source         TEXT NOT NULL,
  statement_date DATE NOT NULL,
  checksum       TEXT NOT NULL,
  received_from  TEXT NOT NULL,
  received_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (source, statement_date)
);
CREATE TABLE statement_lines (
  id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  statement_id BIGINT  NOT NULL REFERENCES statements(id),
  source       TEXT    NOT NULL,
  direction    TEXT    NOT NULL CHECK (direction IN ('IN','OUT')),
  ref          TEXT    NOT NULL,
  amount       BIGINT  NOT NULL CHECK (amount > 0),
  currency     CHAR(3) NOT NULL,
  value_date   DATE    NOT NULL,
  matched      BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX statement_lines_key ON statement_lines (source, direction, ref);
CREATE INDEX statement_lines_open ON statement_lines (source) WHERE NOT matched;

--changeset eod:003-recon-breaks
CREATE TABLE recon_breaks (
  id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  source           TEXT    NOT NULL,
  direction        TEXT    NOT NULL,
  ref              TEXT    NOT NULL,
  type             TEXT    NOT NULL CHECK (type IN ('MISSING_INTERNAL','MISSING_EXTERNAL','AMOUNT_MISMATCH',
                                                    'STATUS_MISMATCH','DUPLICATE','PAID_TWICE')),
  amount           BIGINT  NOT NULL,
  currency         CHAR(3) NOT NULL,
  value_date       DATE    NOT NULL,
  detail           TEXT    NOT NULL,
  status           TEXT    NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','PARKED','RESOLVED')),
  park_entry_id    BIGINT,
  release_entry_id BIGINT,
  resolution       TEXT,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  resolved_at      TIMESTAMPTZ,
  UNIQUE (source, direction, ref, type),            -- a rerun finds the same break, it does not add one
  CHECK (status <> 'PARKED' OR park_entry_id IS NOT NULL),
  CHECK ((status = 'RESOLVED') = (resolution IS NOT NULL AND resolved_at IS NOT NULL))
);

--changeset eod:003-recon-approvals
-- Doubles as the audit trail: who proposed what and why, who decided. The proposal itself can never be changed.
CREATE TABLE recon_approvals (
  id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  break_id            BIGINT NOT NULL REFERENCES recon_breaks(id),
  action              TEXT NOT NULL CHECK (action IN ('SUSPENSE_RELEASE','CLOSE_BREAK')),
  creditor_account_id UUID,
  reason              TEXT NOT NULL,
  maker               TEXT NOT NULL,
  checker             TEXT,
  status              TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','EXECUTED','REJECTED')),
  note                TEXT,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  decided_at          TIMESTAMPTZ,
  CONSTRAINT maker_not_checker CHECK (checker <> maker),
  CONSTRAINT decided_by_somebody CHECK (status NOT IN ('APPROVED','EXECUTED') OR checker IS NOT NULL),
  CONSTRAINT release_has_creditor CHECK ((action = 'SUSPENSE_RELEASE') = (creditor_account_id IS NOT NULL))
);
CREATE UNIQUE INDEX recon_one_open_approval ON recon_approvals (break_id) WHERE status IN ('PENDING','APPROVED');

--changeset eod:003-recon-grants
GRANT SELECT, INSERT ON statements, statement_lines, recon_breaks, recon_approvals TO eod_svc;
GRANT UPDATE (matched) ON statement_lines TO eod_svc;
GRANT UPDATE (status, park_entry_id, release_entry_id, resolution, resolved_at) ON recon_breaks TO eod_svc;
GRANT UPDATE (status, checker, note, decided_at) ON recon_approvals TO eod_svc;

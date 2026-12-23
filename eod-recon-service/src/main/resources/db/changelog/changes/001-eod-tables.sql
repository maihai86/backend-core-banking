--liquibase formatted sql

--changeset eod:001-holidays
CREATE TABLE holidays (
  day  DATE PRIMARY KEY,
  name TEXT NOT NULL
);
-- Fixed-date holidays only. Tet, Hung Kings' day and compensation days follow the yearly official calendar.
INSERT INTO holidays (day, name) VALUES
  ('2027-01-01', 'New Year'), ('2027-04-30', 'Reunification Day'), ('2027-05-01', 'Labour Day'),
  ('2027-09-02', 'National Day');

--changeset eod:001-eod-runs
-- Inputs of a run, frozen the first time it starts: a rerun must send identical entries to the ledger.
CREATE TABLE eod_runs (
  business_date DATE PRIMARY KEY,
  next_date     DATE NOT NULL CHECK (next_date > business_date),
  rate_bps      INT  NOT NULL CHECK (rate_bps >= 0),
  status        TEXT NOT NULL CHECK (status IN ('RUNNING','FAILED','COMPLETED')),
  last_error    TEXT,
  started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at   TIMESTAMPTZ
);
CREATE TABLE eod_steps (
  business_date DATE NOT NULL REFERENCES eod_runs(business_date),
  step          TEXT NOT NULL CHECK (step IN ('CLOSE_DAY','LOAD_MOVEMENTS','CALCULATE_INTEREST',
                                              'INTEREST_ACCRUAL','CAPITALIZATION')),
  finished_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (business_date, step)
);

--changeset eod:001-interest
-- Copy of the ledger's frozen postings, netted per value date: the only input of the interest calculation.
CREATE TABLE movements (
  account_code TEXT   NOT NULL,
  booking_date DATE   NOT NULL,
  value_date   DATE   NOT NULL,
  net          BIGINT NOT NULL,
  PRIMARY KEY (account_code, booking_date, value_date)
);
-- 1 unit = 1 VND x 1 day x 1 bps; 3,650,000 units = 1 VND of interest (ACT/365). Integers, so nothing is ever lost.
CREATE TABLE accrual_runs (
  account_code      TEXT    NOT NULL,
  business_date     DATE    NOT NULL REFERENCES eod_runs(business_date),
  opening_units     NUMERIC(38,0) NOT NULL,   -- carried from the previous run, less what it capitalized
  units             NUMERIC(38,0) NOT NULL,   -- earned in this run, back-value correction included
  back_value_units  NUMERIC(38,0) NOT NULL,   -- the part of units that corrects days of earlier runs
  posted_amount     BIGINT NOT NULL,          -- E6; negative = correction in the customer's disfavour
  capitalized       BIGINT NOT NULL,          -- E7; 0 except on the last business day of a month
  accrual_entry_id  BIGINT,
  capital_entry_id  BIGINT,
  PRIMARY KEY (account_code, business_date)
);

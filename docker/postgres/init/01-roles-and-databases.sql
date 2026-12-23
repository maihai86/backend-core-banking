-- P0: one Postgres instance, 5 databases, 5 roles (08 §3). Dev-only passwords = role name.
-- Databases are owned by postgres (migration role); service roles only get CONNECT on their own DB.
CREATE ROLE party_svc   LOGIN PASSWORD 'party_svc';
CREATE ROLE account_svc LOGIN PASSWORD 'account_svc';
CREATE ROLE ledger_svc  LOGIN PASSWORD 'ledger_svc';
CREATE ROLE payment_svc LOGIN PASSWORD 'payment_svc';
CREATE ROLE eod_svc     LOGIN PASSWORD 'eod_svc';

CREATE DATABASE party;
CREATE DATABASE account;
CREATE DATABASE ledger;
CREATE DATABASE payment;
CREATE DATABASE eod;

REVOKE ALL ON DATABASE party   FROM PUBLIC;
REVOKE ALL ON DATABASE account FROM PUBLIC;
REVOKE ALL ON DATABASE ledger  FROM PUBLIC;
REVOKE ALL ON DATABASE payment FROM PUBLIC;
REVOKE ALL ON DATABASE eod     FROM PUBLIC;

GRANT CONNECT ON DATABASE party   TO party_svc;
GRANT CONNECT ON DATABASE account TO account_svc;
GRANT CONNECT ON DATABASE ledger  TO ledger_svc;
GRANT CONNECT ON DATABASE payment TO payment_svc;
GRANT CONNECT ON DATABASE eod     TO eod_svc;

\connect party
GRANT USAGE ON SCHEMA public TO party_svc;
\connect account
GRANT USAGE ON SCHEMA public TO account_svc;
\connect ledger
GRANT USAGE ON SCHEMA public TO ledger_svc;
\connect payment
GRANT USAGE ON SCHEMA public TO payment_svc;
\connect eod
GRANT USAGE ON SCHEMA public TO eod_svc;

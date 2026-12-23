--liquibase formatted sql

--changeset party:001-party-tables
-- Subset of 02: full_name / id_doc_hash are left out because no upstream event carries them.
-- user_id is the IAM user id; e-mail and phone from iam.user-registered are deliberately not stored.
CREATE TABLE parties (
  id                  UUID PRIMARY KEY,
  user_id             UUID NOT NULL UNIQUE,
  type                TEXT NOT NULL DEFAULT 'INDIVIDUAL' CHECK (type IN ('INDIVIDUAL','ORGANIZATION')),
  kyc_tier            TEXT NOT NULL DEFAULT 'T0' CHECK (kyc_tier IN ('T0','T1','T2','T3')),
  kyc_tier_changed_at TIMESTAMPTZ,
  status              TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','BLOCKED','CLOSED')),
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

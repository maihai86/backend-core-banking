--liquibase formatted sql

--changeset ledger:003-forbid-mutation-fn splitStatements:false
CREATE FUNCTION forbid_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'ledger is append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME;
END $$;

--changeset ledger:003-no-mutation-triggers
CREATE TRIGGER journal_no_mutation BEFORE UPDATE OR DELETE ON journal_entries
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER postings_no_mutation BEFORE UPDATE OR DELETE ON postings
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

--changeset ledger:003-assert-entry-balanced-fn splitStatements:false
CREATE FUNCTION assert_entry_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF EXISTS (
    SELECT 1 FROM postings
    WHERE entry_id = NEW.entry_id AND booking_date = NEW.booking_date
    GROUP BY currency
    HAVING SUM(CASE side WHEN 'DR' THEN amount ELSE -amount END) <> 0
  ) OR (SELECT count(*) FROM postings
        WHERE entry_id = NEW.entry_id AND booking_date = NEW.booking_date) < 2 THEN
    RAISE EXCEPTION 'journal entry % is not balanced', NEW.entry_id;
  END IF;
  RETURN NULL;
END $$;

--changeset ledger:003-postings-balanced-trigger
-- PG docs: constraint triggers must be AFTER ROW triggers on plain tables -> attach to the partition, not the parent.
-- Every new partition must get the same trigger (fallback documented in 01).
CREATE CONSTRAINT TRIGGER postings_balanced
  AFTER INSERT ON postings_default
  DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

-- A sync revision is a change token. A batch of catalog rows becomes visible
-- together, so only bump the shared counter once per non-empty statement.
-- Transition tables also distinguish a real change from an empty UPDATE or
-- INSERT ... ON CONFLICT DO NOTHING. Keep per-user and public scopes separate.
CREATE FUNCTION sync_catalog_batch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM changed_rows) THEN
        PERFORM bump_sync_revision('catalog');
    END IF;
    RETURN NULL;
END $$;

DO $$
DECLARE relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['tracks','albums','artists','genres','track_artists'] LOOP
        EXECUTE format('DROP TRIGGER offline_catalog ON %I', relation);
        EXECUTE format('CREATE TRIGGER offline_catalog_insert AFTER INSERT ON %I
            REFERENCING NEW TABLE AS changed_rows FOR EACH STATEMENT EXECUTE FUNCTION sync_catalog_batch()', relation);
        EXECUTE format('CREATE TRIGGER offline_catalog_update AFTER UPDATE ON %I
            REFERENCING NEW TABLE AS changed_rows FOR EACH STATEMENT EXECUTE FUNCTION sync_catalog_batch()', relation);
        EXECUTE format('CREATE TRIGGER offline_catalog_delete AFTER DELETE ON %I
            REFERENCING OLD TABLE AS changed_rows FOR EACH STATEMENT EXECUTE FUNCTION sync_catalog_batch()', relation);
    END LOOP;
END $$;

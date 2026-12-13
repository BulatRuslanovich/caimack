-- A sequence can advance before the edit is visible and survives rollback.
-- Keep the existing revision value but publish increments with the edit.
CREATE TABLE catalog_revision_counters (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    changes bigint NOT NULL,
    recording_changes bigint NOT NULL
);
INSERT INTO catalog_revision_counters(changes, recording_changes)
SELECT last_value, 0 FROM catalog_revision;

CREATE OR REPLACE FUNCTION mark_catalog_changed() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    recording_delta bigint := CASE
        WHEN TG_ARGV[0] = 'recording' OR (TG_TABLE_NAME = 'tracks' AND TG_OP IN ('INSERT', 'DELETE')) THEN 1
        ELSE 0
    END;
BEGIN
    -- Reuse any free counter. Concurrent writers must not wait on a global
    -- revision lock while holding locks on different catalog rows.
    UPDATE catalog_revision_counters
    SET changes = changes + 1, recording_changes = recording_changes + recording_delta
    WHERE id = (SELECT id FROM catalog_revision_counters LIMIT 1 FOR UPDATE SKIP LOCKED);
    IF NOT FOUND THEN
        INSERT INTO catalog_revision_counters(changes, recording_changes) VALUES (1, recording_delta);
    END IF;
    RETURN NULL;
END $$;

DROP SEQUENCE catalog_revision;
CREATE VIEW catalog_revision AS
SELECT sum(changes)::bigint AS last_value, sum(recording_changes)::bigint AS recording_revision
FROM catalog_revision_counters;

-- Credits are part of the recommendation snapshot. Only recording identity
-- changes also invalidate title-based matching, not e.g. lyrics edits.
CREATE TRIGGER credits_catalog_revision AFTER INSERT OR UPDATE OR DELETE ON track_artists
    FOR EACH STATEMENT EXECUTE FUNCTION mark_catalog_changed();
CREATE TRIGGER tracks_recording_revision AFTER UPDATE OF title, artist_id, duration_seconds ON tracks
    FOR EACH STATEMENT EXECUTE FUNCTION mark_catalog_changed('recording');
CREATE TRIGGER artists_recording_revision AFTER UPDATE OF name ON artists
    FOR EACH STATEMENT EXECUTE FUNCTION mark_catalog_changed('recording');

-- Coalesce catalog edits per track. A worker only acknowledges the exact
-- revision it read, so edits committed during filesystem work survive.
CREATE TABLE file_maintenance (
    track_id uuid PRIMARY KEY REFERENCES tracks(id) ON DELETE CASCADE,
    revision uuid NOT NULL DEFAULT gen_random_uuid()
);

CREATE FUNCTION queue_file_maintenance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'tracks' THEN
        INSERT INTO file_maintenance(track_id) VALUES (NEW.id)
        ON CONFLICT (track_id) DO UPDATE SET revision = EXCLUDED.revision;
    ELSIF TG_TABLE_NAME = 'track_lyrics' THEN
        -- A cascading lyric deletion has no remaining track to export.
        INSERT INTO file_maintenance(track_id)
        SELECT id FROM tracks WHERE id = COALESCE(NEW.track_id, OLD.track_id)
        ON CONFLICT (track_id) DO UPDATE SET revision = EXCLUDED.revision;
    ELSIF TG_TABLE_NAME = 'artists' THEN
        INSERT INTO file_maintenance(track_id)
        SELECT id FROM tracks WHERE artist_id = NEW.id ORDER BY id
        ON CONFLICT (track_id) DO UPDATE SET revision = EXCLUDED.revision;
    ELSE
        INSERT INTO file_maintenance(track_id)
        SELECT id FROM tracks WHERE album_id = NEW.id ORDER BY id
        ON CONFLICT (track_id) DO UPDATE SET revision = EXCLUDED.revision;
    END IF;
    RETURN NULL;
END $$;

CREATE TRIGGER file_maintenance_new AFTER INSERT ON tracks
    FOR EACH ROW EXECUTE FUNCTION queue_file_maintenance();

-- Journaled renames and tag writes already update the files. A recording
-- replacement changes the effective audio identity even if the title stays.
CREATE TRIGGER file_maintenance_track AFTER UPDATE OF title, artist_id, album_id,
    file_name_verified, content_hash, media_cache_hash ON tracks
    FOR EACH ROW WHEN (
        (OLD.title, OLD.artist_id, OLD.album_id, OLD.file_name_verified,
         COALESCE(OLD.media_cache_hash, OLD.content_hash))
        IS DISTINCT FROM
        (NEW.title, NEW.artist_id, NEW.album_id, NEW.file_name_verified,
         COALESCE(NEW.media_cache_hash, NEW.content_hash))
    ) EXECUTE FUNCTION queue_file_maintenance();

CREATE TRIGGER file_maintenance_artist AFTER UPDATE OF name ON artists
    FOR EACH ROW WHEN (OLD.name IS DISTINCT FROM NEW.name) EXECUTE FUNCTION queue_file_maintenance();
CREATE TRIGGER file_maintenance_cover AFTER UPDATE OF cover_path ON albums
    FOR EACH ROW EXECUTE FUNCTION queue_file_maintenance();
CREATE TRIGGER file_maintenance_lyrics AFTER INSERT OR UPDATE OF plain, synced OR DELETE ON track_lyrics
    FOR EACH ROW EXECUTE FUNCTION queue_file_maintenance();

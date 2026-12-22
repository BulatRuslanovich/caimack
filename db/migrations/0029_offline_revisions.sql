-- Sync has different dependencies from the recommendation index. Like 0028,
-- use a small pool of transactional counters per scope. Writers holding
-- different library rows must never queue behind a single global row.
CREATE TABLE sync_revision_counters (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL,
    changes bigint NOT NULL
);
CREATE INDEX sync_revision_scope ON sync_revision_counters(scope);

CREATE FUNCTION bump_sync_revision(target text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    UPDATE sync_revision_counters SET changes = changes + 1
    WHERE id = (SELECT id FROM sync_revision_counters WHERE scope = target LIMIT 1 FOR UPDATE SKIP LOCKED);
    IF NOT FOUND THEN
        INSERT INTO sync_revision_counters(scope, changes) VALUES(target, 1);
    END IF;
END $$;

CREATE FUNCTION sync_global_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Recomputing unchanged statistics must not invalidate every account.
    IF TG_TABLE_NAME = 'track_stats' AND TG_OP = 'UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN
        RETURN NULL;
    END IF;
    PERFORM bump_sync_revision(TG_ARGV[0]);
    RETURN NULL;
END $$;

CREATE FUNCTION sync_personal_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        PERFORM bump_sync_revision(OLD.user_id::text);
    END IF;
    IF TG_OP = 'INSERT' OR (TG_OP = 'UPDATE' AND OLD.user_id <> NEW.user_id) THEN
        PERFORM bump_sync_revision(NEW.user_id::text);
    END IF;
    RETURN NULL;
END $$;

CREATE FUNCTION sync_profile_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM bump_sync_revision(COALESCE(NEW.id, OLD.id)::text);
    IF TG_OP = 'UPDATE' AND OLD.username <> NEW.username AND
        EXISTS(SELECT FROM playlists WHERE user_id = NEW.id AND is_public) THEN
        PERFORM bump_sync_revision('public');
    END IF;
    RETURN NULL;
END $$;

CREATE FUNCTION sync_playlist_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    -- Include the previous audience when unpublishing or deleting.
    IF TG_TABLE_NAME = 'playlists' THEN
        IF COALESCE(OLD.is_public, false) OR COALESCE(NEW.is_public, false) THEN
            PERFORM bump_sync_revision('public');
        ELSE
            PERFORM bump_sync_revision(COALESCE(OLD.user_id, NEW.user_id)::text);
            IF TG_OP = 'UPDATE' AND OLD.user_id <> NEW.user_id THEN
                PERFORM bump_sync_revision(NEW.user_id::text);
            END IF;
        END IF;
    ELSE
        -- A cascading parent delete already invalidates the appropriate scope.
        PERFORM bump_sync_revision(CASE WHEN is_public THEN 'public' ELSE user_id::text END)
        FROM playlists WHERE id IN (OLD.playlist_id, NEW.playlist_id);
    END IF;
    RETURN NULL;
END $$;

DO $$
DECLARE relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['tracks','albums','artists','genres','track_artists','track_lyrics',
                                    'track_cues','track_embeddings','sync_audio_payloads'] LOOP
        EXECUTE format('CREATE TRIGGER offline_catalog AFTER INSERT OR UPDATE OR DELETE ON %I
            FOR EACH ROW EXECUTE FUNCTION sync_global_change(''catalog'')', relation);
    END LOOP;
    FOREACH relation IN ARRAY ARRAY['user_settings','favorites','listening_history','playback_events',
                                    'taste_rules','recommendation_impressions','recommendation_ranker_models',
                                    'library_items','library_order','library_folders'] LOOP
        EXECUTE format('CREATE TRIGGER offline_user AFTER INSERT OR UPDATE OR DELETE ON %I
            FOR EACH ROW EXECUTE FUNCTION sync_personal_change()', relation);
    END LOOP;
END $$;
CREATE TRIGGER offline_profile AFTER INSERT OR UPDATE OR DELETE ON users
    FOR EACH ROW EXECUTE FUNCTION sync_profile_change();
CREATE TRIGGER offline_playlists AFTER INSERT OR UPDATE OR DELETE ON playlists
    FOR EACH ROW EXECUTE FUNCTION sync_playlist_change();
CREATE TRIGGER offline_members AFTER INSERT OR UPDATE OR DELETE ON playlist_tracks
    FOR EACH ROW EXECUTE FUNCTION sync_playlist_change();
CREATE TRIGGER offline_stats AFTER INSERT OR UPDATE OR DELETE ON track_stats
    FOR EACH ROW EXECUTE FUNCTION sync_global_change('public');
-- Daily mixes are lazily materialized on read. Creation and expiry of the
-- cache are covered by the listener's local day, not by a read-side bump.
CREATE TRIGGER offline_mix AFTER UPDATE OF track_ids ON daily_mixes
    FOR EACH ROW EXECUTE FUNCTION sync_personal_change();

-- Application writes install a new unique path in the parent transaction.
-- The scanner separately detects in-place replacements and missing images.
CREATE TABLE sync_image_index (
    path text PRIMARY KEY,
    fingerprint text NOT NULL
);

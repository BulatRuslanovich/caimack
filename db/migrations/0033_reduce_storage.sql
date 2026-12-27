-- Search uses the folded keys from 0030. Exact identity lookups still
-- use the existing btree indexes on normalized names and album identity.
DROP INDEX ix_tracks_normalized_title_trgm, ix_albums_normalized_title_trgm,
           ix_artists_normalized_name_trgm, ix_genres_normalized_name_trgm;

-- ON DELETE SET NULL must find imports for each removed recording without
-- scanning every item of every playlist.
CREATE INDEX music_import_items_track ON music_import_items(track_id) WHERE track_id IS NOT NULL;

-- Keep the key and dismissed pairs. Neither the detector's intermediate
-- confidence nor these timestamps are part of the application state.
ALTER TABLE library_files DROP COLUMN scanned_at;
ALTER TABLE track_cues DROP COLUMN key_confidence;
ALTER TABLE duplicate_dismissals DROP COLUMN dismissed_at;

-- A disconnected device can retry an action indefinitely. Preserve every
-- digest and rejection, reconstructing the reply from the primary key.
-- Abort rather than converting an unrecognized result into a success.
ALTER TABLE sync_receipts ADD CONSTRAINT known_receipt CHECK (
    (result = jsonb_build_object('id', action_id, 'status', 'applied') OR
     (jsonb_typeof(result->'message') = 'string' AND
      result = jsonb_build_object('id', action_id, 'status', 'rejected', 'message', result->>'message')))
    IS TRUE
);
ALTER TABLE sync_receipts DROP CONSTRAINT known_receipt;
ALTER TABLE sync_receipts
    DROP COLUMN received_at,
    ALTER COLUMN request_hash TYPE bytea USING decode(request_hash, 'hex'),
    ALTER COLUMN result DROP NOT NULL,
    ALTER COLUMN result TYPE text USING (result->>'message'),
    ADD CONSTRAINT sync_request_hash_length CHECK (octet_length(request_hash) = 32);
ALTER TABLE sync_receipts RENAME COLUMN result TO rejection;

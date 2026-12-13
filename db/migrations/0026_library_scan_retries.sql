ALTER TABLE library_files ADD COLUMN next_attempt_at timestamptz;

-- Older scanners recorded a rejected change as linked, with the other track's hash.
-- Keep the last accepted identity until a scan can verify the file again.
UPDATE library_files f
SET status = 5, content_hash = t.content_hash
FROM tracks t
WHERE f.track_id = t.id AND f.status = 1
  AND (f.problem IS NOT NULL OR f.content_hash IS DISTINCT FROM t.content_hash);

-- Keep catalog and playlist membership intact while the file is unverified.
CREATE VIEW readable_tracks AS
SELECT t.* FROM tracks t
WHERE NOT EXISTS (
    SELECT 1 FROM library_files f
    WHERE f.track_id = t.id AND t.file_path = 'library/' || f.path
      AND (f.status <> 1 OR f.content_hash IS DISTINCT FROM t.content_hash)
);

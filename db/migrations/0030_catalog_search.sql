-- Input columns already contain lower-case metadata. Keep literal LIKE
-- metacharacters and symbols in artist names such as P!nk, AC/DC and C++.
CREATE FUNCTION catalog_search_key(value text) RETURNS text
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT coalesce(nullif(btrim(regexp_replace(
        regexp_replace(replace(value, 'ё', 'е'), '[[:space:].,():;–—‐‑−\[\]{}-]+', ' ', 'g'),
        '(^| )(ft|featuring)(?= |$)', '\1feat', 'g')), ''), value)
$$;

-- Check only candidates selected by the indexed prefix/suffix predicates.
-- One insertion, deletion, substitution or adjacent transposition is enough.
CREATE FUNCTION catalog_near_match(candidate text, term text) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
DECLARE
    delta integer := length(candidate) - length(term);
    pos integer := 1;
BEGIN
    IF abs(delta) > 1 THEN RETURN false; END IF;
    WHILE pos <= least(length(candidate), length(term)) AND
          substr(candidate, pos, 1) = substr(term, pos, 1) LOOP
        pos := pos + 1;
    END LOOP;
    IF delta = 1 THEN RETURN substr(candidate, pos+1) = substr(term, pos); END IF;
    IF delta = -1 THEN RETURN substr(candidate, pos) = substr(term, pos+1); END IF;
    RETURN substr(candidate, pos+1) = substr(term, pos+1) OR
           (substr(candidate, pos, 2) = reverse(substr(term, pos, 2))
            AND substr(candidate, pos+2) = substr(term, pos+2));
END
$$;

-- Short queries and broad title matches can scan most of the library.
-- Compute the title key on import instead of running regexes for every hit.
ALTER TABLE tracks ADD COLUMN search_title text GENERATED ALWAYS AS (catalog_search_key(normalized_title)) STORED;
CREATE INDEX ix_tracks_search_key ON tracks USING gin (search_title gin_trgm_ops);
CREATE INDEX ix_artists_search_key ON artists USING gin (catalog_search_key(normalized_name) gin_trgm_ops);
CREATE INDEX ix_albums_search_key ON albums USING gin (catalog_search_key(normalized_title) gin_trgm_ops);
CREATE INDEX ix_genres_search_key ON genres USING gin (catalog_search_key(normalized_name) gin_trgm_ops);

-- Non-null inputs from tracks. Keep this simple SQL expression inlinable
-- when ordering large result sets, including matches via artist or album.
CREATE FUNCTION catalog_title_rank(original text, title_key text, literal text, term text) RETURNS integer
LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT CASE
        WHEN original = literal THEN -1
        WHEN title_key = term THEN 0
        WHEN starts_with(title_key, term) THEN 1
        WHEN position(' ' || term in title_key) > 0 THEN 2
        WHEN position(term in title_key) > 0 THEN 3
        WHEN length(term) BETWEEN 5 AND 32 AND catalog_near_match(title_key, term) THEN 4
        ELSE 5
    END
$$;

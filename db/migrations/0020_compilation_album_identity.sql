-- A shared compilation credit needs the release year to distinguish albums with the same title.
ALTER TABLE albums ADD COLUMN distinguish_by_year boolean NOT NULL DEFAULT false;

UPDATE albums AS a
SET distinguish_by_year = true
FROM artists AS ar
WHERE ar.id = a.artist_id AND ar.normalized_name = 'various artists';

CREATE FUNCTION set_album_year_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR OLD.artist_id IS DISTINCT FROM NEW.artist_id THEN
        SELECT normalized_name = 'various artists' INTO NEW.distinguish_by_year
        FROM artists WHERE id = NEW.artist_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER set_album_year_identity
BEFORE INSERT OR UPDATE OF artist_id ON albums
FOR EACH ROW EXECUTE FUNCTION set_album_year_identity();

DROP INDEX ix_albums_artist_id_normalized_title;

CREATE UNIQUE INDEX ix_albums_artist_title_release_year ON albums
    (artist_id, normalized_title, (CASE WHEN distinguish_by_year THEN year END)) NULLS NOT DISTINCT;

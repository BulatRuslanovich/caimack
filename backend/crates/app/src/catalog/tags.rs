// SPDX-License-Identifier: AGPL-3.0-only

use std::collections::{HashMap, HashSet};
use std::sync::LazyLock;

use chrono::Utc;
use regex::Regex;
use sqlx::PgConnection;
use uuid::Uuid;

use crate::AppResult;
use crate::text::normalize_key;

pub const MAX_CREDITS: usize = 12;
pub(crate) const VARIOUS_ARTISTS: &str = "Various Artists";
const UNKNOWN_ARTIST: &str = "Unknown Artist";
const UNKNOWN_ALBUM: &str = "Unknown Album";

static SEPARATOR: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)\s*;\s*|\s+/\s+|\s*,\s*|[\s(\[]+(?:featuring|feat|ft|versus|vs)\.?\s+|\s+[x×]\s+")
        .unwrap_or_else(|error| unreachable!("the artist separator pattern is valid: {error}"))
});

static FEATURED_ARTIST: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)[\s(\[]+(?:featuring|feat|ft)\.?\s+|\s+при\s+участии\s+")
        .unwrap_or_else(|error| unreachable!("the featured artist pattern is valid: {error}"))
});

/// Select the release credit independently of the artists already in the catalog.
pub fn album_artist_name<'a>(
    album_artists: &'a [String],
    track_artists: &'a [String],
    compilation: bool,
) -> Option<&'a str> {
    if let Some(name) = album_artists.iter().map(|name| name.trim()).find(|name| !name.is_empty()) {
        return Some(name);
    }
    if compilation {
        return Some(VARIOUS_ARTISTS);
    }
    let first = track_artists.iter().map(|name| name.trim()).find(|name| !name.is_empty())?;
    let primary = FEATURED_ARTIST.find(first).map_or(first, |marker| first[..marker.start()].trim_end());
    (!primary.is_empty()).then_some(primary)
}

pub fn split_artist_names(raw: &str) -> Vec<String> {
    let Some(value) = clean_name(raw) else {
        return Vec::new();
    };

    let mut names = Vec::new();
    let mut seen = HashSet::new();
    for part in SEPARATOR.split(&value) {
        let Some(name) = clean_name(part) else { continue };
        if !seen.insert(normalize_key(&name)) {
            continue;
        }
        names.push(name);
        if names.len() == MAX_CREDITS {
            break;
        }
    }

    if names.is_empty() { vec![value] } else { names }
}

fn clean_name(value: &str) -> Option<String> {
    let cleaned = value.replace('\0', "");
    let cleaned = cleaned.trim_matches([' ', '\t', '(', ')', '[', ']', '-', '_']);
    (!cleaned.trim().is_empty()).then(|| cleaned.to_owned())
}

#[derive(Default)]
pub struct TagResolver {
    artists: HashMap<String, Uuid>,
}

impl TagResolver {
    pub async fn resolve_artists(&mut self, conn: &mut PgConnection, raw_values: &[&str]) -> AppResult<Vec<Uuid>> {
        let mut resolved = Vec::new();
        let mut seen = HashSet::new();

        // Preserve existing band names containing separators. Fetch both the
        // whole credits and possible parts before inserting any missing names.
        let mut keys = HashSet::new();
        let mut credits = Vec::new();
        for whole in raw_values.iter().map(|name| name.trim()).filter(|name| !name.is_empty()) {
            let parts = split_artist_names(whole);
            keys.insert(normalize_key(whole));
            keys.extend(parts.iter().map(|name| normalize_key(name)));
            credits.push((whole, parts));
        }
        let keys: Vec<_> = keys.into_iter().collect();
        if !keys.is_empty() {
            let existing =
                sqlx::query!("SELECT normalized_name, id FROM artists WHERE normalized_name = ANY($1::text[])", &keys)
                    .fetch_all(&mut *conn)
                    .await?;
            self.artists.extend(existing.into_iter().map(|row| (row.normalized_name, row.id)));
        }

        for (whole, parts) in credits {
            let names = if self.artists.contains_key(&normalize_key(whole)) { vec![whole.to_owned()] } else { parts };
            for name in names {
                if !seen.insert(normalize_key(&name)) {
                    continue;
                }
                resolved.push(self.artist(conn, &name).await?);
                if resolved.len() == MAX_CREDITS {
                    return Ok(resolved);
                }
            }
        }

        if resolved.is_empty() {
            resolved.push(self.artist(conn, UNKNOWN_ARTIST).await?);
        }
        Ok(resolved)
    }

    /// Album artist values are release-level credits, including complete band names.
    pub async fn resolve_album_artist(&mut self, conn: &mut PgConnection, name: &str) -> AppResult<Uuid> {
        self.artist(conn, name).await
    }

    async fn artist(&mut self, conn: &mut PgConnection, name: &str) -> AppResult<Uuid> {
        let trimmed = if name.trim().is_empty() { UNKNOWN_ARTIST } else { name.trim() };
        let key = normalize_key(trimmed);
        if let Some(&id) = self.artists.get(&key) {
            return Ok(id);
        }

        let inserted = sqlx::query_scalar!(
            "INSERT INTO artists (id, name, normalized_name, created_at) VALUES ($1, $2, $3, $4)
             ON CONFLICT (normalized_name) DO NOTHING RETURNING id",
            Uuid::now_v7(),
            trimmed,
            key,
            Utc::now()
        )
        .fetch_optional(&mut *conn)
        .await?;
        let id = match inserted {
            Some(id) => id,
            None => {
                sqlx::query_scalar!("SELECT id FROM artists WHERE normalized_name = $1", key)
                    .fetch_one(&mut *conn)
                    .await?
            }
        };

        self.artists.insert(key, id);
        Ok(id)
    }
}

pub async fn album(conn: &mut PgConnection, title: &str, artist_id: Uuid, year: Option<i32>) -> AppResult<Uuid> {
    Ok(upsert_album(conn, title, artist_id, year).await?.0)
}

pub(crate) async fn upsert_album(
    conn: &mut PgConnection,
    title: &str,
    artist_id: Uuid,
    year: Option<i32>,
) -> AppResult<(Uuid, bool)> {
    let trimmed = if title.trim().is_empty() { UNKNOWN_ALBUM } else { title.trim() };
    let key = normalize_key(trimmed);

    let album = sqlx::query!(
        "INSERT INTO albums (id, title, normalized_title, artist_id, year, created_at) VALUES ($1, $2, $3, $4, $5, $6)
         ON CONFLICT (artist_id, normalized_title, (CASE WHEN distinguish_by_year THEN year END))
         DO UPDATE SET year = COALESCE(albums.year, EXCLUDED.year)
         RETURNING id, (cover_path IS NULL) AS \"needs_cover!\"",
        Uuid::now_v7(),
        trimmed,
        key,
        artist_id,
        year,
        Utc::now()
    )
    .fetch_one(conn)
    .await?;
    Ok((album.id, album.needs_cover))
}

pub async fn genre(conn: &mut PgConnection, name: &str) -> AppResult<Uuid> {
    let trimmed = name.trim();
    let key = normalize_key(trimmed);

    sqlx::query!(
        "INSERT INTO genres (id, name, normalized_name, created_at) VALUES ($1, $2, $3, $4)
         ON CONFLICT (normalized_name) DO NOTHING",
        Uuid::now_v7(),
        trimmed,
        key,
        Utc::now()
    )
    .execute(&mut *conn)
    .await?;

    Ok(sqlx::query_scalar!("SELECT id FROM genres WHERE normalized_name = $1", key).fetch_one(&mut *conn).await?)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn credits_keep_known_bands_and_resolve_guests_in_order(db: sqlx::PgPool) -> anyhow::Result<()> {
        let mut conn = db.acquire().await?;
        let mut seed = TagResolver::default();
        let band = seed.artist(&mut conn, "Earth, Wind & Fire").await?;
        let guest = seed.artist(&mut conn, "Guest").await?;
        let mut resolver = TagResolver::default();
        let ids = resolver.resolve_artists(&mut conn, &["Earth, Wind & Fire", "Guest feat. New", "guest"]).await?;
        assert_eq!(ids, [band, guest, resolver.resolve_album_artist(&mut conn, "New").await?]);
        assert_eq!(sqlx::query_scalar::<_, i64>("SELECT count(*) FROM artists").fetch_one(&mut *conn).await?, 3);
        Ok(())
    }

    #[test]
    fn explicit_album_artist_takes_priority_over_guest_credits() {
        let album = vec!["Example Ensemble".to_owned()];
        let performers = vec!["Primary Artist feat. Guest Artist".to_owned()];
        assert_eq!(album_artist_name(&album, &performers, true), Some("Example Ensemble"));
    }

    #[test]
    fn guest_credits_do_not_change_the_album_artist() {
        for value in [
            "Primary Artist feat. Guest Artist",
            "Primary Artist featuring Guest Artist",
            "Primary Artist (ft. Guest Artist)",
            "Primary Artist при участии Guest Artist",
            "Example/Ensemble feat. Guest Artist",
        ] {
            let performers = vec![value.to_owned()];
            let expected = if value.starts_with("Example/") { "Example/Ensemble" } else { "Primary Artist" };
            assert_eq!(album_artist_name(&[], &performers, false), Some(expected));
            assert_eq!(performers[0], value);
        }
    }

    #[test]
    fn ordinary_or_joint_names_keep_the_full_credit() {
        for value in ["Example Ensemble", "Artist A & Artist B", "Example/Ensemble", "Featuring Ensemble"] {
            assert_eq!(album_artist_name(&[], &[value.to_owned()], false), Some(value));
        }
    }

    #[test]
    fn slash_inside_a_band_name_is_not_a_separator() {
        assert_eq!(split_artist_names("AC/DC feat. Guest / Another Artist"), ["AC/DC", "Guest", "Another Artist"]);
    }

    #[test]
    fn splits_on_separators_and_featuring() {
        assert_eq!(
            split_artist_names("TERELYA, Mika Vino feat. Kid; Other / Last x Final"),
            ["TERELYA", "Mika Vino", "Kid", "Other", "Last", "Final"]
        );
    }

    #[test]
    fn keeps_a_single_name_and_drops_repeats() {
        assert_eq!(split_artist_names(" (Aurora Lane) , aurora lane "), ["Aurora Lane"]);
    }

    #[test]
    fn x_inside_a_word_is_not_a_separator() {
        assert_eq!(split_artist_names("Xzibit"), ["Xzibit"]);
    }
}

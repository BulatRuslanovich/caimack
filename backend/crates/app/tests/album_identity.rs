// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::AppResult;
use app::catalog::tags::{self, TagResolver};
use sqlx::PgPool;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn featured_credit_keeps_the_same_album_even_when_the_combined_name_exists(db: PgPool) -> AppResult<()> {
    let mut conn = db.acquire().await?;
    let mut resolver = TagResolver::default();
    let primary = resolver.resolve_album_artist(&mut conn, "Primary Artist").await?;
    let first = tags::album(&mut conn, "Example Release", primary, Some(2024)).await?;
    resolver.resolve_album_artist(&mut conn, "Primary Artist feat. Guest Artist").await?;
    let performers = vec!["Primary Artist feat. Guest Artist".to_owned()];
    let name = tags::album_artist_name(&[], &performers).ok_or_else(|| app::AppError::not_found("album artist"))?;
    let credit = resolver.resolve_album_artist(&mut conn, name).await?;
    let second = tags::album(&mut conn, "Example Release", credit, Some(2024)).await?;
    assert_eq!(first, second);
    assert_eq!(performers, ["Primary Artist feat. Guest Artist"]);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn shared_album_artist_groups_performers_but_keeps_distinct_releases(db: PgPool) -> AppResult<()> {
    let mut conn = db.acquire().await?;
    let mut resolver = TagResolver::default();
    let shared = vec!["Various Artists".to_owned()];
    let mut albums = Vec::new();
    for performer in ["Performer A", "Performer B"] {
        let performers = vec![performer.to_owned()];
        let name =
            tags::album_artist_name(&shared, &performers).ok_or_else(|| app::AppError::not_found("album artist"))?;
        let credit = resolver.resolve_album_artist(&mut conn, name).await?;
        albums.push(tags::album(&mut conn, "Example Compilation", credit, Some(2024)).await?);
    }
    assert_eq!(albums[0], albums[1]);
    let other = resolver.resolve_album_artist(&mut conn, "Different Ensemble").await?;
    assert_ne!(albums[0], tags::album(&mut conn, "Example Compilation", other, Some(2024)).await?);
    let band = resolver.resolve_album_artist(&mut conn, "Example/Ensemble").await?;
    let name: String =
        sqlx::query_scalar("SELECT name FROM artists WHERE id=$1").bind(band).fetch_one(&mut *conn).await?;
    assert_eq!(name, "Example/Ensemble");
    Ok(())
}

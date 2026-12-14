// SPDX-License-Identifier: AGPL-3.0-only
#![cfg(feature = "integration-tests")]
#[allow(dead_code)]
mod common;

use app::catalog::search;
use app::library::playlists::{self, PlaylistRequest};
use sqlx::PgPool;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn short_search_includes_only_own_and_public_playlists(db: PgPool) -> anyhow::Result<()> {
    let alice = common::user(&db, "alice", false).await?;
    let bob = common::user(&db, "bob", false).await?;
    for (user, name, is_public) in
        [(alice, "No", false), (alice, "Quiet", false), (bob, "Nocturne", true), (bob, "No private", false)]
    {
        playlists::create(&db, user, PlaylistRequest { name: name.into(), description: None, is_public }).await?;
    }
    let results = search::search(&db, alice, Some(" nO "), 25).await?;
    let names: Vec<_> = results.playlists.iter().map(|list| list.name.as_str()).collect();
    assert_eq!(names, ["No", "Nocturne"]);
    assert_eq!(search::search(&db, alice, Some("No"), 1).await?.playlists.len(), 1);
    assert!(search::search(&db, alice, Some("N"), 25).await?.playlists.is_empty());
    Ok(())
}

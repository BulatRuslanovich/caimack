// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::recommendations::{impressions, listener, quality};
use chrono::{DateTime, Duration, Utc};
use sqlx::PgPool;
use uuid::Uuid;

async fn catalog(db: &PgPool) -> anyhow::Result<(Uuid, Uuid, Uuid)> {
    let (user, artist, track) = (Uuid::now_v7(), Uuid::now_v7(), Uuid::now_v7());
    sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES ($1,$2,'test',now())")
        .bind(user)
        .bind(user.to_string())
        .execute(db)
        .await?;
    sqlx::query("INSERT INTO artists(id,name,normalized_name,created_at) VALUES ($1,$2,$2,now())")
        .bind(artist)
        .bind(artist.to_string())
        .execute(db)
        .await?;
    add_track(db, artist, track).await?;
    Ok((user, artist, track))
}

async fn add_track(db: &PgPool, artist: Uuid, track: Uuid) -> anyhow::Result<()> {
    sqlx::query("INSERT INTO tracks(id,title,normalized_title,artist_id,duration_seconds,file_path,original_file_name,mime_type,file_size,content_hash,created_at) VALUES ($1,'Song','song',$2,200,$3,$3,'audio/mpeg',1,$3,now())")
        .bind(track).bind(artist).bind(track.to_string()).execute(db).await?;
    Ok(())
}

#[derive(Clone)]
struct Event {
    track: Uuid,
    session: Uuid,
    source: &'static str,
    kind: i32,
    heard: i32,
    duration: i32,
    at: DateTime<Utc>,
}

async fn event(db: &PgPool, user: Uuid, event: &Event) -> anyhow::Result<()> {
    sqlx::query("INSERT INTO playback_events(id,user_id,track_id,type,occurred_at,position_seconds,listened_seconds,duration_seconds,session_id,source) VALUES ($1,$2,$3,$4,$5,199,$6,$7,$8,$9)")
        .bind(Uuid::now_v7()).bind(user).bind(event.track).bind(event.kind).bind(event.at)
        .bind(event.heard).bind(event.duration).bind(event.session).bind(event.source).execute(db).await?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn automatic_grades_are_per_attempt_device_and_user_without_invented_dislikes(db: PgPool) -> anyhow::Result<()> {
    let (user, _, track) = catalog(&db).await?;
    let base = Utc::now() - Duration::hours(1);
    for (index, (kind, heard, duration)) in [
        (4, 5, 200),
        (4, 100, 200),
        (3, 160, 200),
        (4, 180, 200),
        (3, 1, 200),
        (4, 60, 200),
        (4, 30, 1000),
        (4, 10, 20),
        (0, 0, 200),
    ]
    .into_iter()
    .enumerate()
    {
        let start = Event {
            track,
            session: Uuid::now_v7(),
            source: "radio",
            kind: 1,
            heard: 0,
            duration,
            at: base + Duration::minutes(index as i64),
        };
        event(&db, user, &start).await?;
        if kind != 0 {
            let end = Event { kind, heard, at: start.at + Duration::seconds(20), ..start.clone() };
            event(&db, user, &end).await?;
            if index == 0 {
                event(&db, user, &end).await?;
            }
        }
    }
    let isolated = Event {
        track,
        session: Uuid::now_v7(),
        source: "radio",
        kind: 1,
        heard: 0,
        duration: 200,
        at: base + Duration::minutes(10),
    };
    event(&db, user, &isolated).await?;
    event(
        &db,
        user,
        &Event {
            session: Uuid::now_v7(),
            kind: 3,
            heard: 200,
            at: isolated.at + Duration::seconds(20),
            ..isolated.clone()
        },
    )
    .await?;
    let (other, _, _) = catalog(&db).await?;
    event(&db, other, &Event { kind: 3, heard: 200, at: isolated.at + Duration::seconds(30), ..isolated.clone() })
        .await?;

    let first = Event { session: Uuid::now_v7(), at: base + Duration::minutes(12), ..isolated.clone() };
    event(&db, user, &first).await?;
    let second = Event { at: base + Duration::minutes(13), ..first.clone() };
    event(&db, user, &second).await?;
    event(&db, user, &Event { kind: 3, heard: 200, at: second.at + Duration::seconds(20), ..second }).await?;
    let manual = Event { source: "album", session: Uuid::now_v7(), ..isolated };
    event(&db, user, &manual).await?;
    event(&db, user, &Event { kind: 3, heard: 200, at: manual.at + Duration::seconds(20), ..manual }).await?;

    let rows = quality::load(&db, user, base - Duration::seconds(1)).await?;
    assert_eq!(rows.len(), 1);
    assert_eq!((rows[0].early_skips, rows[0].partial, rows[0].near_complete, rows[0].unrated), (1, 2, 3, 6));
    assert!(quality::load(&db, Uuid::now_v7(), base).await?.is_empty());
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn taste_uses_listened_fraction_instead_of_completion_flag(db: PgPool) -> anyhow::Result<()> {
    let (user, artist, first) = catalog(&db).await?;
    let now = Utc::now();
    let mut ids = Vec::new();
    for (index, (kind, heard)) in [(3, 1), (4, 180), (3, 100), (4, 5)].into_iter().enumerate() {
        let track = if index == 0 { first } else { Uuid::now_v7() };
        if index != 0 {
            add_track(&db, artist, track).await?;
        }
        let end = Event { track, session: Uuid::now_v7(), source: "radio", kind, heard, duration: 200, at: now };
        event(&db, user, &end).await?;
        ids.push(track);
    }
    let listener = listener::load(&db, user, now).await?;
    assert_eq!(listener.tracks[&ids[0]].score, 0.0);
    assert_eq!(listener.tracks[&ids[1]].score, 1.0);
    assert_eq!(listener.tracks[&ids[2]].score, 0.3);
    assert!(listener.tracks[&ids[3]].score < 0.0);
    Ok(())
}

async fn offer(db: &PgPool, user: Uuid, track: Uuid, at: DateTime<Utc>, explore: bool) -> anyhow::Result<()> {
    sqlx::query("INSERT INTO recommendation_impressions(id,request_id,user_id,track_id,source,position,explore,score,features,created_at) VALUES ($1,$2,$3,$4,'radio',0,$5,0,'{}',$6)")
        .bind(Uuid::now_v7()).bind(Uuid::now_v7()).bind(user).bind(track).bind(explore).bind(at).execute(db).await?;
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn radio_outcomes_use_listening_thresholds_and_count_only_graded_attempts(db: PgPool) -> anyhow::Result<()> {
    let (user, artist, initial) = catalog(&db).await?;
    let base = Utc::now() - Duration::hours(8);
    for (index, (kind, heard, duration)) in
        [(3, 1, 200), (4, 160, 200), (4, 100, 200), (3, 199, 0), (4, 5, 20), (4, 35, 200), (4, 5, 200), (0, 0, 200)]
            .into_iter()
            .enumerate()
    {
        let track = if index == 0 { initial } else { Uuid::now_v7() };
        if index != 0 {
            add_track(&db, artist, track).await?;
        }
        offer(&db, user, track, base, false).await?;
        let start = Event {
            track,
            session: Uuid::now_v7(),
            source: "radio",
            kind: 1,
            heard: 0,
            duration,
            at: base + Duration::seconds(1),
        };
        event(&db, user, &start).await?;
        if kind != 0 {
            event(&db, user, &Event { kind, heard, at: start.at + Duration::seconds(200), ..start }).await?;
        }
    }

    assert_eq!(impressions::resolve(&db, Some(user)).await?, 8);
    let rows = impressions::stats(&db, user, base).await?;
    let [row] = rows.as_slice() else { anyhow::bail!("expected one radio cohort") };
    assert_eq!(
        (row.shown, row.finished, row.partial, row.early_skips, row.unrated, row.unplayed, row.pending),
        (8, 1, 1, 1, 5, 0, 0)
    );
    assert_eq!(impressions::resolve(&db, Some(user)).await?, 0);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn radio_start_belongs_to_one_offer_and_ends_on_the_same_attempt(db: PgPool) -> anyhow::Result<()> {
    let (user, artist, track) = catalog(&db).await?;
    let next = Uuid::now_v7();
    add_track(&db, artist, next).await?;
    let base = Utc::now() - Duration::hours(8);
    offer(&db, user, track, base, false).await?;
    offer(&db, user, track, base + Duration::seconds(1), true).await?;
    let start = Event {
        track,
        session: Uuid::now_v7(),
        source: "radio:autoplay",
        kind: 1,
        heard: 0,
        duration: 200,
        at: base + Duration::seconds(2),
    };
    event(&db, user, &start).await?;
    let end = Event { kind: 3, heard: 195, at: base + Duration::seconds(14), duration: 0, ..start.clone() };
    event(&db, user, &Event { session: Uuid::now_v7(), ..end.clone() }).await?;
    event(&db, user, &Event { track: next, at: base + Duration::seconds(16), ..start.clone() }).await?;
    event(&db, user, &Event { at: base + Duration::seconds(22), ..end.clone() }).await?;

    let retry = base + Duration::minutes(30);
    offer(&db, user, track, retry, true).await?;
    event(&db, user, &Event { at: retry + Duration::seconds(1), ..start }).await?;
    event(&db, user, &Event { at: retry + Duration::seconds(200), ..end }).await?;

    offer(&db, user, next, Utc::now(), false).await?;
    assert_eq!(impressions::resolve(&db, Some(user)).await?, 3);
    let rows = impressions::stats(&db, user, base).await?;
    let [regular, explore] = rows.as_slice() else { anyhow::bail!("expected two radio cohorts") };
    assert!(!regular.explore && explore.explore);
    assert_eq!((regular.finished, regular.unplayed, regular.pending), (0, 1, 1));
    assert_eq!((explore.finished, explore.unrated, explore.unplayed), (1, 1, 0));
    Ok(())
}

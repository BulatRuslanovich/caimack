// SPDX-License-Identifier: AGPL-3.0-only

#![cfg(feature = "integration-tests")]

use app::recommendations::{impressions, listener};
use app::{playback::signals, sync::actions};
use chrono::{DateTime, Duration, Utc};
use sqlx::PgPool;
use uuid::Uuid;

#[sqlx::test(migrations = "../../../db/migrations")]
async fn exact_radio_uses_one_attempt_across_http_sync_and_out_of_order_events(db: PgPool) -> anyhow::Result<()> {
    let (user, _, track) = catalog(&db).await?;
    let (other, _, _) = catalog(&db).await?;
    let historical = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO recommendation_impressions
         (id,request_id,user_id,track_id,source,position,explore,score,features,created_at,outcome)
         VALUES ($1,$1,$2,$3,'radio',0,false,0.5,'{}',now(),1)",
    )
    .bind(historical)
    .bind(user)
    .bind(track)
    .execute(&db)
    .await?;
    let context = impressions::RadioContext {
        mode: "autoplay",
        client: "android",
        source: "radio:autoplay",
        session_id: Some(Uuid::now_v7()),
        policy_version: 2,
        model_version: None,
        details: serde_json::json!({}),
    };
    let offers = impressions::record_exact(
        &db,
        user,
        &context,
        &[
            impressions::ExactShown {
                track,
                explore: true,
                score: 0.8,
                reference_score: 0.8,
                features: Default::default(),
                category: "familiar",
                trainable: true,
            },
            impressions::ExactShown {
                track,
                explore: false,
                score: 0.7,
                reference_score: 0.7,
                features: Default::default(),
                category: "resurface",
                trainable: true,
            },
        ],
    )
    .await?;
    let (matched, queued) = (offers[0], offers[1]);
    let attempt = Uuid::now_v7();
    let source_segment = Uuid::now_v7();
    let destination_segment = Uuid::now_v7();
    let now = Utc::now();
    let start_time = now - Duration::seconds(5);
    let start = serde_json::json!({
        "type": "trackStarted", "trackId": track, "durationSeconds": 200, "occurredAt": start_time,
        "eventId": attempt, "attemptId": attempt, "impressionId": matched,
    });
    let send = |events: Vec<serde_json::Value>| -> anyhow::Result<signals::RecordEventsRequest> {
        Ok(serde_json::from_value(serde_json::json!({ "events": events }))?)
    };
    let enqueue = serde_json::json!({
        "type": "radioQueueAccepted", "trackId": track, "eventId": Uuid::now_v7(), "impressionId": queued,
    });
    let end = serde_json::json!({
        "type": "trackSkipped", "trackId": track, "durationSeconds": 200, "listenedSeconds": 5,
        "eventId": Uuid::now_v7(), "attemptId": attempt, "impressionId": matched, "endReason": "skip",
        "segmentId": destination_segment, "segmentListenedMs": 3750,
    });
    signals::record(&db, other, send(vec![start.clone()])?).await?;
    signals::record(&db, user, send(vec![end, enqueue])?).await?;
    let before = impressions::exact_stats(&db, user, now - Duration::days(1)).await?;
    assert_eq!((before[0].started, before[0].early_skips, before[1].queued), (0, 0, 1));
    assert_eq!(before[0].discovery_starts, 0);

    let directory = std::path::Path::new(env!("CARGO_TARGET_TMPDIR")).join(user.to_string());
    let storage = app::storage::Storage::open(&directory)?;
    let server_id = sqlx::query_scalar("SELECT id FROM sync_identity").fetch_one(&db).await?;
    actions::exchange(
        &db,
        &storage,
        user,
        actions::Batch {
            server_id,
            user_id: user,
            actions: vec![actions::Action {
                id: Uuid::now_v7(),
                kind: "signal".into(),
                entity_id: None,
                occurred_at: start_time,
                payload: start.clone(),
            }],
        },
    )
    .await?;
    signals::record(&db, user, send(vec![start])?).await?;
    let checkpoint = |listened, segment_ms| {
        serde_json::json!({
            "type": "trackPlayed", "trackId": track, "durationSeconds": 200, "listenedSeconds": listened,
            "eventId": Uuid::now_v7(), "attemptId": attempt, "impressionId": matched,
            "segmentId": source_segment, "segmentListenedMs": segment_ms,
            "occurredAt": now - Duration::seconds(1),
        })
    };
    let final_checkpoint = checkpoint(3, 3250);
    signals::record(&db, user, send(vec![final_checkpoint.clone(), checkpoint(1, 1250), final_checkpoint])?).await?;
    let competing_attempt = Uuid::now_v7();
    signals::record(&db, user, send(vec![
        serde_json::json!({
            "type": "trackStarted", "trackId": track, "eventId": competing_attempt,
            "impressionId": matched, "attemptId": competing_attempt,
        }),
        serde_json::json!({
            "type": "trackCompleted", "trackId": track, "eventId": Uuid::now_v7(), "durationSeconds": 200,
            "listenedSeconds": 190, "impressionId": matched, "attemptId": competing_attempt, "endReason": "completed",
        }),
    ])?).await?;
    let after = impressions::exact_stats(&db, user, now - Duration::days(1)).await?;
    assert_eq!(after.iter().map(|row| row.offered).sum::<i64>(), 2);
    assert_eq!((after[0].started, after[0].early_skips, after[0].listened_seconds), (1, 1, 7));
    assert_eq!(after[0].discovery_starts, 1);
    assert_eq!((after[1].queued, after[1].started, after[1].measured), (1, 0, 0));
    let starts: i64 =
        sqlx::query_scalar("SELECT count(*) FROM playback_events WHERE user_id=$1 AND client_event_id=$2")
            .bind(user)
            .bind(attempt)
            .fetch_one(&db)
            .await?;
    assert_eq!(starts, 1);
    let foreign: bool = sqlx::query_scalar("SELECT impression_id IS NULL FROM playback_events WHERE user_id=$1")
        .bind(other)
        .fetch_one(&db)
        .await?;
    assert!(foreign);
    assert!(impressions::exact_stats(&db, other, now - Duration::days(1)).await?.is_empty());
    let retained: i16 = sqlx::query_scalar("SELECT outcome FROM recommendation_impressions WHERE id=$1")
        .bind(historical)
        .fetch_one(&db)
        .await?;
    assert_eq!(retained, 1);
    Ok(())
}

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

#[sqlx::test(migrations = "../../../db/migrations")]
async fn preference_requires_evidence_and_pairs_do_not_cross_users(db: PgPool) -> anyhow::Result<()> {
    use reco::taste::Preference;
    let (user, artist, first) = catalog(&db).await?;
    let (other, _, _) = catalog(&db).await?;
    let next = Uuid::now_v7();
    add_track(&db, artist, next).await?;
    let now = Utc::now();
    let mut play = Event {
        track: first,
        session: Uuid::now_v7(),
        source: "search",
        kind: 1,
        heard: 0,
        duration: 200,
        at: now - Duration::minutes(1),
    };
    event(&db, user, &play).await?;
    play.kind = 6;
    event(&db, user, &play).await?;
    let profile = listener::load(&db, user, now).await?;
    assert_eq!(profile.tracks[&first].score, 0.0);
    assert_eq!(profile.tracks[&first].preference(), Preference::Uncertain);

    for weeks in [2, 1] {
        let session = Uuid::now_v7();
        for (index, track) in [first, next].into_iter().enumerate() {
            let at = now - Duration::weeks(weeks) + Duration::seconds(index as i64 * 200);
            event(&db, user, &Event { track, session, kind: 3, heard: 200, at, ..play }).await?;
        }
    }
    let profile = listener::load(&db, user, now).await?;
    assert_eq!(profile.tracks[&first].preference(), Preference::Loved);
    assert!(profile.tracks[&first].time_bonus() > 0.0);
    assert!(profile.sequences.bonus(first, next) > 0.0);
    assert_eq!(profile.sequences.bonus(next, first), 0.0);
    let unrelated = listener::load(&db, other, now).await?;
    assert!(unrelated.tracks.is_empty());
    assert_eq!(unrelated.sequences.bonus(first, next), 0.0);
    Ok(())
}

#[sqlx::test(migrations = "../../../db/migrations")]
async fn daily_mix_rechecks_active_rules_even_without_embeddings(db: PgPool) -> anyhow::Result<()> {
    use app::recommendations::{Recommendations, home::MixKind};
    let (user, artist, first) = catalog(&db).await?;
    for _ in 0..10 {
        add_track(&db, artist, Uuid::now_v7()).await?;
    }
    let recommendations = Recommendations::new(db.clone());
    let original = recommendations.mix(user, MixKind::Daily).await?;
    assert_eq!(original.tracks.len(), 11);
    let rule = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO taste_rules(id,user_id,action,target_type,target_id,created_at)
        VALUES ($1,$2,1,1,$3,now())",
    )
    .bind(rule)
    .bind(user)
    .bind(first)
    .execute(&db)
    .await?;
    let remaining = recommendations.mix(user, MixKind::Daily).await?;
    assert_eq!(
        remaining.tracks.iter().map(|t| t.id).collect::<Vec<_>>(),
        original.tracks.iter().filter(|t| t.id != first).map(|t| t.id).collect::<Vec<_>>()
    );
    sqlx::query("UPDATE taste_rules SET target_type=2,target_id=$1,action=3,until=now()+interval '1 day' WHERE id=$2")
        .bind(artist)
        .bind(rule)
        .execute(&db)
        .await?;
    assert!(recommendations.mix(user, MixKind::Daily).await?.tracks.is_empty());
    sqlx::query("UPDATE taste_rules SET until=now()-interval '1 hour' WHERE id=$1").bind(rule).execute(&db).await?;
    assert_eq!(recommendations.mix(user, MixKind::Daily).await?.tracks.len(), 11);
    Ok(())
}

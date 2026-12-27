// SPDX-License-Identifier: AGPL-3.0-only

use serde::{Deserialize, Serialize};
use sqlx::PgPool;
use uuid::Uuid;

use crate::{AppError, AppResult};

const DEFAULT_TIME_ZONE: &str = "UTC";

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
pub enum AudioQuality {
    Low,
    Normal,
    Original,
}

impl AudioQuality {
    pub fn from_db(value: i32) -> Option<Self> {
        Some(match value {
            0 => Self::Low,
            1 => Self::Normal,
            3 => Self::Original,
            _ => return None,
        })
    }

    pub fn to_db(self) -> i32 {
        match self {
            Self::Low => 0,
            Self::Normal => 1,
            Self::Original => 3,
        }
    }

    pub fn hls_kbps(self) -> Option<u32> {
        match self {
            Self::Low => Some(64),
            Self::Normal => Some(128),
            Self::Original => None,
        }
    }

    pub fn slug(self) -> &'static str {
        match self {
            Self::Low => "low",
            Self::Normal => "normal",
            Self::Original => "original",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "low" => Some(Self::Low),
            "normal" => Some(Self::Normal),
            "original" => Some(Self::Original),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct UserSettingsDto {
    pub quality: AudioQuality,
    pub time_zone: String,
    pub disable_auto_transfer: bool,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateUserSettingsRequest {
    pub quality: Option<AudioQuality>,
    pub time_zone: Option<String>,
    pub disable_auto_transfer: Option<bool>,
}

impl From<(i32, String, bool)> for UserSettingsDto {
    fn from((quality, time_zone, disable_auto_transfer): (i32, String, bool)) -> Self {
        Self {
            quality: AudioQuality::from_db(quality).unwrap_or(AudioQuality::Normal),
            time_zone,
            disable_auto_transfer,
        }
    }
}

pub async fn get(db: &PgPool, user: Uuid) -> AppResult<UserSettingsDto> {
    let row = sqlx::query_as::<_, (i32, String, bool)>(
        "SELECT quality, time_zone, disable_auto_transfer FROM user_settings WHERE user_id = $1",
    )
    .bind(user)
    .fetch_optional(db)
    .await?;
    Ok(row.map(Into::into).unwrap_or_else(|| UserSettingsDto {
        quality: AudioQuality::Normal,
        time_zone: DEFAULT_TIME_ZONE.to_owned(),
        disable_auto_transfer: false,
    }))
}

pub async fn update(db: &PgPool, user: Uuid, request: UpdateUserSettingsRequest) -> AppResult<UserSettingsDto> {
    let zone = request.time_zone.as_deref().map(str::trim);
    if let Some(time_zone) = zone {
        if time_zone.is_empty() || time_zone.chars().count() > 64 {
            return Err(AppError::validation("The time zone name is not valid."));
        }
        let known = sqlx::query_scalar!(
            r#"SELECT EXISTS (SELECT 1 FROM pg_timezone_names WHERE name = $1) AS "exists!""#,
            time_zone
        )
        .fetch_one(db)
        .await?;
        if !known {
            return Err(AppError::validation("Unknown time zone '{0}'.").arg(time_zone));
        }
    }

    // Only the supplied fields win when two devices update the account concurrently.
    let row = sqlx::query_as::<_, (i32, String, bool)>(
        "INSERT INTO user_settings (user_id, quality, time_zone, disable_auto_transfer, updated_at)
         VALUES ($1, COALESCE($2, $5), COALESCE($3, $6), COALESCE($4, false), now())
         ON CONFLICT (user_id) DO UPDATE SET
             quality = COALESCE($2, user_settings.quality),
             time_zone = COALESCE($3, user_settings.time_zone),
             disable_auto_transfer = COALESCE($4, user_settings.disable_auto_transfer),
             updated_at = now()
         RETURNING quality, time_zone, disable_auto_transfer",
    )
    .bind(user)
    .bind(request.quality.map(AudioQuality::to_db))
    .bind(zone)
    .bind(request.disable_auto_transfer)
    .bind(AudioQuality::Normal.to_db())
    .bind(DEFAULT_TIME_ZONE)
    .fetch_one(db)
    .await?;
    Ok(row.into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn quality_settings_use_named_levels() {
        for quality in [AudioQuality::Low, AudioQuality::Normal, AudioQuality::Original] {
            let change: UpdateUserSettingsRequest = serde_json::from_value(json!({"quality":quality})).unwrap();
            assert_eq!(change.quality, Some(quality));
            assert_eq!(AudioQuality::parse(quality.slug()), Some(quality));
        }
        for invalid in [json!(1), json!("1"), json!("High")] {
            assert!(serde_json::from_value::<UpdateUserSettingsRequest>(json!({"quality":invalid})).is_err());
        }
    }

    #[cfg(feature = "integration-tests")]
    #[sqlx::test(migrations = "../../../db/migrations")]
    async fn concurrent_device_changes_preserve_unrelated_preferences(db: PgPool) -> anyhow::Result<()> {
        let user = Uuid::new_v4();
        sqlx::query("INSERT INTO users(id,username,password_hash,created_at) VALUES($1,'listener','test',now())")
            .bind(user)
            .execute(&db)
            .await?;
        let initial = get(&db, user).await?;
        assert_eq!(initial.quality, AudioQuality::Normal);
        assert_eq!(initial.time_zone, "UTC");
        assert!(!initial.disable_auto_transfer);

        let change = |body| update(&db, user, serde_json::from_value(body).unwrap());
        tokio::try_join!(
            change(json!({"quality":"Original"})),
            change(json!({"timeZone":" Europe/Moscow "})),
            change(json!({"disableAutoTransfer":true})),
        )?;
        let saved = get(&db, user).await?;
        assert_eq!(saved.quality, AudioQuality::Original);
        assert_eq!(saved.time_zone, "Europe/Moscow");
        assert!(saved.disable_auto_transfer);
        assert!(change(json!({"quality":"Low","timeZone":"Not/AZone"})).await.is_err());
        let next = change(json!({"disableAutoTransfer":false})).await?;
        assert_eq!(next.quality, saved.quality);
        assert_eq!(next.time_zone, saved.time_zone);
        assert!(!next.disable_auto_transfer);
        Ok(())
    }
}

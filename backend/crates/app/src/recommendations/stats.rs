// SPDX-License-Identifier: AGPL-3.0-only

use chrono::Utc;
use serde::Serialize;
use uuid::Uuid;

use super::Recommendations;
use super::impressions::{self, ExactStatsDto};
use super::listener::EVENT_RETENTION_DAYS;
use crate::{AppError, AppResult};

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RecommendationStatsDto {
    pub days: i32,
    pub exact_radio: Vec<ExactStatsDto>,
}

impl Recommendations {
    pub async fn stats(&self, user: Uuid, days: i32) -> AppResult<RecommendationStatsDto> {
        if !(1..=EVENT_RETENTION_DAYS).contains(&days) {
            return Err(AppError::validation("Days must be between 1 and {0}.").arg(EVENT_RETENTION_DAYS));
        }
        let since = Utc::now() - chrono::Duration::days(i64::from(days));
        let exact_radio = impressions::exact_stats(&self.db, user, since).await?;
        Ok(RecommendationStatsDto { days, exact_radio })
    }
}

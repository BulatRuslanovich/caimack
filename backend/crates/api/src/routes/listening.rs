// SPDX-License-Identifier: AGPL-3.0-only

use crate::extract::RequestLang;
use crate::{auth::CurrentUser, extract::Json, problem::ApiResult, state::AppState};
use app::library::listening::{self, ListeningOverview};
use axum::{
    Router,
    extract::State,
    routing::{get, post},
};

pub fn router() -> Router<AppState> {
    Router::new().route("/api/me/listening-stats", get(overview)).route("/api/me/year-recap", post(year_recap))
}

async fn year_recap(
    State(state): State<AppState>,
    CurrentUser(user): CurrentUser,
    RequestLang(lang): RequestLang,
) -> ApiResult<Json<listening::year::YearRecap>> {
    Ok(Json(listening::year::resolve(&state.recommendations, &state.storage, user.user_id, lang).await?))
}

async fn overview(State(state): State<AppState>, CurrentUser(user): CurrentUser) -> ApiResult<Json<ListeningOverview>> {
    Ok(Json(listening::overview(&state.db, user.user_id).await?))
}

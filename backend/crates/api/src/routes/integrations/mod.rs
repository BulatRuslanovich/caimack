// SPDX-License-Identifier: AGPL-3.0-only

mod music;
mod vk;

use axum::Router;

use crate::state::AppState;

pub fn supported() -> Vec<&'static str> {
    vec!["yandex", "vk"]
}

pub fn router() -> Router<AppState> {
    music::router().merge(vk::router())
}

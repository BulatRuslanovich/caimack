// SPDX-License-Identifier: AGPL-3.0-only

pub mod connect;
pub mod registry;
pub mod signals;

use crate::{AppError, AppResult};

const DEVICE_NAME_LENGTH: usize = 64;
const REPEAT_MODES: [&str; 3] = ["off", "all", "one"];

pub fn require_device(device_id: Option<&str>) -> AppResult<&str> {
    device_id.filter(|id| !id.trim().is_empty()).ok_or_else(|| AppError::validation("A deviceId is required."))
}

pub fn device_name(name: Option<&str>) -> String {
    name.unwrap_or_default().trim().chars().take(DEVICE_NAME_LENGTH).collect()
}

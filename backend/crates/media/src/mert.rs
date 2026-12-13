// SPDX-License-Identifier: AGPL-3.0-only

pub const MODEL_ID: &str = "m-a-p/MERT-v1-330M";
pub const REVISION: &str = "5240c2708a5acaee1007f43fb9735c7dcd0b78c9";
pub const DIMENSION: usize = 1024;
pub const SAMPLE_RATE: u32 = 24_000;
pub const WINDOW_SAMPLES: usize = SAMPLE_RATE as usize * 5;

pub mod windows {
    pub const LEGACY_STRATEGY: &str = "mert_5240c270_5s_final_mean_v1";
    // Normalize each final-layer window. Weight by decoded samples and normalize the whole track.
    pub const STRATEGY: &str = "mert_5240c270_5s_full_mean_v1";
    const _: () = assert!(STRATEGY.len() <= 32);
    pub const MAX_WINDOWS: usize = 8;
}

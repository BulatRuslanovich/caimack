// SPDX-License-Identifier: AGPL-3.0-only

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::radio::Features;

pub const VERSION: i32 = 1;
const WIDTH: usize = 8;
pub const MIN_LABELS: usize = 80;
const FULL_LABELS: usize = 1_500;
const MIN_CLASS: usize = 200;
const GAP: i64 = 3 * 86_400;
const SMALL_LOSS_RATIO: f64 = 0.97;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Model {
    pub version: i32,
    #[serde(default = "full_strength")]
    strength: f64,
    ranker: Logistic<WIDTH>,
    baseline: Logistic<1>,
}

fn full_strength() -> f64 {
    0.15
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct Logistic<const N: usize> {
    mean: Vec<f64>,
    scale: Vec<f64>,
    weights: Vec<f64>,
    intercept: f64,
}

#[derive(Clone)]
pub struct Example {
    pub at: i64,
    pub session: Uuid,
    pub features: [f64; WIDTH],
    pub reference: f64,
    pub positive: bool,
}

pub fn inputs(features: Features) -> [f64; WIDTH] {
    [
        f64::from(features.similarity),
        f64::from(features.similarity_rank.unwrap_or(0.5)),
        f64::from(features.fit),
        f64::from(features.behaviour),
        f64::from(features.session),
        f64::from(features.section_rank.unwrap_or(0.5)),
        f64::from(u8::from(features.section_rank.is_some())),
        f64::from(features.weight),
    ]
}

impl Model {
    pub fn correction(&self, features: Features, reference: f64) -> f64 {
        self.strength * (self.ranker.predict(&inputs(features)) - self.baseline.predict(&[reference]))
    }

    pub fn compatible(&self) -> bool {
        self.version == VERSION
            && (0.0..=full_strength()).contains(&self.strength)
            && self.ranker.valid()
            && self.baseline.valid()
    }
}

impl<const N: usize> Logistic<N> {
    fn valid(&self) -> bool {
        self.mean.len() == N
            && self.scale.len() == N
            && self.weights.len() == N
            && self.intercept.is_finite()
            && self.mean.iter().chain(&self.weights).all(|value| value.is_finite())
            && self.scale.iter().all(|value| value.is_finite() && *value > 0.0)
    }

    fn predict(&self, values: &[f64; N]) -> f64 {
        let logit = values
            .iter()
            .zip(&self.mean)
            .zip(&self.scale)
            .zip(&self.weights)
            .map(|(((value, mean), scale), weight)| (value - mean) / scale * weight)
            .sum::<f64>()
            + self.intercept;
        1.0 / (1.0 + (-logit).exp())
    }

    fn fit(rows: impl Iterator<Item = ([f64; N], bool)>, regularization: f64) -> Self {
        let rows: Vec<_> = rows.collect();
        let n = rows.len() as f64;
        let mean: Vec<_> = (0..N).map(|i| rows.iter().map(|(x, _)| x[i]).sum::<f64>() / n).collect();
        let scale: Vec<_> = (0..N)
            .map(|i| (rows.iter().map(|(x, _)| (x[i] - mean[i]).powi(2)).sum::<f64>() / n).sqrt().max(1e-6))
            .collect();
        let rows: Vec<_> = rows
            .into_iter()
            .map(|(x, y)| (std::array::from_fn::<_, N, _>(|i| (x[i] - mean[i]) / scale[i]), f64::from(u8::from(y))))
            .collect();
        let mut weights = vec![0.0; N];
        let mut intercept = 0.0;
        for _ in 0..240 {
            let mut gradient = [0.0; N];
            let mut bias = 0.0;
            for (x, y) in &rows {
                let logit = intercept + x.iter().zip(&weights).map(|(value, weight)| value * weight).sum::<f64>();
                let error = 1.0 / (1.0 + (-logit).exp()) - y;
                bias += error;
                for (value, gradient) in x.iter().zip(&mut gradient) {
                    *gradient += error * value;
                }
            }
            intercept -= 0.2 * bias / n;
            for (weight, gradient) in weights.iter_mut().zip(gradient) {
                *weight -= 0.2 * (gradient / n + regularization * *weight);
            }
        }
        Self { mean, scale, weights, intercept }
    }
}

pub fn train(mut rows: Vec<Example>) -> Option<Model> {
    rows.retain(|row| row.reference.is_finite() && row.features.iter().all(|feature| feature.is_finite()));
    if rows.len() < MIN_LABELS {
        return None;
    }
    rows.sort_by_key(|row| row.at);
    let small = rows.len() < FULL_LABELS;
    let cut = rows[if small { rows.len() * 3 / 4 } else { rows.len() * 4 / 5 }].at;
    let gap = if small { 86_400 } else { GAP };
    let test: Vec<_> = rows.iter().filter(|row| row.at >= cut).collect();
    let later: std::collections::HashSet<_> =
        rows.iter().filter(|row| row.at >= cut - gap).map(|row| row.session).collect();
    let train: Vec<_> = rows.iter().filter(|row| row.at < cut - gap && !later.contains(&row.session)).collect();
    let train_positive = train.iter().filter(|row| row.positive).count();
    let test_positive = test.iter().filter(|row| row.positive).count();
    let min_train = if small { 10 } else { MIN_CLASS };
    let min_test = if small { 3 } else { 1 };
    let sessions =
        |data: &[&Example]| data.iter().map(|row| row.session).collect::<std::collections::HashSet<_>>().len();
    if train_positive < min_train
        || train.len() - train_positive < min_train
        || test.len() < if small { 20 } else { 200 }
        || test_positive < min_test
        || test.len() - test_positive < min_test
        || sessions(&train) < 5
        || sessions(&test) < 2
    {
        return None;
    }
    // At low volume, shrink feature weights and cap the model's influence.
    // Never trade away chronological, session-disjoint validation for coverage.
    let regularization = if small { 0.15 } else { 0.01 };
    let ranker = Logistic::fit(train.iter().map(|row| (row.features, row.positive)), regularization);
    let baseline = Logistic::fit(train.iter().map(|row| ([row.reference], row.positive)), 0.01);
    let (loss, auc) = metrics(test.iter().map(|row| (ranker.predict(&row.features), row.positive)).collect());
    let (old_loss, old_auc) =
        metrics(test.iter().map(|row| (baseline.predict(&[row.reference]), row.positive)).collect());
    let validated = if small {
        loss <= old_loss * SMALL_LOSS_RATIO && auc >= old_auc.max(0.55) && stable_gain(&test, &ranker, &baseline)
    } else {
        loss <= old_loss * 0.99 && auc >= old_auc - 0.005
    };
    let strength = if small { (train.len() as f64 / 2_000.0).clamp(0.02, 0.065) } else { full_strength() };
    validated.then_some(Model { version: VERSION, strength, ranker, baseline })
}

fn log_loss(p: f64, positive: bool) -> f64 {
    -(if positive { p } else { 1.0 - p }).clamp(1e-12, 1.0).ln()
}

// A single long session can account for the entire measured gain on a small
// holdout. Removing the session with the greatest contribution is the worst
// case for the required loss reduction, so one pass checks all omissions.
fn stable_gain(test: &[&Example], ranker: &Logistic<WIDTH>, baseline: &Logistic<1>) -> bool {
    let mut margins = std::collections::HashMap::<Uuid, f64>::new();
    let mut total = 0.0;
    for row in test {
        let reference = log_loss(baseline.predict(&[row.reference]), row.positive);
        let prediction = log_loss(ranker.predict(&row.features), row.positive);
        let margin = SMALL_LOSS_RATIO * reference - prediction;
        *margins.entry(row.session).or_default() += margin;
        total += margin;
    }
    margins.len() >= 2 && margins.values().all(|&margin| total >= margin)
}

fn metrics(mut rows: Vec<(f64, bool)>) -> (f64, f64) {
    let loss = rows.iter().map(|&(p, positive)| log_loss(p, positive)).sum::<f64>() / rows.len() as f64;
    rows.sort_by(|a, b| a.0.total_cmp(&b.0));
    let mut positives = 0;
    let mut negatives = 0;
    let mut wins = 0.0;
    for group in rows.chunk_by(|a, b| a.0 == b.0) {
        let p = group.iter().filter(|entry| entry.1).count();
        let n = group.len() - p;
        wins += p as f64 * (negatives as f64 + n as f64 * 0.5);
        positives += p;
        negatives += n;
    }
    (loss, wins / (positives as f64 * negatives as f64))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_single_favourable_episode_cannot_enable_the_small_model() {
        let mut rows = (0..130_u128)
            .map(|i| {
                let positive = i % 2 == 0;
                let mut features = [0.0; WIDTH];
                features[0] = f64::from(u8::from(positive));
                Example {
                    at: i64::try_from(i).unwrap() * 3_600,
                    session: Uuid::from_u128(if i < 97 {
                        i / 5
                    } else if i < 124 {
                        100
                    } else {
                        101
                    }),
                    features,
                    reference: 0.5,
                    positive,
                }
            })
            .collect::<Vec<_>>();
        assert!(train(rows.clone()).is_some());
        // The aggregate still looks strong (27 of 33 predictions are right),
        // but the second episode alone does worse than the baseline.
        for row in &mut rows[124..] {
            row.positive = !row.positive;
        }
        assert!(train(rows).is_none());
    }

    #[test]
    fn learns_a_reliable_signal_and_applies_a_bounded_correction() {
        let mut rows = Vec::new();
        for i in 0..2_000_u128 {
            let positive = i % 2 == 0;
            let features = Features { fit: f32::from(u8::from(positive)), ..Features::default() };
            rows.push(Example {
                at: i64::try_from(i).unwrap() * 3_600,
                session: Uuid::from_u128(i / 5),
                features: inputs(features),
                reference: 0.5,
                positive,
            });
        }
        assert!(train(rows[..MIN_LABELS - 1].to_vec()).is_none());
        let small = train(rows[..130].to_vec()).unwrap();
        let correction = small.correction(Features { fit: 1.0, ..Default::default() }, 0.5);
        assert!(correction > 0.0 && correction < 0.03);
        let mut single = rows[..130].to_vec();
        single.iter_mut().for_each(|row| row.session = Uuid::nil());
        assert!(train(single).is_none());
        let mut neutral = rows[..130].to_vec();
        neutral.iter_mut().for_each(|row| row.features = [0.5; WIDTH]);
        assert!(train(neutral).is_none());
        let model = train(rows).unwrap();
        assert!(model.compatible());
        let bonus = model.correction(Features { fit: 1.0, ..Features::default() }, 0.5);
        assert!(bonus > 0.05 && bonus <= 0.15);
    }
}

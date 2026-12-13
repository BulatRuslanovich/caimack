// SPDX-License-Identifier: AGPL-3.0-only

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::radio::Features;

pub const VERSION: i32 = 1;
const WIDTH: usize = 8;
const MIN_LABELS: usize = 1_500;
const MIN_CLASS: usize = 200;
const GAP: i64 = 3 * 86_400;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Model {
    pub version: i32,
    ranker: Logistic<WIDTH>,
    baseline: Logistic<1>,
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
        0.15 * (self.ranker.predict(&inputs(features)) - self.baseline.predict(&[reference]))
    }

    pub fn compatible(&self) -> bool {
        self.version == VERSION && self.ranker.valid() && self.baseline.valid()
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

    fn fit(rows: impl Iterator<Item = ([f64; N], bool)>) -> Self {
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
                *weight -= 0.2 * (gradient / n + 0.01 * *weight);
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
    let cut = rows[rows.len() * 4 / 5].at;
    let test: Vec<_> = rows.iter().filter(|row| row.at >= cut).collect();
    let later: std::collections::HashSet<_> =
        rows.iter().filter(|row| row.at >= cut - GAP).map(|row| row.session).collect();
    let train: Vec<_> = rows.iter().filter(|row| row.at < cut - GAP && !later.contains(&row.session)).collect();
    let train_positive = train.iter().filter(|row| row.positive).count();
    let test_positive = test.iter().filter(|row| row.positive).count();
    if train_positive < MIN_CLASS
        || train.len() - train_positive < MIN_CLASS
        || test.len() < 200
        || test_positive == 0
        || test_positive == test.len()
    {
        return None;
    }
    let ranker = Logistic::fit(train.iter().map(|row| (row.features, row.positive)));
    let baseline = Logistic::fit(train.iter().map(|row| ([row.reference], row.positive)));
    let (loss, auc) = metrics(test.iter().map(|row| (ranker.predict(&row.features), row.positive)).collect());
    let (old_loss, old_auc) =
        metrics(test.iter().map(|row| (baseline.predict(&[row.reference]), row.positive)).collect());
    (loss <= old_loss * 0.99 && auc >= old_auc - 0.005).then_some(Model { version: VERSION, ranker, baseline })
}

fn metrics(mut rows: Vec<(f64, bool)>) -> (f64, f64) {
    let loss =
        rows.iter().map(|&(p, positive)| -(if positive { p } else { 1.0 - p }).clamp(1e-12, 1.0).ln()).sum::<f64>()
            / rows.len() as f64;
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
        assert!(train(rows[..1_000].to_vec()).is_none());
        let model = train(rows).unwrap();
        assert!(model.compatible());
        let bonus = model.correction(Features { fit: 1.0, ..Features::default() }, 0.5);
        assert!(bonus > 0.05 && bonus <= 0.15);
    }
}

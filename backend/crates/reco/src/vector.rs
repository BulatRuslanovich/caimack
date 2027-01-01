// SPDX-License-Identifier: AGPL-3.0-only

const DEGENERATE_NORM: f32 = 1e-12;

pub fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

pub fn norm(vector: &[f32]) -> f32 {
    dot(vector, vector).sqrt()
}

pub fn normalize(vector: &mut [f32]) {
    let length = norm(vector);
    if length >= DEGENERATE_NORM {
        vector.iter_mut().for_each(|value| *value /= length);
    }
}

pub fn add_scaled(target: &mut [f32], source: &[f32], scale: f32) {
    target.iter_mut().zip(source).for_each(|(t, s)| *t += s * scale);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizing_keeps_zero_vectors() {
        let mut zero = [0.0, 0.0];
        normalize(&mut zero);
        assert_eq!(zero, [0.0, 0.0]);
        let mut v = [3.0, 4.0];
        normalize(&mut v);
        assert!((v[0] - 0.6).abs() < 1e-6 && (v[1] - 0.8).abs() < 1e-6);
    }
}

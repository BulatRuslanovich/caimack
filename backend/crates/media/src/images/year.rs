// SPDX-License-Identifier: AGPL-3.0-only

use image::{DynamicImage, Rgba, RgbaImage};

use super::{EDGES, LARGE_EDGE, Rendition, render_square};

fn gradient(stops: &[[f32; 3]], t: f32) -> [f32; 3] {
    let point = t.clamp(0., 1.) * (stops.len() - 1) as f32;
    let i = (point as usize).min(stops.len() - 2);
    std::array::from_fn(|c| stops[i][c] + (point - i as f32) * (stops[i + 1][c] - stops[i][c]))
}

pub fn year_cover(year: i32) -> anyhow::Result<Vec<Rendition>> {
    // Onest Black digits, rasterized from the app's variable font in 220 × 304 cells.
    // No dependency on fonts, a browser or an SVG engine on the music server.
    let digits = image::load_from_memory(include_bytes!("numbers.png"))?.into_luma8();
    let logo = image::load_from_memory(include_bytes!("wordmark.png"))?.into_rgba8();
    let text = format!("{:04}", year.rem_euclid(10000));
    let dark = [18., 16., 25.];
    let violet = [158., 146., 255.];
    let mint = [180., 255., 221.];
    let gold = [255., 196., 85.];
    let ink = [64., 75., 34.];
    let mut image = RgbaImage::from_fn(LARGE_EDGE, LARGE_EDGE, |x, y| {
        let u = (x as f32 - 512.) / 512.;
        let v = (y as f32 - 512.) / 512.;
        let angle = v.atan2(u);
        let radius = (u * 0.81).hypot(v);
        let wave = radius + 0.17 * (angle * 2. + 0.6).sin() + 0.044 * (angle * 5. + 0.2).cos();
        let phase = (wave - 0.64) * 5.6;
        let edge = (phase.fract() - 0.5).abs() * 2.;
        let mut color =
            if phase >= 0. { gradient(&[gold, mint, ink, violet, [59., 48., 106.], dark, dark], edge) } else { dark };
        // Fall off behind the wordmark and the numerals to keep thumbnail contrast.
        let corner = ((u + 0.6).hypot(2. * (v + 0.83)) * 2. - 0.6).clamp(0., 1.);
        let center = ((v.abs() - 0.26) * 5. + (u.abs() - 0.79).max(0.) * 6.).clamp(0., 1.);
        for c in 0..3 {
            color[c] = dark[c] + (color[c] - dark[c]) * (0.13 + 0.87 * center.min(corner));
        }
        let row = ((v + 0.34) * 414.) as i32;
        let col = (x as f32 - 72. + v * 91.) as i32;
        if (0..304).contains(&row) && (0..880).contains(&col) {
            let digit = text.as_bytes()[col as usize / 220] - b'0';
            let alpha = f32::from(digits.get_pixel(u32::from(digit) * 220 + col as u32 % 220, row as u32)[0]) / 255.;
            let shine = v * 1.65 + 0.56 + 0.22 * u + 0.09 * (4. * u).cos();
            let chrome = gradient(
                &[gold, gold, [255., 250., 205.], mint, [94., 148., 88.], [123., 207., 255.], violet, violet],
                shine,
            );
            for c in 0..3 {
                color[c] += alpha * (chrome[c] - color[c]);
            }
        }
        let noise = (x.wrapping_mul(2654435761) ^ y.wrapping_mul(1597334677)).wrapping_mul(2246822519);
        let grain = (noise >> 28) as f32 * 0.45 - 3.;
        let [r, g, b] = color.map(|c| (c + grain) as u8);
        Rgba([r, g, b, 255])
    });
    image::imageops::overlay(&mut image, &logo, 58, 60);
    Ok(render_square(&DynamicImage::ImageRgba8(image), &EDGES)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn year_art_has_all_variants_and_changes_each_year() -> anyhow::Result<()> {
        let current = year_cover(2026)?;
        let next = year_cover(2027)?;
        assert_eq!(current.len(), EDGES.len());
        for (art, other) in current.iter().zip(next) {
            assert_ne!(art.webp, other.webp);
            assert_eq!(image::load_from_memory(&art.webp)?.width(), art.edge);
        }
        Ok(())
    }
}

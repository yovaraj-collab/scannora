//! Flattening a sheet seen in perspective.

use crate::geom::{true_aspect, Homography, Pt, Quad};
use crate::image::Rgb;
use crate::Result;
use rayon::prelude::*;

/// Catmull-Rom weights for a fractional offset.
#[inline]
fn cubic(t: f32) -> [f32; 4] {
    let (t2, t3) = (t * t, t * t * t);
    [
        -0.5 * t3 + t2 - 0.5 * t,
        1.5 * t3 - 2.5 * t2 + 1.0,
        -1.5 * t3 + 2.0 * t2 + 0.5 * t,
        0.5 * t3 - 0.5 * t2,
    ]
}

#[inline]
fn sample(src: &Rgb, x: f32, y: f32) -> [f32; 3] {
    let (x, y) = (
        x.clamp(0.0, (src.w - 1) as f32),
        y.clamp(0.0, (src.h - 1) as f32),
    );
    let (xi, yi) = (x as isize, y as isize);
    let (wx, wy) = (cubic(x - xi as f32), cubic(y - yi as f32));
    let mut out = [0.0f32; 3];
    for (j, wyj) in wy.iter().enumerate() {
        let yy = (yi + j as isize - 1).clamp(0, src.h as isize - 1) as usize;
        let row = yy * src.w;
        let mut acc = [0.0f32; 3];
        for (i, wxi) in wx.iter().enumerate() {
            let xx = (xi + i as isize - 1).clamp(0, src.w as isize - 1) as usize;
            let p = &src.data[(row + xx) * 3..(row + xx) * 3 + 3];
            acc[0] += p[0] as f32 * wxi;
            acc[1] += p[1] as f32 * wxi;
            acc[2] += p[2] as f32 * wxi;
        }
        for c in 0..3 {
            out[c] += acc[c] * wyj;
        }
    }
    out
}

/// Output size for a flattened sheet. When the sheet is close to `paper` (short/long ratio),
/// the exact paper ratio is used, which removes any leftover stretch.
pub fn output_size(quad_px: Quad, w: usize, h: usize, paper: Option<f32>, max_side: usize) -> (usize, usize) {
    let q = quad_px.0;
    let aspect = true_aspect(quad_px, w as f32, h as f32).clamp(0.05, 20.0);
    let mut short_long = aspect.min(1.0 / aspect);
    if let Some(p) = paper {
        if (short_long / p).max(p / short_long) < 1.07 {
            short_long = p;
        }
    }
    let wide = q[0].dist(q[1]).max(q[3].dist(q[2]));
    let tall = q[0].dist(q[3]).max(q[1].dist(q[2]));
    // Keep the sharper direction's full resolution.
    let long = if aspect > 1.0 {
        wide.max(tall / short_long)
    } else {
        tall.max(wide / short_long)
    }
    .round()
    .clamp(16.0, max_side as f32);
    let short = (long * short_long).round().max(8.0);
    if aspect > 1.0 {
        (long as usize, short as usize)
    } else {
        (short as usize, long as usize)
    }
}

/// `quad` is in 0..1 photo coordinates.
pub fn flatten(src: &Rgb, quad: Quad, paper: Option<f32>, max_side: usize) -> Result<Rgb> {
    let px = quad.scaled(src.w as f32, src.h as f32);
    if !px.is_convex() || px.area().abs() < 64.0 {
        return Err("The crop corners cross over. Please adjust them.".into());
    }
    let (ow, oh) = output_size(px, src.w, src.h, paper, max_side);
    let full = quad.0.iter().zip(Quad::full().0).all(|(a, b)| a.dist(b) < 1e-4);
    if full && ow == src.w && oh == src.h {
        return Ok(src.clone());
    }
    let to = Quad([
        Pt::new(0., 0.),
        Pt::new(ow as f32, 0.),
        Pt::new(ow as f32, oh as f32),
        Pt::new(0., oh as f32),
    ]);
    let hm = Homography::between(to, px).ok_or("The crop corners are not usable")?;
    // How many source pixels land on one output pixel; average several samples when shrinking.
    let ratio = (px.area().abs() / (ow * oh) as f32).sqrt();
    let n = (ratio.ceil() as usize).clamp(1, 4);
    let mut out = Rgb::new(ow, oh);
    out.data
        .par_chunks_exact_mut(ow * 3)
        .enumerate()
        .for_each(|(y, row)| {
            for x in 0..ow {
                let mut s = [0.0f32; 3];
                for j in 0..n {
                    for i in 0..n {
                        let fx = x as f64 + (i as f64 + 0.5) / n as f64;
                        let fy = y as f64 + (j as f64 + 0.5) / n as f64;
                        let (u, v) = hm.map(fx, fy);
                        let p = sample(src, u as f32 - 0.5, v as f32 - 0.5);
                        for c in 0..3 {
                            s[c] += p[c];
                        }
                    }
                }
                let k = 1.0 / (n * n) as f32;
                for c in 0..3 {
                    row[x * 3 + c] = (s[c] * k + 0.5).clamp(0.0, 255.0) as u8;
                }
            }
        });
    Ok(out)
}

/// Plain resize with the same smooth sampling.
pub fn resize(src: &Rgb, w: usize, h: usize) -> Rgb {
    let (w, h) = (w.max(1), h.max(1));
    let k = (src.w as f32 / w as f32, src.h as f32 / h as f32);
    let n = (k.0.max(k.1).ceil() as usize).clamp(1, 4);
    let mut out = Rgb::new(w, h);
    out.data.par_chunks_exact_mut(w * 3).enumerate().for_each(|(y, row)| {
        for x in 0..w {
            let mut s = [0.0f32; 3];
            for i in 0..n * n {
                let fx = x as f32 + ((i % n) as f32 + 0.5) / n as f32;
                let fy = y as f32 + ((i / n) as f32 + 0.5) / n as f32;
                let p = sample(src, fx * k.0 - 0.5, fy * k.1 - 0.5);
                (0..3).for_each(|c| s[c] += p[c]);
            }
            for c in 0..3 {
                row[x * 3 + c] = (s[c] / (n * n) as f32 + 0.5).clamp(0.0, 255.0) as u8;
            }
        }
    });
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a4_snaps_to_exact_ratio() {
        let q = Quad([
            Pt::new(100., 100.),
            Pt::new(1100., 100.),
            Pt::new(1100., 1480.),
            Pt::new(100., 1480.),
        ]);
        let (w, h) = output_size(q, 1200, 1600, Some(210.0 / 297.0), 4000);
        assert!((w as f32 / h as f32 - 210.0 / 297.0).abs() < 0.001);
        // A receipt keeps its own shape.
        let q = Quad([
            Pt::new(100., 100.),
            Pt::new(500., 100.),
            Pt::new(500., 1480.),
            Pt::new(100., 1480.),
        ]);
        let (w, h) = output_size(q, 1200, 1600, Some(210.0 / 297.0), 4000);
        assert!((w as f32 / h as f32 - 400.0 / 1380.0).abs() < 0.01);
    }

    #[test]
    fn crossed_corners_are_refused() {
        let img = Rgb::new(100, 100);
        let q = Quad([
            Pt::new(0., 0.),
            Pt::new(1., 1.),
            Pt::new(1., 0.),
            Pt::new(0., 1.),
        ]);
        assert!(flatten(&img, q, None, 100).is_err());
    }
}

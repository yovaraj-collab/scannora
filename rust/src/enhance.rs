//! Making a flattened photo look like a scan.

use crate::image::{span, Rgb};
use rayon::prelude::*;
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Filter {
    /// Untouched light and colour.
    Original,
    /// Even light, clean white paper, true ink colours.
    Color,
    Grey,
    /// Crisp black on white.
    Bw,
}

/// Sliders run from -100 to 100. Zero is the recommended look, worked out from the page itself.
#[derive(Clone, Copy, Debug)]
pub struct Look {
    pub filter: Filter,
    pub brightness: f32,
    pub contrast: f32,
    pub sharpness: f32,
    /// Wipe desk showing along the edge of a cropped sheet.
    pub trim: bool,
    /// A printed card rather than a sheet of paper: keep its own background colours.
    pub card: bool,
}

fn percentile(hist: &[u32; 256], share: f32) -> u8 {
    let total: u32 = hist.iter().sum();
    let goal = (total as f32 * share) as u32;
    let mut acc = 0;
    for (v, c) in hist.iter().enumerate() {
        acc += c;
        if acc > goal {
            return v as u8;
        }
    }
    255
}

struct Lighting {
    gw: usize,
    gh: usize,
    /// Paper brightness across the page.
    level: Vec<f32>,
    /// Per-channel cast of the paper, averaging to 1.
    cast: [f32; 3],
}

fn luma(p: &[u8]) -> f32 {
    0.299 * p[0] as f32 + 0.587 * p[1] as f32 + 0.114 * p[2] as f32
}

/// Estimate how the light falls across the paper, ignoring print and pictures.
fn lighting(img: &Rgb) -> Lighting {
    let long = img.w.max(img.h);
    let cell = (long as f32 / 56.0).max(4.0);
    let gw = ((img.w as f32 / cell).round() as usize).max(2);
    let gh = ((img.h as f32 / cell).round() as usize).max(2);
    let cells: Vec<(f32, [f32; 3])> = (0..gw * gh)
        .into_par_iter()
        .map(|i| {
            let (y0, y1) = span(i / gw, gh, img.h);
            let (x0, x1) = span(i % gw, gw, img.w);
            let step = (((y1 - y0) / 14).max(1), ((x1 - x0) / 14).max(1));
            let mut hist = [0u32; 256];
            for y in (y0..y1).step_by(step.0) {
                for x in (x0..x1).step_by(step.1) {
                    hist[luma(&img.px(x, y)) as usize] += 1;
                }
            }
            // The brighter part of a cell is paper unless the cell is all picture.
            let p = percentile(&hist, 0.80) as f32;
            let (mut s, mut n) = ([0.0f32; 3], 0.0f32);
            for y in (y0..y1).step_by(step.0) {
                for x in (x0..x1).step_by(step.1) {
                    let c = img.px(x, y);
                    if (luma(&c) - p).abs() < 6.0 {
                        for k in 0..3 {
                            s[k] += c[k] as f32;
                        }
                        n += 1.0;
                    }
                }
            }
            (p.max(1.0), s.map(|v| v / n.max(1.0)))
        })
        .collect();

    let mut order: Vec<f32> = cells.iter().map(|c| c.0).collect();
    order.sort_by(f32::total_cmp);
    let bright = order[(order.len() * 85 / 100).min(order.len() - 1)];
    let mid = |k: usize| {
        let mut v: Vec<f32> = cells
            .iter()
            .filter(|c| c.0 > bright * 0.72)
            .map(|c| c.1[k] / c.0)
            .collect();
        v.sort_by(f32::total_cmp);
        v.get(v.len() / 2).copied().unwrap_or(1.0)
    };
    // Correct a lamp's tint, but leave genuinely coloured paper mostly alone.
    let mut cast = [mid(0), mid(1), mid(2)].map(|v| v.clamp(0.72, 1.3));
    let spread = cast.iter().copied().fold(0.0, f32::max) - cast.iter().copied().fold(9.0, f32::min);
    let strength = if spread < 0.34 { 1.0 } else { 0.34 / spread };
    cast = cast.map(|v| 1.0 + (v - 1.0) * strength);

    // Drop cells that are pictures or dark blocks: much darker than paper, or strongly coloured.
    // A shadow falls off gradually, so compare with the brightest neighbours, not the whole page.
    let r = 5isize;
    let mut known: Vec<Option<f32>> = (0..gw * gh)
        .map(|i| {
            let (x, y) = ((i % gw) as isize, (i / gw) as isize);
            let mut top = 0.0f32;
            for yy in (y - r).max(0)..=(y + r).min(gh as isize - 1) {
                for xx in (x - r).max(0)..=(x + r).min(gw as isize - 1) {
                    top = top.max(cells[yy as usize * gw + xx as usize].0);
                }
            }
            let (v, c) = cells[i];
            let tint = (0..3).map(|k| (c[k] / v / cast[k] - 1.0).abs()).fold(0.0, f32::max);
            // A shadow is dimmer but keeps the paper's colour. Dim and tinted means a picture.
            let allowed = if v > top * 0.88 { 0.14 } else { 0.055 };
            (v > top * 0.62 && v > bright * 0.30 && tint < allowed).then_some(v)
        })
        .collect();
    // A picture leaves odd "paper" cells inside it. Keep a cell only if most neighbours agree.
    let first = known.clone();
    for i in 0..known.len() {
        let (x, y) = (i % gw, i / gw);
        let (mut yes, mut all) = (0, 0);
        for yy in y.saturating_sub(2)..=(y + 2).min(gh - 1) {
            for xx in x.saturating_sub(2)..=(x + 2).min(gw - 1) {
                all += 1;
                yes += first[yy * gw + xx].is_some() as u32;
            }
        }
        if yes * 2 < all {
            known[i] = None;
        }
    }
    if known.iter().flatten().count() * 12 < known.len() {
        // Mostly picture: treat the light as even.
        return Lighting { gw, gh, level: vec![bright.max(150.0); gw * gh], cast: [1.0; 3] };
    }
    // Fill the gaps from their edges inwards.
    while known.iter().any(Option::is_none) {
        let prev = known.clone();
        for i in 0..known.len() {
            if prev[i].is_some() {
                continue;
            }
            let (x, y) = (i % gw, i / gw);
            let (mut s, mut n) = (0.0, 0.0);
            for yy in y.saturating_sub(1)..=(y + 1).min(gh - 1) {
                for xx in x.saturating_sub(1)..=(x + 1).min(gw - 1) {
                    if let Some(v) = prev[yy * gw + xx] {
                        s += v;
                        n += 1.0;
                    }
                }
            }
            if n > 0.0 {
                known[i] = Some(s / n);
            }
        }
    }
    let mut level: Vec<f32> = known.into_iter().flatten().collect();
    for _ in 0..2 {
        let prev = level.clone();
        for y in 0..gh {
            for x in 0..gw {
                let (mut s, mut n) = (0.0, 0.0);
                for yy in y.saturating_sub(1)..=(y + 1).min(gh - 1) {
                    for xx in x.saturating_sub(1)..=(x + 1).min(gw - 1) {
                        s += prev[yy * gw + xx];
                        n += 1.0;
                    }
                }
                level[y * gw + x] = s / n;
            }
        }
    }
    Lighting { gw, gh, level, cast }
}

impl Lighting {
    #[inline]
    fn at(&self, u: f32, v: f32) -> f32 {
        let x = (u * self.gw as f32 - 0.5).clamp(0.0, self.gw as f32 - 1.0);
        let y = (v * self.gh as f32 - 0.5).clamp(0.0, self.gh as f32 - 1.0);
        let (xi, yi) = (x as usize, y as usize);
        let (x1, y1) = ((xi + 1).min(self.gw - 1), (yi + 1).min(self.gh - 1));
        let (fx, fy) = (x - xi as f32, y - yi as f32);
        let l = &self.level;
        (l[yi * self.gw + xi] * (1.0 - fx) + l[yi * self.gw + x1] * fx) * (1.0 - fy)
            + (l[y1 * self.gw + xi] * (1.0 - fx) + l[y1 * self.gw + x1] * fx) * fy
    }
}

/// Even out the light so the paper reads as `white` everywhere.
fn flatten_light(img: &mut Rgb, white: f32) {
    let light = lighting(img);
    let (w, h) = (img.w, img.h);
    img.data.par_chunks_exact_mut(w * 3).enumerate().for_each(|(y, row)| {
        let v = (y as f32 + 0.5) / h as f32;
        for x in 0..w {
            let l = light.at((x as f32 + 0.5) / w as f32, v);
            let g = (white / l).min(6.0);
            let p = &mut row[x * 3..x * 3 + 3];
            for c in 0..3 {
                p[c] = (p[c] as f32 * g / light.cast[c] + 0.5).min(255.0) as u8;
            }
        }
    });
}

fn histogram(img: &Rgb) -> [u32; 256] {
    let mut hist = [0u32; 256];
    let step = (img.w * img.h / 200_000).max(1);
    for p in img.data.chunks_exact(3).step_by(step) {
        hist[luma(p) as usize] += 1;
    }
    hist
}

/// Apply a brightness curve while keeping each pixel's hue.
fn apply_curve(img: &mut Rgb, curve: &[f32; 256], colour: f32) {
    img.data.par_chunks_exact_mut(3).for_each(|p| {
        let y = luma(p);
        let t = curve[y as usize];
        let g = if y > 0.5 { t / y } else { 1.0 };
        for v in p.iter_mut() {
            let out = t + (*v as f32 * g - t) * colour;
            *v = (out + 0.5).clamp(0.0, 255.0) as u8;
        }
    });
}

/// Sharpen brightness only, so colours don't fringe, and skip flat areas so noise stays quiet.
fn sharpen(img: &mut Rgb, amount: f32) {
    if amount <= 0.01 || img.w < 5 || img.h < 5 {
        return;
    }
    let (w, h) = (img.w, img.h);
    let y: Vec<f32> = img.data.par_chunks_exact(3).map(luma).collect();
    let mut soft = vec![0.0f32; w * h];
    soft.par_chunks_exact_mut(w).enumerate().for_each(|(j, row)| {
        let r = |k: isize| {
            let yy = (j as isize + k).clamp(0, h as isize - 1) as usize;
            &y[yy * w..(yy + 1) * w]
        };
        let (a, b, c, d, e) = (r(-2), r(-1), r(0), r(1), r(2));
        let col: Vec<f32> = (0..w)
            .map(|x| (a[x] + 4.0 * b[x] + 6.0 * c[x] + 4.0 * d[x] + e[x]) / 16.0)
            .collect();
        for x in 0..w {
            let g = |k: isize| col[(x as isize + k).clamp(0, w as isize - 1) as usize];
            row[x] = (g(-2) + 4.0 * g(-1) + 6.0 * g(0) + 4.0 * g(1) + g(2)) / 16.0;
        }
    });
    img.data
        .par_chunks_exact_mut(3)
        .zip(y.par_iter().zip(soft.par_iter()))
        .for_each(|(p, (y, s))| {
            let d = y - s;
            let gate = ((d.abs() - 1.5) / 4.0).clamp(0.0, 1.0);
            let add = (d * amount * gate).clamp(-60.0, 60.0);
            for v in p.iter_mut() {
                *v = (*v as f32 + add + 0.5).clamp(0.0, 255.0) as u8;
            }
        });
}

/// Adaptive black and white (Sauvola) with soft edges, so print stays smooth.
fn binarise(img: &mut Rgb, bias: f32) {
    let (w, h) = (img.w, img.h);
    let y: Vec<u8> = img.data.par_chunks_exact(3).map(|p| luma(p) as u8).collect();
    let mut sum = vec![0u64; (w + 1) * (h + 1)];
    let mut sq = vec![0u64; (w + 1) * (h + 1)];
    for j in 0..h {
        let (mut a, mut b) = (0u64, 0u64);
        for i in 0..w {
            let v = y[j * w + i] as u64;
            a += v;
            b += v * v;
            let k = (j + 1) * (w + 1) + i + 1;
            sum[k] = sum[k - w - 1] + a;
            sq[k] = sq[k - w - 1] + b;
        }
    }
    let r = (w.max(h) / 70).max(8);
    img.data.par_chunks_exact_mut(w * 3).enumerate().for_each(|(j, row)| {
        let (y0, y1) = (j.saturating_sub(r), (j + r + 1).min(h));
        for i in 0..w {
            let (x0, x1) = (i.saturating_sub(r), (i + r + 1).min(w));
            let n = ((y1 - y0) * (x1 - x0)) as f32;
            let area = |t: &[u64]| {
                (t[y1 * (w + 1) + x1] + t[y0 * (w + 1) + x0]
                    - t[y0 * (w + 1) + x1]
                    - t[y1 * (w + 1) + x0]) as f32
            };
            let m = area(&sum) / n;
            let sd = (area(&sq) / n - m * m).max(0.0).sqrt();
            let t = m * (1.0 + 0.22 * (sd / 128.0 - 1.0)) - bias;
            let v = y[j * w + i] as f32;
            let o = ((v - t) / 26.0 + 0.5).clamp(0.0, 1.0) * 255.0;
            row[i * 3..i * 3 + 3].fill(o as u8);
        }
    });
}

/// Brighten a dull photo of a card evenly, so its lightest parts read as white and its colours stay.
fn lift(img: &mut Rgb) {
    let top = percentile(&histogram(img), 0.97) as f32;
    let gain = (240.0 / top.max(1.0)).clamp(1.0, 2.2);
    img.data.par_iter_mut().for_each(|v| *v = (*v as f32 * gain + 0.5).min(255.0) as u8);
}

/// Clean the page in place. Returns true when the result is grey.
pub fn apply(img: &mut Rgb, look: Look) -> bool {
    let grey = matches!(look.filter, Filter::Grey | Filter::Bw);
    if look.card {
        if look.filter != Filter::Original {
            lift(img);
        }
    } else if look.filter != Filter::Original {
        flatten_light(img, 243.0);
        if look.trim {
            clean_edges(img);
        }
    }
    if grey {
        img.data.par_chunks_exact_mut(3).for_each(|p| {
            let y = (luma(p) + 0.5) as u8;
            p.fill(y);
        });
    }
    if look.filter == Filter::Bw {
        sharpen(img, 0.5 + look.sharpness.max(0.0) / 100.0);
        binarise(img, look.brightness * 0.45 - look.contrast * 0.12);
        return true;
    }

    // Recommended levels: ink goes dark, paper goes white, mid-tones stay honest.
    let (mut lo, mut hi, mut colour) = (0.0f32, 255.0f32, 1.0f32);
    if look.filter != Filter::Original {
        let hist = histogram(img);
        lo = (percentile(&hist, 0.004) as f32 * 0.85).min(85.0);
        hi = 236.0;
        colour = 1.12;
    }
    let b = look.brightness / 100.0;
    let c = look.contrast / 100.0;
    let gain = if c >= 0.0 { 1.0 + c * 1.6 } else { 1.0 + c * 0.75 };
    let mut curve = [0.0f32; 256];
    for (i, o) in curve.iter_mut().enumerate() {
        let mut t = ((i as f32 - lo) / (hi - lo)).clamp(0.0, 1.0);
        // Gamma keeps black and white fixed while brightness moves the middle.
        t = t.powf(2f32.powf(-b * 1.2));
        // Pivot nearer the paper than the ink: contrast then darkens print, not the page.
        let pivot = 0.62;
        t = ((t - pivot) * gain + pivot + b * 0.12).clamp(0.0, 1.0);
        *o = t * 255.0;
    }
    apply_curve(img, &curve, if grey { 0.0 } else { colour });
    let base = if look.filter == Filter::Original { 0.0 } else { 0.55 };
    sharpen(img, (base + look.sharpness / 100.0 * 1.6).max(0.0));
    grey
}

/// Paint clean paper over the sliver of desk left along the sheet's edge. Only the outer 0.6 % is touched, and only
/// where clean paper starts right behind it, so pictures and lines that run off the page survive.
fn clean_edges(img: &mut Rgb) {
    let (w, h) = (img.w, img.h);
    let band = (w.min(h) as f32 * 0.006).ceil() as usize + 1;
    if w < band * 8 || h < band * 8 {
        return;
    }
    let clean = |d: &[u8], i: usize| d[i * 3..i * 3 + 3].iter().all(|&v| v >= 226);
    let mut side = |n: usize, at: &dyn Fn(usize, usize) -> usize| {
        for k in 0..n {
            if (band..band + 3).all(|j| clean(&img.data, at(k, j))) {
                let from = at(k, band + 1) * 3;
                for j in 0..band {
                    img.data.copy_within(from..from + 3, at(k, j) * 3);
                }
            }
        }
    };
    side(w, &|k, j| j * w + k);
    side(w, &|k, j| (h - 1 - j) * w + k);
    side(h, &|k, j| k * w + j);
    side(h, &|k, j| k * w + w - 1 - j);
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A page lit from one side, with a line of print.
    fn shaded() -> Rgb {
        let mut img = Rgb::new(600, 800);
        for y in 0..800 {
            for x in 0..600 {
                let light = 110.0 + 120.0 * x as f32 / 600.0;
                let ink = (y / 12) % 3 == 0 && (x / 5) % 2 == 0 && x > 60 && x < 540;
                let v = if ink { light * 0.25 } else { light };
                let i = (y * 600 + x) * 3;
                img.data[i] = v as u8;
                img.data[i + 1] = (v * 0.95) as u8;
                img.data[i + 2] = (v * 0.82) as u8;
            }
        }
        img
    }

    fn look(filter: Filter) -> Look {
        Look { filter, brightness: 0.0, contrast: 0.0, sharpness: 0.0, trim: false, card: false }
    }

    #[test]
    fn paper_becomes_evenly_white() {
        for f in [Filter::Color, Filter::Grey, Filter::Bw] {
            let mut img = shaded();
            apply(&mut img, look(f));
            for (x, y) in [(20, 400), (300, 18), (580, 700)] {
                assert!(img.px(x, y).iter().all(|&v| v > 235), "{f:?} {:?}", img.px(x, y));
            }
            assert!(img.px(302, 364)[1] < 90, "{f:?} ink {:?}", img.px(302, 364));
        }
    }

    #[test]
    fn original_is_untouched_at_zero() {
        let mut img = shaded();
        let before = img.data.clone();
        apply(&mut img, look(Filter::Original));
        let worst = img.data.iter().zip(&before).map(|(a, b)| a.abs_diff(*b)).max();
        assert!(worst.unwrap() <= 2, "{worst:?}");
    }

    #[test]
    fn sliders_go_the_right_way() {
        let mean = |b, c| {
            let mut img = shaded();
            apply(&mut img, Look { brightness: b, contrast: c, ..look(Filter::Original) });
            img.data.iter().map(|&v| v as u64).sum::<u64>() / img.data.len() as u64
        };
        assert!(mean(50.0, 0.0) > mean(0.0, 0.0) + 10);
        assert!(mean(-50.0, 0.0) + 10 < mean(0.0, 0.0));
    }

    #[test]
    fn desk_sliver_goes_but_content_stays() {
        let mut img = Rgb::new(600, 800);
        img.data.fill(255);
        let mut dot = |x: usize, y: usize| img.data[(y * 600 + x) * 3..][..3].fill(90);
        (0..600).for_each(|x| dot(x, 1));
        (0..800).for_each(|y| (598..600).for_each(|x| dot(x, y)));
        (0..60).for_each(|x| dot(x, 400)); // a line drawn off the left edge
        clean_edges(&mut img);
        assert_eq!(img.px(300, 1), [255; 3]);
        assert_eq!(img.px(599, 300), [255; 3]);
        assert_eq!(img.px(0, 400), [90; 3]);
    }
}

//! Finding the sheet of paper.
//!
//! 1. Shrink the frame, which blurs away print but keeps the paper's outline.
//! 2. Take gradients of brightness *and* colour, so white paper on a pale wooden desk still shows.
//! 3. Vote for straight lines (Hough transform, limited to each pixel's own edge direction).
//! 4. Try every four-line shape and score how much real edge lies under each side.
//! 5. For photos, slide each side to the exact edge at high resolution.

use crate::geom::{Pt, Quad};
use crate::image::{span, Rgb};
use rayon::prelude::*;

/// Brightness plus two colour channels, as floats.
pub struct Planes {
    pub w: usize,
    pub h: usize,
    pub ch: [Vec<f32>; 3],
}

#[derive(Clone, Copy, Debug)]
pub struct Found {
    /// Corners in 0..1 coordinates.
    pub quad: Quad,
    /// 0..1
    pub confidence: f32,
    /// Ranking used to compare finds in the same picture.
    pub score: f32,
}

/// Camera frame planes as delivered by Android (YUV_420_888).
pub struct Yuv<'a> {
    pub w: usize,
    pub h: usize,
    pub y: &'a [u8],
    pub y_stride: usize,
    pub u: &'a [u8],
    pub v: &'a [u8],
    pub uv_stride: usize,
    pub uv_step: usize,
}

impl Yuv<'_> {
    pub fn is_valid(&self) -> bool {
        let (cw, ch) = (self.w / 2, self.h / 2);
        let need = |stride: usize, step: usize, w: usize, h: usize| {
            stride.checked_mul(h - 1).map(|n| n + (w - 1) * step + 1)
        };
        self.w >= 16
            && self.h >= 16
            && self.uv_step >= 1
            && self.y_stride >= self.w
            && need(self.y_stride, 1, self.w, self.h).is_some_and(|n| n <= self.y.len())
            && need(self.uv_stride, self.uv_step, cw, ch)
                .is_some_and(|n| n <= self.u.len() && n <= self.v.len())
    }
}

fn shrink(
    w: usize,
    h: usize,
    nw: usize,
    nh: usize,
    get: impl Fn(usize, usize) -> f32,
) -> Vec<f32> {
    let mut out = vec![0.0; nw * nh];
    for y in 0..nh {
        let (y0, y1) = span(y, nh, h);
        for x in 0..nw {
            let (x0, x1) = span(x, nw, w);
            let mut s = 0.0;
            for yy in y0..y1 {
                for xx in x0..x1 {
                    s += get(xx, yy);
                }
            }
            out[y * nw + x] = s / ((y1 - y0) * (x1 - x0)) as f32;
        }
    }
    out
}

fn fit(w: usize, h: usize, max: usize) -> (usize, usize) {
    let long = w.max(h);
    if long <= max {
        (w, h)
    } else {
        ((w * max / long).max(1), (h * max / long).max(1))
    }
}

impl Planes {
    pub fn from_yuv(f: &Yuv, max: usize) -> Planes {
        let (nw, nh) = fit(f.w, f.h, max);
        let (cw, chh) = (f.w / 2, f.h / 2);
        Planes {
            w: nw,
            h: nh,
            ch: [
                shrink(f.w, f.h, nw, nh, |x, y| f.y[y * f.y_stride + x] as f32),
                shrink(cw, chh, nw, nh, |x, y| f.u[y * f.uv_stride + x * f.uv_step] as f32),
                shrink(cw, chh, nw, nh, |x, y| f.v[y * f.uv_stride + x * f.uv_step] as f32),
            ],
        }
    }

    pub fn from_rgb(img: &Rgb, max: usize) -> Planes {
        let s = img.shrunk(max);
        let n = s.w * s.h;
        let mut ch = [
            Vec::with_capacity(n),
            Vec::with_capacity(n),
            Vec::with_capacity(n),
        ];
        for p in s.data.chunks_exact(3) {
            let (r, g, b) = (p[0] as f32, p[1] as f32, p[2] as f32);
            ch[0].push(0.299 * r + 0.587 * g + 0.114 * b);
            ch[1].push(128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b);
            ch[2].push(128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b);
        }
        Planes { w: s.w, h: s.h, ch }
    }

    /// Rotate clockwise by quarter turns.
    pub fn rotated(self, turns: u8) -> Planes {
        let turns = turns % 4;
        if turns == 0 {
            return self;
        }
        let (w, h) = (self.w, self.h);
        let (nw, nh) = if turns == 2 { (w, h) } else { (h, w) };
        let ch = self.ch.map(|c| {
            let mut out = vec![0.0; w * h];
            for y in 0..nh {
                for x in 0..nw {
                    let (sx, sy) = match turns {
                        1 => (y, h - 1 - x),
                        2 => (w - 1 - x, h - 1 - y),
                        _ => (w - 1 - y, x),
                    };
                    out[y * nw + x] = c[sy * w + sx];
                }
            }
            out
        });
        Planes { w: nw, h: nh, ch }
    }

    pub fn luma(&self, x: f32, y: f32) -> f32 {
        bilinear(&self.ch[0], self.w, self.h, x, y)
    }
}

fn bilinear(d: &[f32], w: usize, h: usize, x: f32, y: f32) -> f32 {
    let (x, y) = (x.clamp(0.0, w as f32 - 1.001), y.clamp(0.0, h as f32 - 1.001));
    let (xi, yi) = (x as usize, y as usize);
    let (fx, fy) = (x - xi as f32, y - yi as f32);
    let (x1, y1) = ((xi + 1).min(w - 1), (yi + 1).min(h - 1));
    let top = d[yi * w + xi] * (1.0 - fx) + d[yi * w + x1] * fx;
    let bot = d[y1 * w + xi] * (1.0 - fx) + d[y1 * w + x1] * fx;
    top * (1.0 - fy) + bot * fy
}

fn blur(d: &[f32], w: usize, h: usize) -> Vec<f32> {
    // 5-tap binomial, both ways.
    const K: [f32; 5] = [1. / 16., 4. / 16., 6. / 16., 4. / 16., 1. / 16.];
    let mut tmp = vec![0.0; w * h];
    let mut out = vec![0.0; w * h];
    for y in 0..h {
        for x in 0..w {
            let mut s = 0.0;
            for (k, c) in K.iter().enumerate() {
                let xx = (x + k).saturating_sub(2).min(w - 1);
                s += c * d[y * w + xx];
            }
            tmp[y * w + x] = s;
        }
    }
    for y in 0..h {
        for (k, c) in K.iter().enumerate() {
            let yy = (y + k).saturating_sub(2).min(h - 1);
            for x in 0..w {
                out[y * w + x] += c * tmp[yy * w + x];
            }
        }
    }
    out
}

struct Edges {
    w: usize,
    h: usize,
    mag: Vec<f32>,
    /// Unit gradient direction.
    dir: Vec<(f32, f32)>,
    /// Thinned edge pixels that passed the threshold.
    points: Vec<(usize, usize)>,
    level: f32,
}

fn edges(p: &Planes) -> Edges {
    let (w, h) = (p.w, p.h);
    let mut mag = vec![0.0f32; w * h];
    let mut dir = vec![(0.0f32, 0.0f32); w * h];
    for (c, plane) in p.ch.iter().enumerate() {
        let b = blur(plane, w, h);
        // Colour is less noisy after shrinking but also weaker, so it counts for more.
        let gain = if c == 0 { 1.0 } else { 1.8 } / 8.0;
        for y in 1..h - 1 {
            for x in 1..w - 1 {
                let at = |dx: isize, dy: isize| {
                    b[(y as isize + dy) as usize * w + (x as isize + dx) as usize]
                };
                let gx = (at(1, -1) + 2.0 * at(1, 0) + at(1, 1)
                    - at(-1, -1)
                    - 2.0 * at(-1, 0)
                    - at(-1, 1))
                    * gain;
                let gy = (at(-1, 1) + 2.0 * at(0, 1) + at(1, 1)
                    - at(-1, -1)
                    - 2.0 * at(0, -1)
                    - at(1, -1))
                    * gain;
                let m = gx.hypot(gy);
                let i = y * w + x;
                if m > mag[i] {
                    mag[i] = m;
                    dir[i] = (gx / m, gy / m);
                }
            }
        }
    }
    // Threshold from the picture's own noise floor.
    let mut sorted: Vec<f32> = mag.iter().step_by(7).copied().collect();
    sorted.sort_by(f32::total_cmp);
    let median = sorted[sorted.len() / 2];
    let level = (median * 2.2).clamp(1.1, 9.0);
    let mut points = Vec::new();
    for y in 2..h - 2 {
        for x in 2..w - 2 {
            let i = y * w + x;
            if mag[i] < level {
                continue;
            }
            let (dx, dy) = dir[i];
            let (fx, fy) = (x as f32, y as f32);
            let a = bilinear(&mag, w, h, fx + dx, fy + dy);
            let b = bilinear(&mag, w, h, fx - dx, fy - dy);
            if mag[i] >= a && mag[i] > b {
                points.push((x, y));
            }
        }
    }
    Edges { w, h, mag, dir, points, level }
}

/// `x*cos + y*sin = rho`
#[derive(Clone, Copy, Debug)]
struct Line {
    c: f32,
    s: f32,
    rho: f32,
}

impl Line {
    fn meet(&self, o: &Line) -> Option<Pt> {
        let d = self.c * o.s - self.s * o.c;
        (d.abs() > 0.2).then(|| {
            Pt::new(
                (self.rho * o.s - o.rho * self.s) / d,
                (self.c * o.rho - o.c * self.rho) / d,
            )
        })
    }
}

/// Angle between two undirected lines, 0..90 degrees in radians.
fn between(a: &Line, b: &Line) -> f32 {
    (a.c * b.c + a.s * b.s).abs().min(1.0).acos()
}

/// Weighted least-squares line through points. Returns None when they don't form a line.
fn fit_line(pts: &[(f32, f32, f32)]) -> Option<Line> {
    let sw: f32 = pts.iter().map(|p| p.2).sum();
    if pts.len() < 6 || sw <= 0.0 {
        return None;
    }
    let mx = pts.iter().map(|p| p.0 * p.2).sum::<f32>() / sw;
    let my = pts.iter().map(|p| p.1 * p.2).sum::<f32>() / sw;
    let (mut xx, mut xy, mut yy) = (0.0, 0.0, 0.0);
    for p in pts {
        let (dx, dy) = (p.0 - mx, p.1 - my);
        xx += p.2 * dx * dx;
        xy += p.2 * dx * dy;
        yy += p.2 * dy * dy;
    }
    // Direction of least spread is the normal.
    let t = 0.5 * (2.0 * xy).atan2(xx - yy) + std::f32::consts::FRAC_PI_2;
    let (s, c) = t.sin_cos();
    Some(Line { c, s, rho: mx * c + my * s })
}

const LINES: usize = 36;

fn lines(e: &Edges) -> Vec<Line> {
    const N: usize = 180;
    let diag = ((e.w * e.w + e.h * e.h) as f32).sqrt();
    let half = diag.ceil() as usize + 2;
    let cols = half * 2 + 1;
    let trig: Vec<(f32, f32)> = (0..N).map(|t| (t as f32).to_radians().sin_cos()).collect();
    let mut acc = vec![0.0f32; N * cols];
    let cap = e.level * 5.0;
    for &(x, y) in &e.points {
        let i = y * e.w + x;
        let (dx, dy) = e.dir[i];
        let a = dy.atan2(dx).to_degrees().round() as i32;
        // Strong print must not drown out a faint paper edge.
        let v = (e.mag[i].min(cap) / e.level).sqrt();
        for d in -4..=4i32 {
            let t = (a + d).rem_euclid(180) as usize;
            let (s, c) = trig[t];
            let r = x as f32 * c + y as f32 * s + half as f32;
            let r0 = r as usize;
            let f = r - r0 as f32;
            let vote = v * (1.0 - d.abs() as f32 * 0.1);
            acc[t * cols + r0] += vote * (1.0 - f);
            acc[t * cols + r0 + 1] += vote * f;
        }
    }
    let min_votes = 0.10 * e.w.min(e.h) as f32;
    let mut out: Vec<Line> = Vec::new();
    while out.len() < LINES {
        let (best, v) = acc
            .iter()
            .enumerate()
            .fold((0, 0.0f32), |m, (i, &v)| if v > m.1 { (i, v) } else { m });
        if v < min_votes {
            break;
        }
        let (t, r) = (best / cols, best % cols);
        // Clear the neighbourhood so the next peak is a different line.
        for dt in -7..=7i32 {
            let tt = t as i32 + dt;
            let flip = !(0..N as i32).contains(&tt);
            let tt = tt.rem_euclid(N as i32) as usize;
            let rr = if flip { cols - 1 - r } else { r } as i32;
            for dr in -4..=4i32 {
                let k = rr + dr;
                if (0..cols as i32).contains(&k) {
                    acc[tt * cols + k as usize] = 0.0;
                }
            }
        }
        let (s, c) = trig[t];
        let mut line = Line { c, s, rho: r as f32 - half as f32 };
        for tol in [3.0f32, 1.6] {
            let near: Vec<(f32, f32, f32)> = e
                .points
                .iter()
                .filter_map(|&(x, y)| {
                    let i = y * e.w + x;
                    let d = (x as f32 * line.c + y as f32 * line.s - line.rho).abs();
                    let along = (e.dir[i].0 * line.c + e.dir[i].1 * line.s).abs();
                    (d < tol && along > 0.95).then_some((x as f32, y as f32, e.mag[i].min(cap)))
                })
                .collect();
            if let Some(l) = fit_line(&near) {
                if between(&l, &line) < 0.12 {
                    line = l;
                }
            }
        }
        let dup = out.iter().any(|o| {
            let sign = if o.c * line.c + o.s * line.s < 0.0 { -1.0 } else { 1.0 };
            between(o, &line) < 0.02 && (o.rho - sign * line.rho).abs() < 1.5
        });
        if !dup {
            out.push(line);
        }
    }
    out
}

/// Share of the segment that lies on a real edge pointing the right way.
fn support(e: &Edges, a: Pt, b: Pt) -> f32 {
    let len = a.dist(b);
    if len < 4.0 {
        return 0.0;
    }
    let (nx, ny) = (-(b.y - a.y) / len, (b.x - a.x) / len);
    let n = ((len / 4.0) as usize).clamp(12, 48);
    let (mut hit, mut seen) = (0.0f32, 0usize);
    for k in 0..n {
        let t = 0.03 + 0.94 * k as f32 / (n - 1) as f32;
        let (x, y) = (a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t);
        seen += 1;
        let mut best = 0.0f32;
        for o in [-1.0f32, 0.0, 1.0] {
            let (xi, yi) = ((x + nx * o).round() as isize, (y + ny * o).round() as isize);
            if xi < 1 || yi < 1 || xi >= e.w as isize - 1 || yi >= e.h as isize - 1 {
                continue;
            }
            let i = yi as usize * e.w + xi as usize;
            let (dx, dy) = e.dir[i];
            if e.mag[i] >= e.level * 0.8 && (dx * nx + dy * ny).abs() > 0.88 {
                best = best.max((e.mag[i] / (e.level * 1.6)).min(1.0));
            }
        }
        hit += best;
    }
    hit / seen as f32
}

/// How cleanly each side separates two different surfaces.
///
/// Print, ruled lines and table borders have the same paper on both sides, and a patterned cloth
/// flips back and forth along the side. Only a real paper edge steps the same way all along.
/// Returns (0..1 separation, 0..1 agreement between the four sides on which one is brighter).
fn separation(p: &Planes, q: &Quad) -> (f32, f32) {
    let c = Pt::new(
        q.0.iter().map(|p| p.x).sum::<f32>() / 4.0,
        q.0.iter().map(|p| p.y).sum::<f32>() / 4.0,
    );
    const N: usize = 20;
    let (mut each, mut steps) = ([0.0f32; 4], [0.0f32; 4]);
    for i in 0..4 {
        let (a, b) = (q.0[i], q.0[(i + 1) % 4]);
        let len = a.dist(b).max(1.0);
        let (mut nx, mut ny) = (-(b.y - a.y) / len, (b.x - a.x) / len);
        if (c.x - a.x) * nx + (c.y - a.y) * ny < 0.0 {
            nx = -nx;
            ny = -ny;
        }
        for (ch, plane) in p.ch.iter().enumerate() {
            let at = |x: f32, y: f32| bilinear(plane, p.w, p.h, x, y);
            let (mut net, mut total) = (0.0f32, 0.0f32);
            for k in 0..N {
                let t = (k as f32 + 0.7) / (N as f32 + 0.4);
                let (x, y) = (a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t);
                let inside = at(x + nx * 3.0, y + ny * 3.0) + at(x + nx * 5.0, y + ny * 5.0);
                let outside = at(x - nx * 3.0, y - ny * 3.0) + at(x - nx * 5.0, y - ny * 5.0);
                let d = (inside - outside) * 0.5;
                net += d;
                total += d.abs();
            }
            let gain = if ch == 0 { 1.0 } else { 1.8 };
            let (net, total) = (net / N as f32 * gain, total / N as f32 * gain);
            if ch == 0 {
                steps[i] = net;
            }
            each[i] = each[i].max(net.abs() / (total + 1.2));
        }
    }
    let sum: f32 = steps.iter().map(|s| s.abs()).sum::<f32>().max(1.0);
    let min = each.iter().copied().fold(1.0, f32::min);
    let mean = each.iter().sum::<f32>() / 4.0;
    (0.5 * min + 0.5 * mean, steps.iter().sum::<f32>().abs() / sum)
}

/// Find the most convincing sheet in a small picture.
pub fn find(p: &Planes) -> Option<Found> {
    if p.w < 32 || p.h < 32 {
        return None;
    }
    let e = edges(p);
    let ls = lines(&e);
    let (w, h) = (e.w as f32, e.h as f32);
    let short = w.min(h);
    let mut pairs = Vec::new();
    for i in 0..ls.len() {
        for j in i + 1..ls.len() {
            if between(&ls[i], &ls[j]) > 0.5 {
                continue;
            }
            // Distance between the two lines near the middle of the picture.
            let mid = |l: &Line| l.rho - (w / 2.0 * l.c + h / 2.0 * l.s);
            let sign = if ls[i].c * ls[j].c + ls[i].s * ls[j].s < 0.0 { -1.0 } else { 1.0 };
            if (mid(&ls[i]) - sign * mid(&ls[j])).abs() > 0.12 * short {
                pairs.push((i, j));
            }
        }
    }
    let slack = 0.012 * short;
    let mut best: Option<(f32, Quad, f32)> = None;
    for (n, &(a, b)) in pairs.iter().enumerate() {
        for &(c, d) in &pairs[n + 1..] {
            if a == c || a == d || b == c || b == d {
                continue;
            }
            if between(&ls[a], &ls[c]) < 0.85 || between(&ls[b], &ls[d]) < 0.85 {
                continue;
            }
            let (Some(p1), Some(p2), Some(p3), Some(p4)) = (
                ls[a].meet(&ls[c]),
                ls[c].meet(&ls[b]),
                ls[b].meet(&ls[d]),
                ls[d].meet(&ls[a]),
            ) else {
                continue;
            };
            let q = Quad([p1, p2, p3, p4]);
            if q.0.iter().any(|p| {
                p.x < -slack || p.y < -slack || p.x > w - 1.0 + slack || p.y > h - 1.0 + slack
            }) {
                continue;
            }
            let area = q.area().abs() / (w * h);
            if area < 0.06 || !q.is_convex() {
                continue;
            }
            // Bigger sheets win over tables and photos printed inside them.
            let size = area.powf(0.42);
            if best.is_some_and(|(s, _, _)| s >= size * 1.1) {
                continue;
            }
            let mut sup = [0.0f32; 4];
            let mut ok = true;
            for i in 0..4 {
                sup[i] = support(&e, q.0[i], q.0[(i + 1) % 4]);
                if sup[i] < 0.38 {
                    ok = false;
                    break;
                }
            }
            let mean = sup.iter().sum::<f32>() / 4.0;
            if !ok || mean < 0.6 {
                continue;
            }
            let min = sup.iter().copied().fold(1.0, f32::min);
            let solid = 0.55 * mean + 0.45 * min;
            let (apart, same) = separation(p, &q);
            if apart < 0.35 {
                continue;
            }
            // A sheet's edge stops at the corner; a desk edge or ruled line carries on.
            let mut run_on = 0.0;
            for i in 0..4 {
                let (a, b) = (q.0[i], q.0[(i + 1) % 4]);
                let ext = |from: Pt, to: Pt| {
                    let l = from.dist(to);
                    let k = (0.1 * l).max(8.0) / l;
                    let s = Pt::new(to.x + (to.x - from.x) * k * 0.25, to.y + (to.y - from.y) * k * 0.25);
                    let f = Pt::new(to.x + (to.x - from.x) * k * 1.25, to.y + (to.y - from.y) * k * 1.25);
                    support(&e, s, f)
                };
                run_on += (ext(a, b) + ext(b, a)) / 8.0;
            }
            let score = size * solid.powi(3) * (0.15 + 0.85 * apart) * (0.8 + 0.3 * same) * (1.0 - 0.3 * run_on);
            if best.is_none_or(|(s, _, _)| score > s) {
                best = Some((score, q, solid * (0.4 + 0.6 * apart)));
            }
        }
    }
    best.map(|(score, q, conf)| Found {
        score,
        // Pixel centres to 0..1 coordinates.
        quad: Quad(q.0.map(|p| {
            Pt::new(
                ((p.x + 0.5) / w).clamp(0.0, 1.0),
                ((p.y + 0.5) / h).clamp(0.0, 1.0),
            )
        }))
        .ordered(),
        confidence: conf.min(1.0),
    })
}

/// Slide each side of a rough quad to the exact paper edge using a sharper picture.
pub fn refine(p: &Planes, rough: Quad) -> Quad {
    let (w, h) = (p.w as f32, p.h as f32);
    let q = rough.scaled(w, h);
    let long = w.max(h);
    let reach = (long * 0.012).max(4.0);
    let mut sides: Vec<Line> = Vec::with_capacity(4);
    for i in 0..4 {
        let (a, b) = (q.0[i], q.0[(i + 1) % 4]);
        let len = a.dist(b);
        if len < 16.0 {
            return rough;
        }
        let (nx, ny) = (-(b.y - a.y) / len, (b.x - a.x) / len);
        let base = Line { c: nx, s: ny, rho: a.x * nx + a.y * ny };
        const N: usize = 96;
        let steps = (reach * 2.0) as usize + 1;
        // Read a strip across the side, averaging a little along it to calm the noise.
        let profile = |t: f32, plane: &[f32]| -> Vec<f32> {
            (0..steps + 2)
                .map(|k| {
                    let o = k as f32 - 1.0 - reach;
                    (-2..=2)
                        .map(|j| {
                            let along = t * len + j as f32 * 1.5;
                            let x = a.x + (b.x - a.x) / len * along + nx * o - 0.5;
                            let y = a.y + (b.y - a.y) / len * along + ny * o - 0.5;
                            bilinear(plane, p.w, p.h, x, y)
                        })
                        .sum::<f32>()
                        / 5.0
                })
                .collect()
        };
        // First pass: which way does brightness step along this side as a whole?
        let mut grads: Vec<(f32, Vec<f32>)> = Vec::with_capacity(N);
        for k in 0..N {
            let t = 0.04 + 0.92 * k as f32 / (N - 1) as f32;
            let mut g = vec![0.0f32; steps];
            for (c, plane) in p.ch.iter().enumerate() {
                let v = profile(t, plane);
                let gain = if c == 0 { 1.0 } else { 1.8 };
                for (m, gm) in g.iter_mut().enumerate() {
                    let d = (v[m + 2] - v[m]) * 0.5 * gain;
                    if d.abs() > gm.abs() {
                        *gm = d;
                    }
                }
            }
            grads.push((t, g));
        }
        let mut sum = vec![0.0f32; steps];
        for (_, g) in &grads {
            for (s, v) in sum.iter_mut().zip(g) {
                *s += v.clamp(-12.0, 12.0);
            }
        }
        let sign = sum
            .iter()
            .fold(0.0f32, |m, &v| if v.abs() > m.abs() { v } else { m })
            .signum();
        let mut pts: Vec<(f32, f32, f32)> = Vec::new();
        for (t, g) in &grads {
            let (m, v) = g
                .iter()
                .enumerate()
                .map(|(m, v)| {
                    let off = (m as f32 - reach) / reach;
                    (m, v * sign * (1.0 - 0.35 * off * off))
                })
                .fold((0, 0.0), |a, b| if b.1 > a.1 { b } else { a });
            if v < 1.2 || m == 0 || m + 1 == steps {
                continue;
            }
            let (l, c, r) = (g[m - 1] * sign, g[m] * sign, g[m + 1] * sign);
            let den = l - 2.0 * c + r;
            let sub = if den < -1e-3 { (0.5 * (l - r) / den).clamp(-0.5, 0.5) } else { 0.0 };
            pts.push((*t * len, m as f32 - reach + sub, v.min(20.0).sqrt()));
        }
        if pts.len() < N / 4 {
            sides.push(base);
            continue;
        }
        // Robust straight-line fit: offset = u + v * along, re-weighted to ignore outliers.
        let mut start: (f32, f32, usize) = (0.0, 0.0, 0);
        for i in (0..pts.len()).step_by(3) {
            for j in (i + pts.len() / 4..pts.len()).step_by(5) {
                let v = (pts[j].1 - pts[i].1) / (pts[j].0 - pts[i].0);
                let u = pts[i].1 - v * pts[i].0;
                let n = pts.iter().filter(|p| (p.1 - u - v * p.0).abs() < 1.5).count();
                if n > start.2 {
                    start = (u, v, n);
                }
            }
        }
        let (mut u, mut v) = (start.0, start.1);
        for _ in 0..4 {
            let (mut sw, mut sx, mut sy, mut sxx, mut sxy) = (0.0, 0.0, 0.0, 0.0, 0.0);
            for p in &pts {
                let r = (p.1 - u - v * p.0) / 1.5;
                let k = p.2 / (1.0 + r * r).powi(2);
                sw += k;
                sx += k * p.0;
                sy += k * p.1;
                sxx += k * p.0 * p.0;
                sxy += k * p.0 * p.1;
            }
            let d = sw * sxx - sx * sx;
            if d.abs() < 1e-6 {
                break;
            }
            v = (sw * sxy - sx * sy) / d;
            u = (sy - v * sx) / sw;
        }
        let dirx = (b.x - a.x) / len;
        let diry = (b.y - a.y) / len;
        let (p0, p1) = (
            Pt::new(a.x + nx * u, a.y + ny * u),
            Pt::new(
                a.x + dirx * len + nx * (u + v * len),
                a.y + diry * len + ny * (u + v * len),
            ),
        );
        let l = p0.dist(p1).max(1e-3);
        let (c, s) = (-(p1.y - p0.y) / l, (p1.x - p0.x) / l);
        sides.push(Line { c, s, rho: p0.x * c + p0.y * s });
    }
    let mut out = [Pt::default(); 4];
    for i in 0..4 {
        match sides[(i + 3) % 4].meet(&sides[i]) {
            Some(c) => out[i] = Pt::new((c.x / w).clamp(0.0, 1.0), (c.y / h).clamp(0.0, 1.0)),
            None => return rough,
        }
    }
    let out = Quad(out);
    if out.is_convex() && out.max_corner_move(rough) < 0.05 {
        out
    } else {
        rough
    }
}

/// Full search on a still photo.
pub fn find_in_photo(img: &Rgb, hint: Option<Quad>) -> Option<Found> {
    // Weave, grain and print show up differently at each size; the real sheet wins at most of them.
    let base = img.shrunk(1000);
    let mut found = [240, 300, 384]
        .par_iter()
        .filter_map(|&side| find(&Planes::from_rgb(&base, side)))
        .max_by(|a, b| a.score.total_cmp(&b.score));
    // The live view saw this sheet a moment ago. Trust it when the still search disagrees badly.
    if let Some(h) = hint {
        match found {
            Some(f) if f.quad.area().abs() > 0.8 * h.area().abs() => {}
            _ => found = Some(Found { quad: h, confidence: 0.6, score: 0.0 }),
        }
    }
    let f = found?;
    let mid = Planes::from_rgb(&base, 1000);
    let q = refine(&mid, f.quad);
    let fine = Planes::from_rgb(img, 2400);
    Some(Found { quad: refine(&fine, q), ..f })
}

/// How usable the light and focus are inside the sheet.
#[derive(Clone, Copy, Debug, Default)]
pub struct Quality {
    /// Brightness of the paper itself, 0..255.
    pub paper: f32,
    /// Share of the sheet that is blown out to pure white.
    pub glare: f32,
    /// Edge energy at full frame resolution. Higher is sharper; only comparable between frames.
    pub sharpness: f32,
}

/// `quad` must be in the frame's own (unrotated) 0..1 coordinates.
pub fn quality(f: &Yuv, quad: Quad) -> Quality {
    let q = quad.inset(0.12).scaled(f.w as f32, f.h as f32);
    let mut hist = [0u32; 256];
    let (mut lap, mut n) = (0.0f64, 0u32);
    for j in 0..120 {
        for i in 0..120 {
            let (u, v) = (i as f32 / 119.0, j as f32 / 119.0);
            let lerp = |a: Pt, b: Pt, t: f32| Pt::new(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t);
            let p = lerp(lerp(q.0[0], q.0[1], u), lerp(q.0[3], q.0[2], u), v);
            let x = (p.x as usize).clamp(1, f.w - 2);
            let y = (p.y as usize).clamp(1, f.h - 2);
            let at = |x: usize, y: usize| f.y[y * f.y_stride + x] as i32;
            let c = at(x, y);
            hist[c as usize] += 1;
            let l = 4 * c - at(x - 1, y) - at(x + 1, y) - at(x, y - 1) - at(x, y + 1);
            lap += (l * l) as f64;
            n += 1;
        }
    }
    let mut acc = 0;
    let mut paper = 0;
    for (v, c) in hist.iter().enumerate() {
        acc += c;
        if acc * 10 >= n * 8 {
            paper = v;
            break;
        }
    }
    let blown: u32 = hist[253..].iter().sum();
    Quality {
        paper: paper as f32,
        glare: blown as f32 / n as f32,
        sharpness: (lap / n as f64).sqrt() as f32,
    }
}

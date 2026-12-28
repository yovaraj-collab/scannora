//! Decides when a hands-free capture should fire, and waits for the next sheet afterwards.

use crate::detect::Planes;
use crate::geom::{Homography, Pt, Quad};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum State {
    /// No sheet in view.
    Searching = 0,
    /// Sheet seen, waiting for it to stop moving.
    Settling = 1,
    /// Fire now.
    Capture = 2,
    /// This sheet is done. Waiting for the next one.
    NextPage = 3,
    /// The sheet is steady but the phone is tilted.
    Level = 4,
}

const SIG_W: usize = 36;
const SIG_H: usize = 48;
/// Steady time before a capture, in milliseconds.
const HOLD: f32 = 650.0;
/// Extra patience when the phone isn't level.
const TILTED_HOLD: f32 = 2200.0;

#[derive(Default)]
pub struct Tracker {
    smooth: Option<Quad>,
    misses: u32,
    steady_since: Option<i64>,
    last_frame: Vec<f32>,
    done: Option<Vec<f32>>,
    /// Something moved through the view, or the sheet left, since the last capture.
    disturbed: bool,
    lost_frames: u32,
    pub progress: f32,
}

/// Coarse picture of the sheet with large-scale shading removed.
fn signature(p: &Planes, q: Quad) -> Vec<f32> {
    let px = q.inset(0.04).scaled(p.w as f32, p.h as f32);
    let to = Quad([
        Pt::new(0., 0.),
        Pt::new(SIG_W as f32, 0.),
        Pt::new(SIG_W as f32, SIG_H as f32),
        Pt::new(0., SIG_H as f32),
    ]);
    let Some(h) = Homography::between(to, px) else {
        return vec![0.0; SIG_W * SIG_H];
    };
    let mut raw = vec![0.0f32; SIG_W * SIG_H];
    for y in 0..SIG_H {
        for x in 0..SIG_W {
            let mut s = 0.0;
            for (dx, dy) in [(0.25, 0.25), (0.75, 0.25), (0.25, 0.75), (0.75, 0.75)] {
                let (u, v) = h.map(x as f64 + dx, y as f64 + dy);
                s += p.luma(u as f32 - 0.5, v as f32 - 0.5);
            }
            raw[y * SIG_W + x] = s / 4.0;
        }
    }
    let boxed = |d: &[f32], r: isize| -> Vec<f32> {
        let mut o = vec![0.0; d.len()];
        for y in 0..SIG_H as isize {
            for x in 0..SIG_W as isize {
                let (mut s, mut n) = (0.0, 0.0);
                for yy in (y - r).max(0)..=(y + r).min(SIG_H as isize - 1) {
                    for xx in (x - r).max(0)..=(x + r).min(SIG_W as isize - 1) {
                        s += d[yy as usize * SIG_W + xx as usize];
                        n += 1.0;
                    }
                }
                o[y as usize * SIG_W + x as usize] = s / n;
            }
        }
        o
    };
    let near = boxed(&raw, 1);
    let far = boxed(&raw, 7);
    near.iter().zip(&far).map(|(a, b)| a - b).collect()
}

/// 1 means the same page, 0 means unrelated. Two blank sheets count as the same.
fn likeness(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len() as f32;
    let (ma, mb) = (a.iter().sum::<f32>() / n, b.iter().sum::<f32>() / n);
    let (mut ab, mut aa, mut bb) = (0.0, 0.0, 0.0);
    for (x, y) in a.iter().zip(b) {
        ab += (x - ma) * (y - mb);
        aa += (x - ma).powi(2);
        bb += (y - mb).powi(2);
    }
    let floor = 1.2 * n;
    if aa < floor && bb < floor {
        return 1.0;
    }
    ab / (aa.max(floor) * bb.max(floor)).sqrt()
}

fn motion(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    a.iter().zip(b).map(|(x, y)| (x - y).abs()).sum::<f32>() / a.len() as f32
}

impl Tracker {
    pub fn reset(&mut self) {
        *self = Tracker::default();
    }

    /// The sheet on the desk has just been captured (by hand or automatically).
    pub fn captured(&mut self, p: Option<&Planes>) {
        if let (Some(p), Some(q)) = (p, self.smooth) {
            self.done = Some(signature(p, q));
        }
        self.disturbed = false;
        self.lost_frames = 0;
        self.steady_since = None;
        self.progress = 0.0;
    }

    pub fn quad(&self) -> Option<Quad> {
        self.smooth
    }

    pub fn step(&mut self, p: &Planes, found: Option<Quad>, level: bool, auto: bool, now: i64) -> State {
        let small: Vec<f32> = p.ch[0].iter().step_by(11).copied().collect();
        let moved = motion(&small, &self.last_frame);
        self.last_frame = small;
        // A hand reaching in changes a lot of the picture at once.
        if moved > 9.0 {
            self.disturbed = true;
        }

        let Some(q) = found else {
            self.misses += 1;
            self.lost_frames += 1;
            if self.misses > 3 {
                self.smooth = None;
                self.disturbed = true;
            }
            self.steady_since = None;
            self.progress = 0.0;
            return if self.done.is_some() && !self.disturbed {
                State::NextPage
            } else {
                State::Searching
            };
        };
        self.misses = 0;
        let jump = self.smooth.map_or(1.0, |s| s.max_corner_move(q));
        self.smooth = Some(match self.smooth {
            Some(s) if jump < 0.05 => {
                // Heavy smoothing when still, light when moving, so the outline never lags.
                let k = (0.25 + jump * 25.0).min(1.0);
                let mut o = s;
                for i in 0..4 {
                    o.0[i].x += (q.0[i].x - s.0[i].x) * k;
                    o.0[i].y += (q.0[i].y - s.0[i].y) * k;
                }
                o
            }
            _ => q,
        });
        if jump > 0.018 || moved > 6.0 {
            self.steady_since = None;
        } else if self.steady_since.is_none() {
            self.steady_since = Some(now);
        }
        let held = self.steady_since.map_or(0.0, |t| (now - t) as f32);

        if let Some(done) = &self.done {
            if held < 250.0 {
                self.progress = 0.0;
                return if self.disturbed { State::Settling } else { State::NextPage };
            }
            let like = likeness(done, &signature(p, self.smooth.unwrap()));
            // Without any sign of a page swap, only a clearly different page counts as new.
            let limit = if self.disturbed { 0.8 } else { 0.72 };
            if like > limit {
                self.progress = 0.0;
                return State::NextPage;
            }
        }
        if !auto {
            self.progress = 0.0;
            return State::Settling;
        }
        let need = if level { HOLD } else { TILTED_HOLD };
        self.progress = (held / need).min(1.0);
        if held >= need {
            State::Capture
        } else if !level && held > 300.0 {
            State::Level
        } else {
            State::Settling
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn desk(page: Option<u32>) -> Planes {
        let (w, h) = (240usize, 320usize);
        let mut y = vec![70.0f32; w * h];
        if let Some(seed) = page {
            let mut r = seed.wrapping_mul(2654435761).max(1);
            for yy in 40..280 {
                for xx in 35..205 {
                    y[yy * w + xx] = 225.0;
                }
            }
            for line in 0..24 {
                r ^= r << 13;
                r ^= r >> 17;
                r ^= r << 5;
                let len = 30 + (r % 110) as usize;
                let start = 50 + (r >> 8) as usize % 20;
                for yy in 0..4 {
                    for xx in start..(start + len).min(195) {
                        y[(52 + line * 9 + yy) * w + xx] = 120.0;
                    }
                }
            }
        }
        Planes { w, h, ch: [y, vec![128.0; w * h], vec![128.0; w * h]] }
    }

    fn run(t: &mut Tracker, p: &Planes, now: &mut i64, frames: usize) -> usize {
        let mut shots = 0;
        for _ in 0..frames {
            *now += 60;
            let q = crate::detect::find(p).map(|f| f.quad);
            if t.step(p, q, true, true, *now) == State::Capture {
                shots += 1;
                t.captured(Some(p));
            }
        }
        shots
    }

    #[test]
    fn one_shot_per_page() {
        let (mut t, mut now) = (Tracker::default(), 0);
        assert_eq!(run(&mut t, &desk(None), &mut now, 10), 0);
        assert_eq!(run(&mut t, &desk(Some(1)), &mut now, 60), 1, "first page");
        // Page two dropped straight on top.
        assert_eq!(run(&mut t, &desk(Some(2)), &mut now, 60), 1, "second page");
        // Lifted off, then the same page put back.
        assert_eq!(run(&mut t, &desk(None), &mut now, 10), 0);
        assert_eq!(run(&mut t, &desk(Some(2)), &mut now, 60), 0, "same page again");
        assert_eq!(run(&mut t, &desk(Some(3)), &mut now, 60), 1, "third page");
    }

    #[test]
    fn different_pages_look_different() {
        let sig = |n| {
            let p = desk(Some(n));
            signature(&p, crate::detect::find(&p).unwrap().quad)
        };
        let base = sig(1);
        assert!(likeness(&base, &sig(1)) > 0.99);
        for n in 2..12 {
            let l = likeness(&base, &sig(n));
            println!("{n}: {l}");
            assert!(l < 0.72);
        }
    }

    #[test]
    fn same_page_survives_a_wobble() {
        let p = desk(Some(4));
        let q = crate::detect::find(&p).unwrap().quad;
        let mut o = q;
        for (i, c) in o.0.iter_mut().enumerate() {
            c.x += [0.008, -0.006, 0.007, -0.008][i];
            c.y += [-0.007, 0.008, 0.006, 0.007][i];
        }
        let l = likeness(&signature(&p, q), &signature(&p, o));
        println!("wobble {l}");
        assert!(l > 0.85);
    }

    #[test]
    fn manual_mode_never_fires() {
        let (mut t, p) = (Tracker::default(), desk(Some(1)));
        for i in 0..60 {
            let q = crate::detect::find(&p).map(|f| f.quad);
            assert_ne!(t.step(&p, q, true, false, i * 60), State::Capture);
        }
    }
}

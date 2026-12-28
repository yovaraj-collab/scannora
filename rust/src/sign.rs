//! Lifts a signature off a photo of paper, leaving clear ink that can go on any page.

/// Average colour of the paper around each tile, from its brightest fifth.
fn paper_tiles(px: &[u32], w: usize, h: usize, t: usize) -> (Vec<[f32; 3]>, usize, usize) {
    let (tw, th) = (w.div_ceil(t), h.div_ceil(t));
    let mut tiles = Vec::with_capacity(tw * th);
    for ty in 0..th {
        for tx in 0..tw {
            let mut sum = vec![[0u32; 4]; 256];
            let mut n = 0;
            for y in ty * t..((ty + 1) * t).min(h) {
                for &p in &px[y * w + tx * t..y * w + ((tx + 1) * t).min(w)] {
                    let c = split(p);
                    let l = ((c[0] * 77.0 + c[1] * 150.0 + c[2] * 29.0) / 256.0) as usize;
                    let s = &mut sum[l.min(255)];
                    (0..3).for_each(|i| s[i] += c[i] as u32);
                    s[3] += 1;
                    n += 1;
                }
            }
            let mut acc = [0u32; 4];
            for s in sum.iter().rev() {
                (0..4).for_each(|i| acc[i] += s[i]);
                if acc[3] * 5 >= n {
                    break;
                }
            }
            tiles.push([0, 1, 2].map(|i| (acc[i] as f32 / acc[3].max(1) as f32).max(8.0)));
        }
    }
    // A thick stroke can fill a tile, so take the lightest neighbour.
    let light = |c: &[f32; 3]| c.iter().sum::<f32>();
    let wide = (0..tw * th)
        .map(|i| {
            let (x, y) = (i % tw, i / tw);
            let mut best = tiles[i];
            for v in y.saturating_sub(1)..(y + 2).min(th) {
                for u in x.saturating_sub(1)..(x + 2).min(tw) {
                    if light(&tiles[v * tw + u]) > light(&best) {
                        best = tiles[v * tw + u];
                    }
                }
            }
            best
        })
        .collect();
    (wide, tw, th)
}

fn split(p: u32) -> [f32; 3] {
    [(p >> 16) & 255, (p >> 8) & 255, p & 255].map(|v| v as f32)
}

/// Mean ink strength above the best split between paper and ink (Otsu's method).
fn ink_level(dark: &[f32]) -> f32 {
    let mut hist = [0u64; 256];
    dark.iter().for_each(|d| hist[(d * 255.0) as usize] += 1);
    let total = dark.len() as f64;
    let all: f64 = hist.iter().enumerate().map(|(i, &n)| i as f64 * n as f64).sum();
    let (mut n0, mut s0, mut best, mut level) = (0.0, 0.0, -1.0, 0.0);
    for (i, &n) in hist.iter().enumerate().take(255) {
        n0 += n as f64;
        s0 += i as f64 * n as f64;
        let n1 = total - n0;
        if n0 < 1.0 || n1 < 1.0 {
            continue;
        }
        let (m0, m1) = (s0 / n0, (all - s0) / n1);
        let score = n0 * n1 * (m1 - m0) * (m1 - m0);
        if score > best {
            (best, level) = (score, m1 / 255.0);
        }
    }
    level as f32
}

/// Make everything but the ink see-through. Pixels are ARGB. Returns the box around the ink
/// (left, top, right, bottom), or nothing when there is no writing.
pub fn ink_only(px: &mut [u32], w: usize, h: usize) -> Option<[usize; 4]> {
    if w < 16 || h < 16 || px.len() != w * h {
        return None;
    }
    let t = (w.max(h) / 24).max(8);
    let (tiles, tw, th) = paper_tiles(px, w, h, t);
    let paper = |x: usize, y: usize| {
        let at = |v: usize, n: usize| {
            let f = ((v as f32 + 0.5) / t as f32 - 0.5).clamp(0.0, (n - 1) as f32);
            (f as usize, (f as usize + 1).min(n - 1), f.fract())
        };
        let ((x0, x1, fx), (y0, y1, fy)) = (at(x, tw), at(y, th));
        [0, 1, 2].map(|c| {
            let row = |v: usize| tiles[v * tw + x0][c] * (1.0 - fx) + tiles[v * tw + x1][c] * fx;
            row(y0) * (1.0 - fy) + row(y1) * fy
        })
    };
    // Colour as a share of the paper behind it: shadows and lamp colour cancel out.
    let share = |i: usize, p: u32| {
        let (c, b) = (split(p), paper(i % w, i / w));
        [0, 1, 2].map(|k| (c[k] / b[k]).min(1.0))
    };
    let dark: Vec<f32> = px
        .iter()
        .enumerate()
        .map(|(i, &p)| 1.0 - share(i, p).into_iter().fold(1.0, f32::min))
        .collect();
    let level = ink_level(&dark);
    if level < 0.15 {
        return None;
    }
    let lo = (level * 0.25).max(0.08);
    let mut alpha: Vec<f32> = dark.iter().map(|d| ((d - lo) / (level * 0.8 - lo).max(0.05)).clamp(0.0, 1.0)).collect();
    let area = keep_strokes(&mut alpha, w, h)?;

    let (mut ink, mut n) = ([0.0f32; 3], 0.0f32);
    for (i, _) in alpha.iter().enumerate().filter(|(_, &a)| a >= 0.95) {
        let s = share(i, px[i]);
        (0..3).for_each(|k| ink[k] += s[k]);
        n += 1.0;
    }
    let ink = ink.map(|v| v / n.max(1.0));
    for i in 0..px.len() {
        let a = alpha[i];
        if a <= 0.0 {
            px[i] = 0;
            continue;
        }
        // Faint edges are mostly paper, so they take the average ink colour instead of their own.
        let s = share(i, px[i]);
        let own = ((a - 0.5) * 2.0).clamp(0.0, 1.0);
        let c = [0, 1, 2].map(|k| {
            let pure = ((s[k] - (1.0 - a)) / a).clamp(0.0, 1.0);
            ((pure * own + ink[k] * (1.0 - own)) * 255.0 + 0.5) as u32
        });
        px[i] = ((a * 255.0 + 0.5) as u32) << 24 | c[0] << 16 | c[1] << 8 | c[2];
    }
    Some(area)
}

/// Drop dust, ruled lines, and the desk showing past the paper's edge. Returns the box around what is left.
fn keep_strokes(alpha: &mut [f32], w: usize, h: usize) -> Option<[usize; 4]> {
    let dust = (w * h / 80_000).max(3);
    let mut seen = vec![false; w * h];
    let mut area = [w, h, 0, 0];
    let (mut todo, mut part) = (Vec::new(), Vec::new());
    for start in 0..w * h {
        if seen[start] || alpha[start] <= 0.0 {
            continue;
        }
        seen[start] = true;
        todo.push(start);
        part.clear();
        let (mut rim, mut solid, mut b) = (0usize, 0usize, [w, h, 0, 0]);
        while let Some(i) = todo.pop() {
            part.push(i);
            solid += (alpha[i] > 0.6) as usize;
            let (x, y) = (i % w, i / w);
            b = [b[0].min(x), b[1].min(y), b[2].max(x + 1), b[3].max(y + 1)];
            rim += (x == 0 || y == 0 || x == w - 1 || y == h - 1) as usize;
            for v in y.saturating_sub(1)..(y + 2).min(h) {
                for u in x.saturating_sub(1)..(x + 2).min(w) {
                    let j = v * w + u;
                    if alpha[j] > 0.0 && !seen[j] {
                        seen[j] = true;
                        todo.push(j);
                    }
                }
            }
        }
        // A stroke may run off the picture, but only what lies behind the paper follows its rim.
        let desk = rim > (w + h) / 50;
        // Ruled lines and creases are faint all through, while pen strokes have a solid core.
        let faint = solid * 4 < part.len();
        if part.len() < dust || faint || desk {
            part.iter().for_each(|&i| alpha[i] = 0.0);
        } else {
            area = [area[0].min(b[0]), area[1].min(b[1]), area[2].max(b[2]), area[3].max(b[3])];
        }
    }
    (area[2] > area[0]).then_some(area)
}

#[cfg(test)]
mod tests {
    use super::*;

    const W: usize = 400;
    const H: usize = 200;

    /// Yellowish paper in uneven light, with desk down the right side.
    fn photo(ink: bool) -> Vec<u32> {
        (0..W * H)
            .map(|i| {
                let (x, y) = (i % W, i / W);
                let light = 0.55 + 0.4 * x as f32 / W as f32;
                let grain = ((i * 7919) % 7) as f32 - 3.0;
                let wave = 100.0 + 40.0 * (x as f32 / 25.0).sin();
                let c = if x > 370 {
                    [90.0, 60.0, 40.0]
                } else if ink && (60..300).contains(&x) && (y as f32 - wave).abs() < 4.0 {
                    [30.0, 40.0, 150.0]
                } else if y == 180 {
                    [190.0, 205.0, 215.0]
                } else {
                    [250.0, 244.0, 225.0]
                };
                let c = c.map(|v| (v * light + grain).clamp(0.0, 255.0) as u32);
                255 << 24 | c[0] << 16 | c[1] << 8 | c[2]
            })
            .collect()
    }

    #[test]
    fn ink_stays_and_paper_and_desk_go() {
        let mut px = photo(true);
        let b = ink_only(&mut px, W, H).expect("ink");
        assert!((56..=62).contains(&b[0]) && (298..=304).contains(&b[2]), "{b:?}");
        let alpha = |x: usize, y: usize| px[y * W + x] >> 24;
        assert_eq!(alpha(20, 20), 0);
        assert_eq!(alpha(340, 100), 0);
        assert_eq!(alpha(390, 100), 0);
        assert_eq!(alpha(200, 180), 0);
        for x in [80, 180, 280] {
            let p = px[(100.0 + 40.0 * (x as f32 / 25.0).sin()) as usize * W + x];
            let [r, _, b] = split(p);
            assert!(p >> 24 > 230 && b > r + 60.0, "{p:08x}");
        }
    }

    #[test]
    fn blank_paper_has_no_signature() {
        let mut px = photo(false);
        assert_eq!(ink_only(&mut px, W, H), None);
    }
}

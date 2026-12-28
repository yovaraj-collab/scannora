//! Points, quads and homographies.

#[derive(Clone, Copy, Debug, PartialEq, Default)]
pub struct Pt {
    pub x: f32,
    pub y: f32,
}

impl Pt {
    pub fn new(x: f32, y: f32) -> Self {
        Pt { x, y }
    }
    pub fn dist(self, o: Pt) -> f32 {
        (self.x - o.x).hypot(self.y - o.y)
    }
}

/// Corners in order: top-left, top-right, bottom-right, bottom-left.
#[derive(Clone, Copy, Debug, PartialEq, Default)]
pub struct Quad(pub [Pt; 4]);

impl Quad {
    pub fn from_slice(v: &[f32]) -> Option<Quad> {
        if v.len() < 8 || v[..8].iter().any(|x| !x.is_finite()) {
            return None;
        }
        Some(Quad([
            Pt::new(v[0], v[1]),
            Pt::new(v[2], v[3]),
            Pt::new(v[4], v[5]),
            Pt::new(v[6], v[7]),
        ]))
    }

    pub fn to_array(self) -> [f32; 8] {
        let q = self.0;
        [
            q[0].x, q[0].y, q[1].x, q[1].y, q[2].x, q[2].y, q[3].x, q[3].y,
        ]
    }

    pub fn full() -> Quad {
        Quad([
            Pt::new(0., 0.),
            Pt::new(1., 0.),
            Pt::new(1., 1.),
            Pt::new(0., 1.),
        ])
    }

    pub fn scaled(self, sx: f32, sy: f32) -> Quad {
        Quad(self.0.map(|p| Pt::new(p.x * sx, p.y * sy)))
    }

    /// Signed area; positive when the corners run clockwise on screen.
    pub fn area(self) -> f32 {
        let q = self.0;
        let mut a = 0.0;
        for i in 0..4 {
            let (p, n) = (q[i], q[(i + 1) % 4]);
            a += p.x * n.y - n.x * p.y;
        }
        a * 0.5
    }

    pub fn is_convex(self) -> bool {
        let q = self.0;
        let mut sign = 0.0f32;
        for i in 0..4 {
            let (a, b, c) = (q[i], q[(i + 1) % 4], q[(i + 2) % 4]);
            let cr = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x);
            if cr.abs() < 1e-9 || (sign != 0.0 && cr.signum() != sign) {
                return false;
            }
            sign = cr.signum();
        }
        true
    }

    /// Re-order any four corners so they start at the top-left and run clockwise.
    pub fn ordered(self) -> Quad {
        let mut p = self.0;
        let cx = p.iter().map(|q| q.x).sum::<f32>() / 4.0;
        let cy = p.iter().map(|q| q.y).sum::<f32>() / 4.0;
        p.sort_by(|a, b| {
            (a.y - cy)
                .atan2(a.x - cx)
                .total_cmp(&(b.y - cy).atan2(b.x - cx))
        });
        let first = (0..4)
            .min_by(|&a, &b| (p[a].x + p[a].y).total_cmp(&(p[b].x + p[b].y)))
            .unwrap();
        p.rotate_left(first);
        Quad(p)
    }

    pub fn max_corner_move(self, o: Quad) -> f32 {
        (0..4).map(|i| self.0[i].dist(o.0[i])).fold(0.0, f32::max)
    }

    /// Whether a quad in pixels could be a card or passport page, allowing for a tilted camera.
    pub fn is_card_shaped(self) -> bool {
        let q = self.0;
        let (w, h) = (q[0].dist(q[1]) + q[3].dist(q[2]), q[1].dist(q[2]) + q[0].dist(q[3]));
        (1.2..2.1).contains(&(w.max(h) / w.min(h).max(1e-6)))
    }

    /// Pull each corner towards the centre by a fraction, to drop the sliver of desk at the edge.
    pub fn inset(self, f: f32) -> Quad {
        let cx = self.0.iter().map(|q| q.x).sum::<f32>() / 4.0;
        let cy = self.0.iter().map(|q| q.y).sum::<f32>() / 4.0;
        Quad(
            self.0
                .map(|p| Pt::new(p.x + (cx - p.x) * f, p.y + (cy - p.y) * f)),
        )
    }
}

/// Row-major 3x3 projective transform.
#[derive(Clone, Copy, Debug)]
pub struct Homography(pub [f64; 9]);

impl Homography {
    /// The transform that takes each `from` corner to the matching `to` corner.
    pub fn between(from: Quad, to: Quad) -> Option<Homography> {
        let mut m = [[0.0f64; 9]; 8];
        for i in 0..4 {
            let (x, y) = (from.0[i].x as f64, from.0[i].y as f64);
            let (u, v) = (to.0[i].x as f64, to.0[i].y as f64);
            m[i * 2] = [x, y, 1., 0., 0., 0., -u * x, -u * y, u];
            m[i * 2 + 1] = [0., 0., 0., x, y, 1., -v * x, -v * y, v];
        }
        for c in 0..8 {
            let p = (c..8).max_by(|&a, &b| m[a][c].abs().total_cmp(&m[b][c].abs()))?;
            if m[p][c].abs() < 1e-12 {
                return None;
            }
            m.swap(c, p);
            for r in 0..8 {
                if r != c {
                    let f = m[r][c] / m[c][c];
                    for k in c..9 {
                        m[r][k] -= f * m[c][k];
                    }
                }
            }
        }
        let mut h = [1.0f64; 9];
        for i in 0..8 {
            h[i] = m[i][8] / m[i][i];
        }
        h.iter().all(|v| v.is_finite()).then_some(Homography(h))
    }

    #[inline]
    pub fn map(&self, x: f64, y: f64) -> (f64, f64) {
        let h = &self.0;
        let w = h[6] * x + h[7] * y + h[8];
        (
            (h[0] * x + h[1] * y + h[2]) / w,
            (h[3] * x + h[4] * y + h[5]) / w,
        )
    }
}

/// True width/height ratio of a flat rectangle seen in perspective (Zhang & He, 2006).
/// `quad` is in pixels, `w`/`h` are the photo's size; the lens axis is taken as the photo's centre.
pub fn true_aspect(quad: Quad, w: f32, h: f32) -> f32 {
    let q = quad.0;
    let simple = (q[0].dist(q[1]) + q[3].dist(q[2])) / (q[0].dist(q[3]) + q[1].dist(q[2])).max(1e-3);
    let (u0, v0) = (w as f64 / 2.0, h as f64 / 2.0);
    let v = |p: Pt| [p.x as f64 - u0, p.y as f64 - v0, 1.0];
    let (m1, m2, m4, m3) = (v(q[0]), v(q[1]), v(q[2]), v(q[3])); // tl, tr, br, bl
    let cross = |a: [f64; 3], b: [f64; 3]| {
        [
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        ]
    };
    let dot = |a: [f64; 3], b: [f64; 3]| a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    let k2 = dot(cross(m1, m4), m3) / dot(cross(m2, m4), m3);
    let k3 = dot(cross(m1, m4), m2) / dot(cross(m3, m4), m2);
    let n2 = [k2 * m2[0] - m1[0], k2 * m2[1] - m1[1], k2 * m2[2] - m1[2]];
    let n3 = [k3 * m3[0] - m1[0], k3 * m3[1] - m1[1], k3 * m3[2] - m1[2]];
    // Too close to a straight-on view: the side lengths already give the ratio.
    if n2[2].abs() < 2e-2 || n3[2].abs() < 2e-2 {
        return simple;
    }
    let f2 = -(n2[0] * n3[0] + n2[1] * n3[1]) / (n2[2] * n3[2]);
    let diag2 = (w * w + h * h) as f64;
    // Phone cameras sit at roughly 0.5 to 2 diagonals of focal length.
    if !f2.is_finite() || f2 < 0.2 * diag2 || f2 > 6.0 * diag2 {
        return simple;
    }
    let len = |n: [f64; 3]| ((n[0] * n[0] + n[1] * n[1]) / f2 + n[2] * n[2]).sqrt();
    let r = (len(n2) / len(n3)) as f32;
    if r.is_finite() && (r / simple).max(simple / r) < 1.6 {
        r
    } else {
        simple
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_card_shapes_pass_as_cards() {
        let shape = |w: f32, h: f32| Quad::full().scaled(w, h).is_card_shaped();
        assert!(shape(85.6, 53.98) && shape(53.98, 85.6) && shape(125.0, 88.0));
        assert!(!shape(100.0, 300.0) && !shape(100.0, 105.0) && !shape(100.0, 0.0));
    }

    #[test]
    fn homography_maps_corners() {
        let a = Quad::full();
        let b = Quad([
            Pt::new(10., 12.),
            Pt::new(90., 20.),
            Pt::new(95., 130.),
            Pt::new(5., 120.),
        ]);
        let h = Homography::between(a, b).unwrap();
        for i in 0..4 {
            let (x, y) = h.map(a.0[i].x as f64, a.0[i].y as f64);
            assert!((x - b.0[i].x as f64).abs() < 1e-3 && (y - b.0[i].y as f64).abs() < 1e-3);
        }
    }

    #[test]
    fn orders_corners() {
        let q = Quad([
            Pt::new(9., 10.),
            Pt::new(1., 1.),
            Pt::new(0., 9.),
            Pt::new(10., 0.),
        ])
        .ordered();
        assert_eq!(q.0[0], Pt::new(1., 1.));
        assert_eq!(q.0[1], Pt::new(10., 0.));
        assert_eq!(q.0[3], Pt::new(0., 9.));
        assert!(q.is_convex() && q.area() > 0.0);
    }

    /// Project a real A4 sheet through a pinhole camera and recover its ratio.
    #[test]
    fn recovers_a4_ratio_from_a_tilted_view() {
        let (w, h, f) = (3000.0f32, 4000.0f32, 3200.0f32);
        let (sx, sy) = (105.0f32, 148.5f32);
        let (tx, ty) = (0.45f32, 0.3f32);
        let project = |x: f32, y: f32| {
            let (y1, z1) = (y * tx.cos(), y * tx.sin());
            let (x2, z2) = (x * ty.cos() + z1 * ty.sin(), -x * ty.sin() + z1 * ty.cos());
            let z = z2 + 420.0;
            Pt::new(f * x2 / z + w / 2.0, f * y1 / z + h / 2.0)
        };
        let q = Quad([
            project(-sx, -sy),
            project(sx, -sy),
            project(sx, sy),
            project(-sx, sy),
        ]);
        let r = true_aspect(q, w, h);
        assert!((r - 210.0 / 297.0).abs() < 0.01, "{r}");
    }
}

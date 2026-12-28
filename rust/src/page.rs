//! From a camera photo to a finished page.

use crate::enhance::{apply, Filter, Look};
use crate::geom::Quad;
use crate::image::Rgb;
use crate::{warp, Result};
use serde::Deserialize;
use std::path::Path;

#[derive(Deserialize, Debug, Clone)]
#[serde(default)]
pub struct Recipe {
    /// Crop corners, 0..1, clockwise from the top left of the upright photo.
    pub quad: Option<Vec<f32>>,
    /// Quarter turns clockwise, applied after the crop.
    pub rotation: u8,
    pub filter: Filter,
    pub brightness: f32,
    pub contrast: f32,
    pub sharpness: f32,
    /// Paper size in millimetres. Zero keeps the sheet's own shape.
    pub paper_w: f32,
    pub paper_h: f32,
    pub max_side: usize,
    pub quality: u8,
    pub png: bool,
    /// Sides of an ID card. When given, they are laid out on one sheet instead of the photo.
    pub cards: Vec<Card>,
}

/// One side of an ID card, in its own photo.
#[derive(Deserialize, Debug, Clone, Default)]
#[serde(default)]
pub struct Card {
    pub src: String,
    pub quad: Option<Vec<f32>>,
    pub turn: u8,
}

impl Default for Recipe {
    fn default() -> Self {
        Recipe {
            quad: None,
            rotation: 0,
            filter: Filter::Color,
            brightness: 0.0,
            contrast: 0.0,
            sharpness: 0.0,
            paper_w: 210.0,
            paper_h: 297.0,
            max_side: 3508,
            quality: 92,
            png: false,
            cards: Vec::new(),
        }
    }
}

/// Bank and ID cards (ISO 7810 ID-1), in millimetres.
const CARD: (f32, f32) = (53.98, 85.6);
const CARD_CORNER: f32 = 3.18;
/// Space between the two sides on the sheet.
const CARD_GAP: f32 = 24.0;

fn quad_of(v: &Option<Vec<f32>>) -> Result<Quad> {
    v.as_ref().map_or(Ok(Quad::full()), |v| Quad::from_slice(v).ok_or("Bad crop corners".into()))
}

/// Render a page and save it. Returns the size in pixels.
pub fn render(src: &Path, out: &Path, r: &Recipe) -> Result<(usize, usize)> {
    let max_side = r.max_side.clamp(64, 8000);
    let (short, long) = (r.paper_w.min(r.paper_h), r.paper_w.max(r.paper_h));
    let (page, grey) = if r.cards.is_empty() {
        let photo = Rgb::read_jpeg(src)?;
        let quad = quad_of(&r.quad)?;
        let paper = (short > 1.0).then(|| short / long);
        let flat = warp::flatten(&photo, quad, paper, max_side)?;
        drop(photo);
        let mut page = flat.rotated(r.rotation);
        let trim = quad.max_corner_move(Quad::full()) > 1e-3;
        let grey = apply(&mut page, look(r, trim, false));
        (page, grey)
    } else {
        let (sheet, grey) = card_sheet(r, short, long, max_side)?;
        (sheet.rotated(r.rotation), grey)
    };
    let size = (page.w, page.h);
    let dpi = if long > 1.0 {
        (page.w.max(page.h) as f32 / (long / 25.4)).round().clamp(50.0, 1200.0) as u16
    } else {
        300
    };
    if r.png {
        page.write_png(out, dpi)?;
    } else {
        page.write_jpeg(out, r.quality, dpi, grey)?;
    }
    Ok(size)
}

fn look(r: &Recipe, trim: bool, card: bool) -> Look {
    Look {
        filter: r.filter,
        brightness: r.brightness.clamp(-100.0, 100.0),
        contrast: r.contrast.clamp(-100.0, 100.0),
        sharpness: r.sharpness.clamp(-100.0, 100.0),
        trim,
        card,
    }
}

/// Lay the sides of a card out on a white sheet, one below the other, at their real size.
fn card_sheet(r: &Recipe, short: f32, long: f32, max_side: usize) -> Result<(Rgb, bool)> {
    if short < 100.0 {
        return Err("The paper is too small for a card page".into());
    }
    let px = max_side as f32 / long;
    let mut sheet = Rgb::new((short * px).round() as usize, max_side);
    let slot = sheet.h / r.cards.len();
    let mut grey = false;
    let mut sides = Vec::new();
    for c in &r.cards {
        let photo = Rgb::read_jpeg(Path::new(&c.src))?;
        let side = (CARD.1 * px).round() as usize;
        let mut flat = warp::flatten(&photo, quad_of(&c.quad)?.inset(0.006), Some(CARD.0 / CARD.1), side)?;
        drop(photo);
        let ratio = flat.w.min(flat.h) as f32 / flat.w.max(flat.h) as f32;
        let real = (ratio - CARD.0 / CARD.1).abs() < 0.01;
        flat = flat.rotated(c.turn);
        // A low-resolution photo comes out smaller than the card should be printed, and a passport
        // page is bigger than a card, so give each its true length.
        let want = if real { side as f32 } else { (125.0 * px).min(slot as f32 * 0.92) };
        let k = (want / flat.w.max(flat.h) as f32).min(sheet.w as f32 * 0.92 / flat.w as f32);
        if (k - 1.0).abs() > 0.004 {
            flat = warp::resize(&flat, (flat.w as f32 * k).round() as usize, (flat.h as f32 * k).round() as usize);
        }
        grey = apply(&mut flat, look(r, false, true));
        let corner = if real { CARD_CORNER * px } else { 0.0 };
        sides.push((flat, corner));
    }
    let tall: usize = sides.iter().map(|(c, _)| c.h).sum();
    let gap = ((CARD_GAP * px) as usize).min(sheet.h.saturating_sub(tall) / sides.len());
    let mut top = sheet.h.saturating_sub(tall + gap * (sides.len() - 1)) / 2;
    for (card, corner) in &sides {
        let left = (sheet.w - card.w) / 2;
        paste(&mut sheet, card, left, top, *corner);
        top += card.h + gap;
    }
    Ok((sheet, grey))
}

/// Copy a card onto the sheet with rounded corners, which also hides desk showing behind them.
fn paste(sheet: &mut Rgb, card: &Rgb, left: usize, top: usize, corner: f32) {
    let (w, h) = (card.w as f32, card.h as f32);
    for y in 0..card.h.min(sheet.h.saturating_sub(top)) {
        for x in 0..card.w {
            let (cx, cy) = (x as f32 + 0.5, y as f32 + 0.5);
            let dx = (corner - cx).max(cx - (w - corner)).max(0.0);
            let dy = (corner - cy).max(cy - (h - corner)).max(0.0);
            let a = if dx > 0.0 && dy > 0.0 { (corner - dx.hypot(dy) + 0.5).clamp(0.0, 1.0) } else { 1.0 };
            let (from, to) = ((y * card.w + x) * 3, ((top + y) * sheet.w + left + x) * 3);
            for c in 0..3 {
                sheet.data[to + c] = (card.data[from + c] as f32 * a + 255.0 * (1.0 - a) + 0.5) as u8;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A green card on a dark desk, photographed square on.
    fn photo(path: &Path) {
        let mut img = Rgb::new(1200, 900);
        for y in 0..900 {
            for x in 0..1200 {
                let on = (172..1028).contains(&x) && (180..720).contains(&y);
                img.data[(y * 1200 + x) * 3..][..3].copy_from_slice(if on { &[90, 200, 120] } else { &[60, 40, 30] });
            }
        }
        img.write_jpeg(path, 95, 300, false).unwrap();
    }

    #[test]
    fn both_sides_land_on_one_sheet_at_real_size() {
        let dir = std::env::temp_dir().join(format!("scannora-card-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let (src, out) = (dir.join("a.jpg"), dir.join("out.jpg"));
        photo(&src);
        let quad = vec![172. / 1200., 180. / 900., 1028. / 1200., 180. / 900., 1028. / 1200., 720. / 900., 172. / 1200., 720. / 900.];
        let side = |turn| Card { src: src.to_string_lossy().into(), quad: Some(quad.clone()), turn };
        let r = Recipe { cards: vec![side(0), side(0)], filter: Filter::Original, max_side: 1485, ..Default::default() };
        assert_eq!(render(&src, &out, &r).unwrap(), (1050, 1485));
        let page = Rgb::read_jpeg(&out).unwrap();
        std::fs::remove_dir_all(&dir).unwrap();
        let green = |x, y| page.px(x, y)[1] > 150 && page.px(x, y)[0] < 140;
        // 85.6 mm at 5 pixels per millimetre.
        let wide = (0..1050).filter(|&x| green(x, 547)).count();
        assert!((424..=432).contains(&wide), "{wide}");
        assert!(green(525, 937));
        assert!(page.px(525, 742).iter().all(|&v| v > 245));
        // The corner is rounded off to paper.
        assert!(page.px(525 - 213, 547 - 134).iter().all(|&v| v > 200), "{:?}", page.px(312, 413));
    }
}

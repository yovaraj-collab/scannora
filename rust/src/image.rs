//! Minimal RGB image with JPEG/PNG reading and writing.

use crate::Result;
use std::fs;
use std::io::BufWriter;
use std::path::Path;
use zune_core::bytestream::ZCursor;
use zune_core::colorspace::ColorSpace;
use zune_core::options::DecoderOptions;

#[derive(Clone)]
pub struct Rgb {
    pub w: usize,
    pub h: usize,
    pub data: Vec<u8>,
}

impl Rgb {
    pub fn new(w: usize, h: usize) -> Rgb {
        Rgb {
            w,
            h,
            data: vec![255; w * h * 3],
        }
    }

    #[inline]
    pub fn px(&self, x: usize, y: usize) -> [u8; 3] {
        let i = (y * self.w + x) * 3;
        [self.data[i], self.data[i + 1], self.data[i + 2]]
    }

    /// Rotate clockwise by quarter turns.
    pub fn rotated(self, turns: u8) -> Rgb {
        let turns = turns % 4;
        if turns == 0 {
            return self;
        }
        let (w, h) = (self.w, self.h);
        let (nw, nh) = if turns == 2 { (w, h) } else { (h, w) };
        let mut out = Rgb::new(nw, nh);
        for y in 0..nh {
            for x in 0..nw {
                let (sx, sy) = match turns {
                    1 => (y, h - 1 - x),
                    2 => (w - 1 - x, h - 1 - y),
                    _ => (w - 1 - y, x),
                };
                let (s, d) = ((sy * w + sx) * 3, (y * nw + x) * 3);
                out.data[d..d + 3].copy_from_slice(&self.data[s..s + 3]);
            }
        }
        out
    }

    fn mirrored(mut self) -> Rgb {
        let w = self.w;
        for row in self.data.chunks_exact_mut(w * 3) {
            for x in 0..w / 2 {
                for c in 0..3 {
                    row.swap(x * 3 + c, (w - 1 - x) * 3 + c);
                }
            }
        }
        self
    }

    /// Shrink with an area average so that the long side is at most `max`.
    pub fn shrunk(&self, max: usize) -> Rgb {
        let long = self.w.max(self.h);
        if long <= max {
            return self.clone();
        }
        let (nw, nh) = (
            (self.w * max / long).max(1),
            (self.h * max / long).max(1),
        );
        let mut out = Rgb::new(nw, nh);
        for y in 0..nh {
            let (y0, y1) = span(y, nh, self.h);
            for x in 0..nw {
                let (x0, x1) = span(x, nw, self.w);
                let mut s = [0u32; 3];
                for yy in y0..y1 {
                    let row = &self.data[(yy * self.w + x0) * 3..(yy * self.w + x1) * 3];
                    for p in row.chunks_exact(3) {
                        s[0] += p[0] as u32;
                        s[1] += p[1] as u32;
                        s[2] += p[2] as u32;
                    }
                }
                let n = ((y1 - y0) * (x1 - x0)) as u32;
                let d = (y * nw + x) * 3;
                for c in 0..3 {
                    out.data[d + c] = ((s[c] + n / 2) / n) as u8;
                }
            }
        }
        out
    }

    /// Read a JPEG and turn it upright according to its EXIF tag.
    pub fn read_jpeg(path: &Path) -> Result<Rgb> {
        let bytes = fs::read(path).map_err(|e| format!("Can't read the photo: {e}"))?;
        let opt = DecoderOptions::default()
            .jpeg_set_out_colorspace(ColorSpace::RGB)
            .set_max_width(20_000)
            .set_max_height(20_000);
        let mut dec = zune_jpeg::JpegDecoder::new_with_options(ZCursor::new(&bytes), opt);
        let data = dec.decode().map_err(|e| format!("Can't decode the photo: {e}"))?;
        let (w, h) = dec.dimensions().ok_or("The photo has no size")?;
        if w == 0 || h == 0 || data.len() != w * h * 3 {
            return Err("The photo is damaged".into());
        }
        let img = Rgb { w, h, data };
        Ok(match exif_orientation(&bytes) {
            2 => img.mirrored(),
            3 => img.rotated(2),
            4 => img.mirrored().rotated(2),
            5 => img.mirrored().rotated(3),
            6 => img.rotated(1),
            7 => img.mirrored().rotated(1),
            8 => img.rotated(3),
            _ => img,
        })
    }

    pub fn write_jpeg(&self, path: &Path, quality: u8, dpi: u16, grey: bool) -> Result<()> {
        if self.w > 65_535 || self.h > 65_535 {
            return Err("The page is too large".into());
        }
        let mut buf = Vec::with_capacity(self.w * self.h / 4);
        let mut enc = jpeg_encoder::Encoder::new(&mut buf, quality.clamp(1, 100));
        enc.set_density(jpeg_encoder::PixelDensity::dpi(dpi));
        enc.set_optimized_huffman_tables(true);
        // Coloured ink and stamps stay crisp without chroma subsampling.
        if quality >= 90 {
            enc.set_sampling_factor(jpeg_encoder::SamplingFactor::F_1_1);
        } else {
            enc.set_sampling_factor(jpeg_encoder::SamplingFactor::F_2_2);
        }
        let (w, h) = (self.w as u16, self.h as u16);
        if grey {
            let g: Vec<u8> = self.data.chunks_exact(3).map(|p| p[1]).collect();
            enc.encode(&g, w, h, jpeg_encoder::ColorType::Luma)
        } else {
            enc.encode(&self.data, w, h, jpeg_encoder::ColorType::Rgb)
        }
        .map_err(|e| format!("Can't write the page: {e}"))?;
        fs::write(path, buf).map_err(|e| format!("Can't save the page: {e}"))
    }

    pub fn write_png(&self, path: &Path, dpi: u16) -> Result<()> {
        let f = fs::File::create(path).map_err(|e| format!("Can't save the PNG: {e}"))?;
        let grey = self.data.chunks_exact(3).all(|p| p[0] == p[1] && p[1] == p[2]);
        let mut enc = png::Encoder::new(BufWriter::new(f), self.w as u32, self.h as u32);
        enc.set_color(if grey {
            png::ColorType::Grayscale
        } else {
            png::ColorType::Rgb
        });
        enc.set_depth(png::BitDepth::Eight);
        let ppm = (dpi as f32 / 0.0254).round() as u32;
        enc.set_pixel_dims(Some(png::PixelDimensions {
            xppu: ppm,
            yppu: ppm,
            unit: png::Unit::Meter,
        }));
        let err = |e: png::EncodingError| format!("Can't save the PNG: {e}");
        let mut wr = enc.write_header().map_err(err)?;
        if grey {
            let g: Vec<u8> = self.data.chunks_exact(3).map(|p| p[0]).collect();
            wr.write_image_data(&g).map_err(err)?;
        } else {
            wr.write_image_data(&self.data).map_err(err)?;
        }
        wr.finish().map_err(err)
    }
}

/// Source range covered by destination cell `i` of `n`, over `len` samples. Never empty.
pub fn span(i: usize, n: usize, len: usize) -> (usize, usize) {
    let a = i * len / n;
    let b = ((i + 1) * len / n).max(a + 1).min(len);
    (a.min(len - 1), b)
}

/// EXIF orientation tag (1 to 8), or 1 when there is none.
pub fn exif_orientation(b: &[u8]) -> u16 {
    fn find(b: &[u8]) -> Option<u16> {
        let mut i = 2;
        loop {
            if *b.get(i)? != 0xFF {
                return None;
            }
            let marker = *b.get(i + 1)?;
            if marker == 0xDA {
                return None;
            }
            let len = u16::from_be_bytes([*b.get(i + 2)?, *b.get(i + 3)?]) as usize;
            let seg = b.get(i + 4..i + 2 + len)?;
            if marker == 0xE1 && seg.starts_with(b"Exif\0\0") {
                let t = &seg[6..];
                let le = t.starts_with(b"II");
                let u16_at = |o: usize| -> Option<u16> {
                    let v = [*t.get(o)?, *t.get(o + 1)?];
                    Some(if le { u16::from_le_bytes(v) } else { u16::from_be_bytes(v) })
                };
                let u32_at = |o: usize| -> Option<u32> {
                    let v = [*t.get(o)?, *t.get(o + 1)?, *t.get(o + 2)?, *t.get(o + 3)?];
                    Some(if le { u32::from_le_bytes(v) } else { u32::from_be_bytes(v) })
                };
                let ifd = u32_at(4)? as usize;
                for k in 0..u16_at(ifd)? as usize {
                    let e = ifd + 2 + k * 12;
                    if u16_at(e)? == 0x0112 {
                        return u16_at(e + 8);
                    }
                }
                return None;
            }
            i += 2 + len;
        }
    }
    if !b.starts_with(&[0xFF, 0xD8]) {
        return 1;
    }
    find(b).filter(|o| (1..=8).contains(o)).unwrap_or(1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotation_is_clockwise() {
        // 2x1: red, green. Clockwise quarter turn puts red on top.
        let img = Rgb { w: 2, h: 1, data: vec![255, 0, 0, 0, 255, 0] };
        let r = img.clone().rotated(1);
        assert_eq!((r.w, r.h), (1, 2));
        assert_eq!(r.px(0, 0), [255, 0, 0]);
        let r = img.rotated(3);
        assert_eq!(r.px(0, 0), [0, 255, 0]);
    }

    #[test]
    fn reads_exif_orientation() {
        let mut b = vec![0xFF, 0xD8, 0xFF, 0xE1, 0, 34];
        b.extend(b"Exif\0\0II*\0\x08\0\0\0\x01\0");
        b.extend([0x12, 0x01, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0]);
        assert_eq!(exif_orientation(&b), 6);
        assert_eq!(exif_orientation(&b[..20]), 1);
        assert_eq!(exif_orientation(b"nope"), 1);
    }
}

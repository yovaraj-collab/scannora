//! A small PDF writer: one JPEG per page plus an invisible, searchable text layer.

use crate::ocr::Word;
use crate::Result;
use miniz_oxide::deflate::compress_to_vec_zlib;
use serde::Deserialize;
use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::path::{Path, PathBuf};

#[derive(Deserialize, Debug)]
pub struct PageSpec {
    pub jpeg: PathBuf,
    /// Page size in millimetres. Zero shapes the page to the picture.
    #[serde(default)]
    pub w_mm: f32,
    #[serde(default)]
    pub h_mm: f32,
    #[serde(default)]
    pub lines: Vec<Vec<Word>>,
}

#[derive(Deserialize, Debug)]
pub struct PdfSpec {
    pub out: PathBuf,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub author: String,
    /// PDF date, for example `D:20260131120000Z`.
    #[serde(default)]
    pub date: String,
    pub pages: Vec<PageSpec>,
}

struct Out<W: Write> {
    f: W,
    pos: usize,
    offs: Vec<usize>,
}

impl<W: Write> Out<W> {
    fn raw(&mut self, b: &[u8]) -> std::io::Result<()> {
        self.pos += b.len();
        self.f.write_all(b)
    }
    fn begin(&mut self, id: usize) -> std::io::Result<()> {
        if self.offs.len() <= id {
            self.offs.resize(id + 1, 0);
        }
        self.offs[id] = self.pos;
        self.raw(format!("{id} 0 obj\n").as_bytes())
    }
    fn obj(&mut self, id: usize, body: &str) -> std::io::Result<()> {
        self.begin(id)?;
        self.raw(body.as_bytes())?;
        self.raw(b"\nendobj\n")
    }
    fn stream(&mut self, id: usize, dict: &str, data: &[u8]) -> std::io::Result<()> {
        self.begin(id)?;
        self.raw(format!("<<{dict}/Length {}>>\nstream\n", data.len()).as_bytes())?;
        self.raw(data)?;
        self.raw(b"\nendstream\nendobj\n")
    }
}

/// Text string for document properties, as UTF-16 so any script works.
fn info(s: &str) -> String {
    let mut o = String::from("<FEFF");
    for u in s.encode_utf16() {
        o.push_str(&format!("{u:04X}"));
    }
    o + ">"
}

/// Windows-1252 byte for the standard PDF fonts.
fn win_ansi(c: char) -> u8 {
    match c {
        ' '..='~' | '\u{A0}'..='\u{FF}' => c as u32 as u8,
        '€' => 0x80,
        '…' => 0x85,
        '‘' => 0x91,
        '’' => 0x92,
        '“' => 0x93,
        '”' => 0x94,
        '•' => 0x95,
        '–' => 0x96,
        '—' => 0x97,
        '™' => 0x99,
        _ => b'?',
    }
}

/// Helvetica advance widths for ASCII, in thousandths of the font size.
#[rustfmt::skip]
const WIDTHS: [u16; 95] = [
    278,278,355,556,556,889,667,191,333,333,389,584,278,333,278,278,
    556,556,556,556,556,556,556,556,556,556,278,278,584,584,584,556,
    1015,667,667,722,722,667,611,778,722,278,500,667,556,833,722,778,
    667,778,722,667,611,722,667,944,667,667,611,278,278,278,469,556,
    333,556,556,500,556,556,278,556,556,222,222,500,222,833,556,556,
    556,556,333,500,278,556,500,722,500,500,500,334,260,334,584,
];

/// Size and channel count from a JPEG header.
pub fn jpeg_info(b: &[u8]) -> Option<(u32, u32, u8)> {
    let mut i = 2;
    if !b.starts_with(&[0xFF, 0xD8]) {
        return None;
    }
    loop {
        while *b.get(i)? == 0xFF && *b.get(i + 1)? == 0xFF {
            i += 1;
        }
        if *b.get(i)? != 0xFF {
            return None;
        }
        let m = *b.get(i + 1)?;
        let len = u16::from_be_bytes([*b.get(i + 2)?, *b.get(i + 3)?]) as usize;
        if (0xC0..=0xCF).contains(&m) && !matches!(m, 0xC4 | 0xC8 | 0xCC) {
            let h = u16::from_be_bytes([*b.get(i + 5)?, *b.get(i + 6)?]) as u32;
            let w = u16::from_be_bytes([*b.get(i + 7)?, *b.get(i + 8)?]) as u32;
            return (w > 0 && h > 0).then_some((w, h, *b.get(i + 9)?));
        }
        i += 2 + len;
    }
}

/// Where the picture goes on the page, in points: x, y, w, h from the bottom left.
fn place(iw: f32, ih: f32, pw: f32, ph: f32) -> (f32, f32, f32, f32) {
    let k = (pw / iw).min(ph / ih);
    let (mut w, mut h) = (iw * k, ih * k);
    // Under half a percent short of the edge is a rounding error, not a margin.
    if w > pw * 0.985 && h > ph * 0.985 {
        (w, h) = (pw, ph);
    }
    ((pw - w) / 2.0, (ph - h) / 2.0, w, h)
}

pub fn write(spec: &PdfSpec) -> Result<()> {
    if spec.pages.is_empty() {
        return Err("There are no pages to save".into());
    }
    let tmp = spec.out.with_extension("part");
    let done = write_to(&tmp, spec);
    if let Err(e) = done {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    fs::rename(&tmp, &spec.out).map_err(|e| format!("Can't save the PDF: {e}"))
}

fn write_to(path: &Path, spec: &PdfSpec) -> Result<()> {
    let io = |e: std::io::Error| format!("Can't save the PDF: {e}");
    let f = BufWriter::new(File::create(path).map_err(io)?);
    let mut o = Out { f, pos: 0, offs: vec![0] };
    o.raw(b"%PDF-1.5\n%\xE2\xE3\xCF\xD3\n").map_err(io)?;
    // 1 catalog, 2 page tree, 3 font, 4 info, then three objects per page.
    let id = |n: usize| 5 + n * 3;
    o.obj(1, "<</Type/Catalog/Pages 2 0 R>>").map_err(io)?;
    let kids: String = (0..spec.pages.len()).map(|n| format!("{} 0 R ", id(n))).collect();
    o.obj(2, &format!("<</Type/Pages/Count {}/Kids[{kids}]>>", spec.pages.len()))
        .map_err(io)?;
    o.obj(3, "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>")
        .map_err(io)?;
    let mut meta = format!(
        "<</Producer{}/Creator{}/Title{}/Author{}",
        info("Scannora"),
        info("Scannora"),
        info(&spec.title),
        info(&spec.author)
    );
    if !spec.date.is_empty() && spec.date.bytes().all(|b| b.is_ascii_alphanumeric() || b":+-'".contains(&b)) {
        meta += &format!("/CreationDate({})", spec.date);
    }
    o.obj(4, &(meta + ">>")).map_err(io)?;

    for (n, p) in spec.pages.iter().enumerate() {
        let jpeg = fs::read(&p.jpeg).map_err(|e| format!("Can't read page {}: {e}", n + 1))?;
        let (iw, ih, ch) = jpeg_info(&jpeg).ok_or(format!("Page {} is damaged", n + 1))?;
        let space = match ch {
            1 => "DeviceGray",
            3 => "DeviceRGB",
            _ => return Err(format!("Page {} uses an unsupported colour type", n + 1)),
        };
        let (iwf, ihf) = (iw as f32, ih as f32);
        let mm = 72.0 / 25.4;
        let (pw, ph) = if p.w_mm > 1.0 && p.h_mm > 1.0 {
            let (s, l) = (p.w_mm.min(p.h_mm) * mm, p.w_mm.max(p.h_mm) * mm);
            // The sheet follows the picture: landscape scans get a landscape page.
            if iw > ih { (l, s) } else { (s, l) }
        } else {
            // Long side as on A4.
            let k = 297.0 * mm / iwf.max(ihf);
            (iwf * k, ihf * k)
        };
        let (x, y, w, h) = place(iwf, ihf, pw, ph);
        let mut c = format!("q {w:.3} 0 0 {h:.3} {x:.3} {y:.3} cm /I Do Q\n").into_bytes();
        if p.lines.iter().any(|l| !l.is_empty()) {
            c.extend(b"BT 3 Tr\n");
            for word in p.lines.iter().flatten() {
                let size = (word.h * h * 0.86).clamp(1.0, 400.0);
                let bytes: Vec<u8> = word.t.chars().map(win_ansi).chain([b' ']).collect();
                let natural: f32 = bytes[..bytes.len() - 1]
                    .iter()
                    .map(|&b| WIDTHS.get((b as usize).wrapping_sub(32)).copied().unwrap_or(556) as f32)
                    .sum::<f32>()
                    * size
                    / 1000.0;
                if natural <= 0.0 || word.w <= 0.0 {
                    continue;
                }
                let tz = (word.w * w / natural * 100.0).clamp(10.0, 600.0);
                let tx = x + word.x * w;
                let ty = y + h - (word.y + word.h) * h + size * 0.2;
                c.extend(format!("/F {size:.2} Tf {tz:.1} Tz 1 0 0 1 {tx:.2} {ty:.2} Tm (").bytes());
                for b in bytes {
                    if matches!(b, b'(' | b')' | b'\\') {
                        c.push(b'\\');
                    }
                    c.push(b);
                }
                c.extend(b") Tj\n");
            }
            c.extend(b"ET\n");
        }
        o.obj(
            id(n),
            &format!(
                "<</Type/Page/Parent 2 0 R/MediaBox[0 0 {pw:.3} {ph:.3}]/Contents {} 0 R\
                 /Resources<</XObject<</I {} 0 R>>/Font<</F 3 0 R>>>>>>",
                id(n) + 1,
                id(n) + 2
            ),
        )
        .map_err(io)?;
        o.stream(id(n) + 1, "/Filter/FlateDecode", &compress_to_vec_zlib(&c, 6))
            .map_err(io)?;
        o.stream(
            id(n) + 2,
            &format!(
                "/Type/XObject/Subtype/Image/Width {iw}/Height {ih}/ColorSpace/{space}\
                 /BitsPerComponent 8/Filter/DCTDecode"
            ),
            &jpeg,
        )
        .map_err(io)?;
    }
    let xref = o.pos;
    let count = o.offs.len();
    let mut tail = format!("xref\n0 {count}\n0000000000 65535 f \n");
    for off in &o.offs[1..] {
        tail += &format!("{off:010} 00000 n \n");
    }
    tail += &format!("trailer\n<</Size {count}/Root 1 0 R/Info 4 0 R>>\nstartxref\n{xref}\n%%EOF\n");
    o.raw(tail.as_bytes()).map_err(io)?;
    o.f.flush().map_err(io)?;
    o.f.get_ref().sync_all().map_err(io)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::image::Rgb;

    #[test]
    fn a4_fills_and_receipt_gets_margins() {
        assert_eq!(place(2480., 3508., 595.276, 841.89), (0., 0., 595.276, 841.89));
        let (x, y, w, h) = place(800., 3508., 595.276, 841.89);
        assert!(x > 100. && y < 0.01 && w < 200. && h > 841.);
    }

    #[test]
    fn writes_a_pdf_with_valid_offsets() {
        let dir = std::env::temp_dir().join(format!("scannora-pdf-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let j = dir.join("p.jpg");
        Rgb::new(210, 297).write_jpeg(&j, 80, 300, false).unwrap();
        let word = Word { t: "Hi (there)\\".into(), x: 0.1, y: 0.1, w: 0.2, h: 0.03 };
        let spec = PdfSpec {
            out: dir.join("o.pdf"),
            title: "Café ✓".into(),
            author: String::new(),
            date: "D:20260131120000Z".into(),
            pages: vec![
                PageSpec { jpeg: j.clone(), w_mm: 210., h_mm: 297., lines: vec![vec![word]] },
                PageSpec { jpeg: j, w_mm: 0., h_mm: 0., lines: vec![] },
            ],
        };
        write(&spec).unwrap();
        let b = fs::read(&spec.out).unwrap();
        let s = String::from_utf8_lossy(&b);
        let start: usize = s.trim_end().rsplit('\n').nth(1).unwrap().parse().unwrap();
        assert!(b[start..].starts_with(b"xref\n0 11"));
        for (i, l) in String::from_utf8_lossy(&b[start..]).lines().skip(3).take(10).enumerate() {
            let off: usize = l[..10].parse().unwrap();
            assert!(b[off..].starts_with(format!("{} 0 obj", i + 1).as_bytes()));
        }
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn empty_document_is_refused() {
        let spec = PdfSpec { out: "/x".into(), title: "".into(), author: "".into(), date: "".into(), pages: vec![] };
        assert!(write(&spec).is_err());
    }
}

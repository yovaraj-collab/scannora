//! Desktop helper for trying the engine without a phone:
//! `cargo run --release --features cli -- detect photo.jpg`

use scannora_core::{detect, image::Rgb, ocr::Reader, page, pdf, sign};
use std::{env, fs, path::Path, time::Instant};

fn main() -> Result<(), String> {
    let a: Vec<String> = env::args().skip(1).collect();
    let arg = |i: usize| a.get(i).map(String::as_str).ok_or("Missing argument");
    match arg(0)? {
        "detect" => {
            for p in &a[1..] {
                let img = Rgb::read_jpeg(Path::new(p))?;
                let t = Instant::now();
                let live = detect::find(&detect::Planes::from_rgb(&img, 300));
                let live_ms = t.elapsed().as_secs_f32() * 1e3;
                let f = detect::find_in_photo(&img, None);
                println!(
                    "{}",
                    serde_json::json!({
                        "file": p, "live_ms": live_ms,
                        "live": live.map(|f| f.quad.to_array()),
                        "quad": f.map(|f| f.quad.to_array()),
                        "confidence": f.map(|f| f.confidence),
                    })
                );
            }
        }
        "render" => {
            let mut r: page::Recipe =
                serde_json::from_str(a.get(3).map_or("{}", |s| s)).map_err(|e| e.to_string())?;
            if r.quad.is_none() {
                let img = Rgb::read_jpeg(Path::new(arg(1)?))?;
                r.quad = detect::find_in_photo(&img, None).map(|f| f.quad.to_array().to_vec());
            }
            let t = Instant::now();
            let size = page::render(Path::new(arg(1)?), Path::new(arg(2)?), &r)?;
            println!("{size:?} in {:?}", t.elapsed());
        }
        "ocr" => {
            let rd = |p: &str| fs::read(p).map_err(|e| e.to_string());
            let reader = Reader::new(rd(arg(2)?)?, rd(arg(3)?)?)?;
            let t = Instant::now();
            let text = reader.read(&Rgb::read_jpeg(Path::new(arg(1)?))?)?;
            eprintln!("{:?}", t.elapsed());
            println!("{}", serde_json::to_string(&text).map_err(|e| e.to_string())?);
        }
        "sign" => {
            let mut img = Rgb::read_jpeg(Path::new(arg(1)?))?;
            let mut px: Vec<u32> = img.data.chunks_exact(3).map(|c| u32::from_be_bytes([255, c[0], c[1], c[2]])).collect();
            let t = Instant::now();
            println!("{:?} in {:?}", sign::ink_only(&mut px, img.w, img.h), t.elapsed());
            for (o, p) in img.data.chunks_exact_mut(3).zip(px) {
                let [a, c @ ..] = p.to_be_bytes().map(u32::from);
                (0..3).for_each(|i| o[i] = ((c[i] * a + 255 * (255 - a)) / 255) as u8);
            }
            img.write_png(Path::new(arg(2)?), 300)?;
        }
        "pdf" => {
            let spec = fs::read_to_string(arg(1)?).map_err(|e| e.to_string())?;
            pdf::write(&serde_json::from_str(&spec).map_err(|e| e.to_string())?)?;
        }
        other => return Err(format!("Unknown command {other}")),
    }
    Ok(())
}

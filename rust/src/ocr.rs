//! Offline text recognition with the `ocrs` engine. Reads Latin-script text.

use crate::image::Rgb;
use crate::Result;
use ocrs::{ImageSource, OcrEngine, OcrEngineParams, TextItem};
use serde::{Deserialize, Serialize};

/// One word and where it sits on the page, in 0..1 page coordinates.
#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Word {
    pub t: String,
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
pub struct Text {
    pub lines: Vec<Vec<Word>>,
}

pub struct Reader(OcrEngine);

impl Reader {
    pub fn new(detection: Vec<u8>, recognition: Vec<u8>) -> Result<Reader> {
        let load = |b| rten::Model::load(b).map_err(|e| format!("Can't load the text model: {e}"));
        OcrEngine::new(OcrEngineParams {
            detection_model: Some(load(detection)?),
            recognition_model: Some(load(recognition)?),
            ..Default::default()
        })
        .map(Reader)
        .map_err(|e| format!("Can't start text recognition: {e}"))
    }

    pub fn read(&self, img: &Rgb) -> Result<Text> {
        let img = img.shrunk(2400);
        let err = |e: &dyn std::fmt::Display| format!("Text recognition failed: {e}");
        let src = ImageSource::from_bytes(&img.data, (img.w as u32, img.h as u32))
            .map_err(|e| err(&e))?;
        let input = self.0.prepare_input(src).map_err(|e| err(&e))?;
        let words = self.0.detect_words(&input).map_err(|e| err(&e))?;
        let rows = self.0.find_text_lines(&input, &words);
        let (w, h) = (img.w as f32, img.h as f32);
        let lines = self
            .0
            .recognize_text(&input, &rows)
            .map_err(|e| err(&e))?
            .into_iter()
            .flatten()
            .map(|line| {
                line.words()
                    .map(|word| {
                        let r = word.bounding_rect();
                        Word {
                            t: word.to_string(),
                            x: r.left() as f32 / w,
                            y: r.top() as f32 / h,
                            w: r.width() as f32 / w,
                            h: r.height() as f32 / h,
                        }
                    })
                    .filter(|w| !w.t.trim().is_empty())
                    .collect::<Vec<_>>()
            })
            // Lone specks tend to be read as a single stray letter.
            .filter(|l| l.iter().map(|w| w.t.chars().count()).sum::<usize>() > 1)
            .collect();
        Ok(Text { lines })
    }
}

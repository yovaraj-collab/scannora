//! Scannora's image engine. Everything runs on the device.
//!
//! * [`detect`]  finds the sheet of paper in a frame or photo
//! * [`track`]   decides when a hands-free capture should fire
//! * [`warp`]    flattens the sheet
//! * [`enhance`] evens out lighting and cleans the page
//! * [`sign`]    lifts a signature off a photo of paper
//! * [`ocr`]     reads the text
//! * [`pdf`]     writes the PDF, including the searchable text layer

pub mod detect;
pub mod enhance;
pub mod geom;
pub mod image;
pub mod jni_api;
pub mod ocr;
pub mod page;
pub mod pdf;
pub mod sign;
pub mod track;
pub mod warp;

pub type Result<T> = std::result::Result<T, String>;

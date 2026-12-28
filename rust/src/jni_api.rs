//! The functions Kotlin calls. See `Native.kt` for the other side.

use crate::detect::{self, Planes, Yuv};
use crate::geom::{Pt, Quad};
use crate::image::Rgb;
use crate::ocr::Reader;
use crate::page::{self, Recipe};
use crate::pdf::{self, PdfSpec};
use crate::sign;
use crate::track::{State, Tracker};
use crate::Result;
use jni::objects::{JByteArray, JByteBuffer, JClass, JFloatArray, JIntArray, JString};
use jni::sys::{jboolean, jfloatArray, jint, jintArray, jlong, jstring};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::Mutex;

static READER: Mutex<Option<Reader>> = Mutex::new(None);

struct Session {
    tracker: Tracker,
    last: Option<Planes>,
}

/// Frames smaller than this keep the live view above 20 checks a second on budget phones.
const LIVE_SIDE: usize = 300;

/// Run `f`; turn errors and panics into a Java exception.
fn guard<T>(env: &mut JNIEnv, fallback: T, f: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    let r = catch_unwind(AssertUnwindSafe(|| f(env)))
        .unwrap_or_else(|_| Err("Something went wrong in the image engine".into()));
    r.unwrap_or_else(|msg| {
        if !env.exception_check().unwrap_or(true) {
            let _ = env.throw_new("java/io/IOException", msg);
        }
        fallback
    })
}

fn text(env: &mut JNIEnv, s: &JString) -> Result<String> {
    env.get_string(s).map(Into::into).map_err(|e| e.to_string())
}

fn floats(env: &mut JNIEnv, v: &[f32]) -> Result<jfloatArray> {
    let a = env.new_float_array(v.len() as i32).map_err(|e| e.to_string())?;
    env.set_float_array_region(&a, 0, v).map_err(|e| e.to_string())?;
    Ok(a.into_raw())
}

/// # Safety
/// The buffer must stay alive and unchanged while the slice is in use, which holds here because
/// Kotlin closes the camera frame only after the call returns.
unsafe fn plane<'a>(env: &JNIEnv, b: &JByteBuffer<'a>) -> Result<&'a [u8]> {
    let p = env.get_direct_buffer_address(b).map_err(|e| e.to_string())?;
    let n = env.get_direct_buffer_capacity(b).map_err(|e| e.to_string())?;
    Ok(std::slice::from_raw_parts(p, n))
}

/// Undo a clockwise rotation: upright 0..1 coordinates back to sensor coordinates.
fn unrotate(q: Quad, turns: u8) -> Quad {
    Quad(q.0.map(|p| match turns % 4 {
        1 => Pt::new(p.y, 1.0 - p.x),
        2 => Pt::new(1.0 - p.x, 1.0 - p.y),
        3 => Pt::new(1.0 - p.y, p.x),
        _ => p,
    }))
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_newSession(_: JNIEnv, _: JClass) -> jlong {
    Box::into_raw(Box::new(Mutex::new(Session { tracker: Tracker::default(), last: None }))) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_freeSession(_: JNIEnv, _: JClass, h: jlong) {
    if h != 0 {
        // SAFETY: `h` came from newSession and Kotlin frees it once, after the last frame.
        drop(unsafe { Box::from_raw(h as *mut Mutex<Session>) });
    }
}

fn session<'a>(h: jlong) -> Result<std::sync::MutexGuard<'a, Session>> {
    if h == 0 {
        return Err("The scan session is closed".into());
    }
    // SAFETY: Kotlin keeps the session alive until the camera screen closes.
    let m = unsafe { &*(h as *const Mutex<Session>) };
    Ok(m.lock().unwrap_or_else(|e| e.into_inner()))
}

/// Returns [state, progress, found, x0, y0 .. x3, y3, paper, glare, sharpness].
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_analyse(
    mut env: JNIEnv,
    _: JClass,
    h: jlong,
    y: JByteBuffer,
    u: JByteBuffer,
    v: JByteBuffer,
    y_stride: jint,
    uv_stride: jint,
    uv_step: jint,
    width: jint,
    height: jint,
    degrees: jint,
    level: jboolean,
    auto: jboolean,
    card: jboolean,
    now: jlong,
) -> jfloatArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let frame = unsafe {
            Yuv {
                w: width.max(0) as usize,
                h: height.max(0) as usize,
                y: plane(env, &y)?,
                y_stride: y_stride.max(0) as usize,
                u: plane(env, &u)?,
                v: plane(env, &v)?,
                uv_stride: uv_stride.max(0) as usize,
                uv_step: uv_step.max(0) as usize,
            }
        };
        if !frame.is_valid() {
            return Err("Unexpected camera frame".into());
        }
        let turns = (degrees.rem_euclid(360) / 90) as u8;
        let planes = Planes::from_yuv(&frame, LIVE_SIDE).rotated(turns);
        let found = detect::find(&planes)
            .filter(|f| f.confidence > 0.5)
            .map(|f| f.quad)
            .filter(|q| card == 0 || q.scaled(planes.w as f32, planes.h as f32).is_card_shaped());
        let mut s = session(h)?;
        let state = s.tracker.step(&planes, found, level != 0, auto != 0, now);
        s.last = Some(planes);
        let mut out = [0.0f32; 14];
        out[0] = state as u8 as f32;
        out[1] = if state == State::Capture { 1.0 } else { s.tracker.progress };
        let q = s.tracker.quad();
        if let Some(q) = q {
            out[2] = 1.0;
            out[3..11].copy_from_slice(&q.to_array());
        }
        let look_at = q.unwrap_or(Quad::full().inset(0.4));
        let m = detect::quality(&frame, unrotate(look_at, turns));
        out[11..14].copy_from_slice(&[m.paper, m.glare, m.sharpness]);
        floats(env, &out)
    })
}

/// Tell the session that the sheet in view has been photographed.
#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_captured(mut env: JNIEnv, _: JClass, h: jlong) {
    guard(&mut env, (), |_| {
        let mut s = session(h)?;
        let last = s.last.take();
        s.tracker.captured(last.as_ref());
        s.last = last;
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_resetSession(mut env: JNIEnv, _: JClass, h: jlong) {
    guard(&mut env, (), |_| {
        session(h)?.tracker.reset();
        Ok(())
    })
}

/// Find the sheet in a saved photo. `hint` may be null. Returns nine floats (corners, confidence) or null.
#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_detect(
    mut env: JNIEnv,
    _: JClass,
    path: JString,
    hint: JFloatArray,
) -> jfloatArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let path = text(env, &path)?;
        let hint = if hint.is_null() {
            None
        } else {
            let mut v = [0.0f32; 8];
            env.get_float_array_region(&hint, 0, &mut v).map_err(|e| e.to_string())?;
            Quad::from_slice(&v)
        };
        let img = Rgb::read_jpeg(Path::new(&path))?;
        match detect::find_in_photo(&img, hint) {
            Some(f) => {
                let mut v = f.quad.to_array().to_vec();
                v.push(f.confidence);
                floats(env, &v)
            }
            None => Ok(std::ptr::null_mut()),
        }
    })
}

/// Render a page. Returns width * 65536 + height.
#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_render(
    mut env: JNIEnv,
    _: JClass,
    src: JString,
    out: JString,
    recipe: JString,
) -> jlong {
    guard(&mut env, 0, |env| {
        let (src, out, recipe) = (text(env, &src)?, text(env, &out)?, text(env, &recipe)?);
        let r: Recipe = serde_json::from_str(&recipe).map_err(|e| e.to_string())?;
        let (w, h) = page::render(Path::new(&src), Path::new(&out), &r)?;
        Ok(((w as i64) << 16) | h as i64)
    })
}

/// Make everything but the ink see-through. Returns the box around the ink, or null without any.
#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_inkOnly(
    mut env: JNIEnv,
    _: JClass,
    pixels: JIntArray,
    width: jint,
    height: jint,
) -> jintArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let n = env.get_array_length(&pixels).map_err(|e| e.to_string())?;
        let mut raw = vec![0i32; n as usize];
        env.get_int_array_region(&pixels, 0, &mut raw).map_err(|e| e.to_string())?;
        let mut px: Vec<u32> = raw.iter().map(|&p| p as u32).collect();
        let Some(b) = sign::ink_only(&mut px, width.max(0) as usize, height.max(0) as usize) else {
            return Ok(std::ptr::null_mut());
        };
        raw.iter_mut().zip(&px).for_each(|(r, &p)| *r = p as i32);
        env.set_int_array_region(&pixels, 0, &raw).map_err(|e| e.to_string())?;
        let a = env.new_int_array(4).map_err(|e| e.to_string())?;
        env.set_int_array_region(&a, 0, &b.map(|v| v as i32)).map_err(|e| e.to_string())?;
        Ok(a.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_ocrReady(_: JNIEnv, _: JClass) -> jboolean {
    READER.lock().unwrap_or_else(|e| e.into_inner()).is_some() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_ocrLoad(
    mut env: JNIEnv,
    _: JClass,
    detection: JByteArray,
    recognition: JByteArray,
) {
    guard(&mut env, (), |env| {
        let d = env.convert_byte_array(&detection).map_err(|e| e.to_string())?;
        let r = env.convert_byte_array(&recognition).map_err(|e| e.to_string())?;
        let reader = Reader::new(d, r)?;
        *READER.lock().unwrap_or_else(|e| e.into_inner()) = Some(reader);
        Ok(())
    })
}

/// Read a page. Returns JSON: `{"lines":[[{"t":"word","x":..,"y":..,"w":..,"h":..}]]}`.
#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_ocr(mut env: JNIEnv, _: JClass, path: JString) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let path = text(env, &path)?;
        let img = Rgb::read_jpeg(Path::new(&path))?;
        let lock = READER.lock().unwrap_or_else(|e| e.into_inner());
        let t = lock.as_ref().ok_or("Text recognition isn't loaded")?.read(&img)?;
        let json = serde_json::to_string(&t).map_err(|e| e.to_string())?;
        Ok(env.new_string(json).map_err(|e| e.to_string())?.into_raw())
    })
}

#[no_mangle]
pub extern "system" fn Java_com_yovaraj_scannora_core_Native_writePdf(mut env: JNIEnv, _: JClass, spec: JString) {
    guard(&mut env, (), |env| {
        let spec = text(env, &spec)?;
        let spec: PdfSpec = serde_json::from_str(&spec).map_err(|e| e.to_string())?;
        pdf::write(&spec)
    })
}

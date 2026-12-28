<p align="center"><img src="brand/logo/scannora-full-logo-1400x430.png" width="560" alt="Scannora"></p>

<p align="center"><b>Scan smarter. Go paperless.</b><br>
A private document scanner for Android, built from scratch in Rust and Kotlin.</p>

<p align="center"><img src="docs/scan.gif" width="800" alt="Three pages are put on a desk one after another. Scannora finds the edges of each, takes the picture by itself and saves one PDF."></p>

<p align="center">
<a href="#what-it-does">Features</a> · <a href="#built-from-scratch">Built from scratch</a> · <a href="#install">Install</a> · <a href="#build">Build</a> · <a href="CHANGELOG.md">Changelog</a> · <a href="https://buymeacoffee.com/yovaraj">Buy me a coffee</a>
</p>

## A crooked photo becomes a clean page

<p align="center"><img src="docs/clean.gif" width="800" alt="A tilted, shadowed photo of a page is pulled flat, then the shadow and yellow light are removed."></p>

Scannora pulls the page flat from its four corners, then takes out the shadow and the colour of the lamp. Pictures on the page keep their colours. The animation shows the app's own engine working on a sample page.

## Both sides of a card on one page

<p align="center"><img src="docs/card.gif" width="800" alt="The front of a sample card lands on a sheet, the card turns over, and the back lands below it."></p>

Choose **ID card**, scan the front and turn the card over. Both sides land on one A4 sheet at their real size, ready to print or send.

## In the app

<p align="center">
<img src="docs/home.jpg" width="230" alt="Library"> <img src="docs/scan.jpg" width="230" alt="Automatic scanning"> <img src="docs/edit.jpg" width="230" alt="A finished page">
</p>

## What it does

**Scan**
- Finds the page edges live and takes the picture when the page is still. Put down the next page and it carries on.
- Focuses on the page itself, then locks focus and light before every shot.
- Sets the brightness so that paper looks white, not grey. You can adjust it by hand.
- Spirit level from the gravity sensor (gyroscope and accelerometer) to keep edges straight.
- Grid, flash (off, automatic, on, lamp), manual shutter, volume-key shutter and retake.
- ID card mode: scan the front, turn the card over, and both sides land on one sheet at real size.
- Import photos and PDFs, or share them to Scannora from another app.

**Clean up**
- Flattens the page, evens out shadows and removes the lamp's colour cast.
- Colour, greyscale, black and white, or the original photo.
- Brightness, contrast and sharpness, starting from a recommended look.
- Crop by dragging corners or sides, with a magnifier.
- Every edit can be changed later. The original photo is never altered.

**Mark up**
- Pen, highlighter, text, arrows, boxes and white-out.
- Sign with a finger, or use a picture of your signature with the paper removed. Then place it on any page.

**Organise and save**
- Drag pages into order, rotate, retake or delete them.
- Merge documents: tap them in the order you want, and keep or remove the originals.
- One PDF or a PDF per page, or PNG or JPG pictures.
- A4 at 80% quality by default. Also A3, A5, B5, Letter, Legal, ID card, or the page's own shape.
- Text recognition on the phone. PDFs are searchable, and so is your library.
- Folders, stars, sorting, search, sharing and printing.

**Private**
- No account, no adverts and no internet permission. Scans stay on the phone until you share them.

## Built from scratch

Scannora doesn't wrap a scanning SDK. There is no OpenCV, no ML Kit and no cloud service behind it. Its image engine was written for this app, in Rust, and runs entirely on the phone.

| Written for Scannora | Where |
|---|---|
| Live page edge detection | `rust/src/detect.rs` |
| Hands-free capture: is it still, is it a new page? | `rust/src/track.rs` |
| Flattening a tilted page and finding its true shape | `rust/src/warp.rs`, `geom.rs` |
| Shadow, colour cast and contrast clean-up | `rust/src/enhance.rs` |
| Lifting a signature off its paper | `rust/src/sign.rs` |
| Laying out both sides of a card at real size | `rust/src/page.rs` |
| Writing searchable PDFs | `rust/src/pdf.rs` |
| Every screen, plus storage, crop, drawing and sorting | `app/`, plain Android views |

A few things are better borrowed than reinvented: CameraX talks to the camera, ocrs reads the text, and small libraries read and write JPEG and PNG files. They are credited [below](#licence-and-credits).

The two halves meet in one small file on each side: `rust/src/jni_api.rs` and `Native.kt`.

## Requirements

Android 8.0 or newer. Text recognition reads the Latin alphabet (English and most Western European languages).

## Install

Download the APK from the [Releases page](https://github.com/yovaraj-collab/scannora/releases), open it on the phone and allow installs from that source when asked.

## Build

You need JDK 21, [Rust](https://rustup.rs), and the Android SDK with NDK `29.0.14206865`.

```sh
rustup target add aarch64-linux-android thumbv7neon-linux-androideabi
./gradlew assembleRelease
```

The APK is written to `app/build/outputs/apk/release/`. For Google Play, `./gradlew bundleRelease` writes an app bundle (AAB) to `app/build/outputs/bundle/release/`. For an emulator:

```sh
rustup target add x86_64-linux-android
./gradlew assembleDebug -Pabis=x86_64
```

Run the image engine's tests, or try it on a photo without a phone:

```sh
cd rust
cargo test
cargo run --release --features cli -- render photo.jpg page.jpg
```

### Signing

Without a key, release builds are signed with the debug key. To sign with your own, create `keystore.properties` next to this file. Git ignores it.

```properties
storeFile=scannora.jks
storePassword=...
keyAlias=scannora
keyPassword=...
```

## Author

**Yovaraj** · [LinkedIn](https://www.linkedin.com/in/yovaraj) · [yovaraj@gmail.com](mailto:yovaraj@gmail.com)

Scannora is free. If it saves you a trip to the copy shop, you can [buy me a coffee](https://buymeacoffee.com/yovaraj).

## Licence and credits

Scannora is released under the [MIT Licence](LICENSE).

- Text recognition engine: [ocrs](https://github.com/robertknight/ocrs) by Robert Knight, MIT or Apache 2.0.
- Text recognition models in `app/src/main/assets/ocr/`: [ocrs models](https://huggingface.co/robertknight/ocrs) by Robert Knight, unmodified, under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). They keep that licence; the MIT licence covers the rest.
- Camera: [CameraX](https://developer.android.com/media/camera/camerax), Apache 2.0.

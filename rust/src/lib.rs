//! Turns scanned JPEGs into a print-ready A4 PDF.
//! Spec: one PDF page per line, tab separated: `card|full <path> [<path>]`.

use image::{codecs::jpeg::JpegEncoder, DynamicImage, GrayImage};
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring};
use jni::JNIEnv;
use std::io::Write;

const A4_W: f32 = 595.28;
const A4_H: f32 = 841.89;
const MARGIN: f32 = 28.0;
/// ID-1 card (Aadhaar, PAN, smart RC): 85.6 x 53.98 mm, in points.
const CARD_W: f32 = 242.65;
const CARD_H: f32 = 153.01;

struct Picture {
    jpeg: Vec<u8>,
    w: u32,
    h: u32,
    gray: bool,
}

/// Grayscale with contrast stretch: white paper, dark text, photo still visible.
fn photocopy(mut img: GrayImage) -> GrayImage {
    let mut hist = [0u32; 256];
    for p in img.pixels() {
        hist[p[0] as usize] += 1;
    }
    let total: u32 = hist.iter().sum();
    let percentile = |fraction: f32| {
        let target = (total as f32 * fraction) as u32;
        let mut seen = 0;
        for (value, count) in hist.iter().enumerate() {
            seen += count;
            if seen > target {
                return value as f32;
            }
        }
        255.0
    };
    let (lo, hi) = (percentile(0.02), percentile(0.80));
    // A nearly flat image has no contrast to stretch.
    if hi - lo < 40.0 {
        return img;
    }
    for p in img.pixels_mut() {
        p[0] = ((p[0] as f32 - lo) * 255.0 / (hi - lo)).clamp(0.0, 255.0) as u8;
    }
    img
}

fn load(path: &str, gray: bool) -> Result<Picture, String> {
    let mut img = image::open(path).map_err(|e| format!("Cannot read photo: {e}"))?;
    if img.width().max(img.height()) > 2200 {
        img = img.resize(2200, 2200, image::imageops::FilterType::Triangle);
    }
    let img = if gray {
        DynamicImage::ImageLuma8(photocopy(img.to_luma8()))
    } else {
        DynamicImage::ImageRgb8(img.to_rgb8())
    };
    let mut jpeg = Vec::new();
    img.write_with_encoder(JpegEncoder::new_with_quality(&mut jpeg, 88))
        .map_err(|e| e.to_string())?;
    Ok(Picture { w: img.width(), h: img.height(), jpeg, gray })
}

/// Centre a picture inside a box, keeping its shape. Returns x, y, w, h.
fn fit(p: &Picture, x: f32, y: f32, bw: f32, bh: f32) -> (f32, f32, f32, f32) {
    let scale = (bw / p.w as f32).min(bh / p.h as f32);
    let (w, h) = (p.w as f32 * scale, p.h as f32 * scale);
    (x + (bw - w) / 2.0, y + (bh - h) / 2.0, w, h)
}

fn place(kind: &str, pics: &[Picture], actual_size: bool) -> Vec<(f32, f32, f32, f32)> {
    if kind == "full" {
        return pics
            .iter()
            .map(|p| fit(p, MARGIN, MARGIN, A4_W - 2.0 * MARGIN, A4_H - 2.0 * MARGIN))
            .collect();
    }
    // Card page: front on top, back below, the pair centred on the page.
    let (bw, bh, gap) = if actual_size {
        (CARD_W, CARD_H, 40.0)
    } else {
        (440.0, 340.0, 36.0)
    };
    let n = pics.len() as f32;
    let top = (A4_H + n * bh + (n - 1.0) * gap) / 2.0;
    pics.iter()
        .enumerate()
        .map(|(i, p)| fit(p, (A4_W - bw) / 2.0, top - bh - i as f32 * (bh + gap), bw, bh))
        .collect()
}

fn write_pdf(pages: &[(String, Vec<Picture>)], actual_size: bool) -> Vec<u8> {
    // Object 1 = catalog, 2 = page tree, the rest follow.
    let mut objects: Vec<Vec<u8>> = vec![Vec::new(), Vec::new()];
    let mut kids = Vec::new();
    for (kind, pics) in pages {
        let boxes = place(kind, pics, actual_size);
        let page_id = objects.len() + 1;
        let content_id = page_id + 1;
        let mut content = String::new();
        let mut xobjects = String::new();
        for (i, (x, y, w, h)) in boxes.iter().enumerate() {
            content += &format!("q {w:.2} 0 0 {h:.2} {x:.2} {y:.2} cm /I{i} Do Q\n");
            xobjects += &format!("/I{i} {} 0 R ", content_id + 1 + i);
        }
        kids.push(format!("{page_id} 0 R"));
        objects.push(
            format!(
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {A4_W} {A4_H}] \
                 /Resources << /XObject << {xobjects}>> >> /Contents {content_id} 0 R >>"
            )
            .into_bytes(),
        );
        objects.push(
            format!("<< /Length {} >>\nstream\n{content}endstream", content.len()).into_bytes(),
        );
        for p in pics {
            let space = if p.gray { "DeviceGray" } else { "DeviceRGB" };
            let mut obj = format!(
                "<< /Type /XObject /Subtype /Image /Width {} /Height {} /ColorSpace /{space} \
                 /BitsPerComponent 8 /Filter /DCTDecode /Length {} >>\nstream\n",
                p.w,
                p.h,
                p.jpeg.len()
            )
            .into_bytes();
            obj.extend_from_slice(&p.jpeg);
            obj.extend_from_slice(b"\nendstream");
            objects.push(obj);
        }
    }
    objects[0] = b"<< /Type /Catalog /Pages 2 0 R >>".to_vec();
    objects[1] = format!("<< /Type /Pages /Kids [{}] /Count {} >>", kids.join(" "), kids.len())
        .into_bytes();

    let mut pdf = b"%PDF-1.4\n".to_vec();
    let mut offsets = Vec::new();
    for (i, body) in objects.iter().enumerate() {
        offsets.push(pdf.len());
        let _ = write!(pdf, "{} 0 obj\n", i + 1);
        pdf.extend_from_slice(body);
        pdf.extend_from_slice(b"\nendobj\n");
    }
    let xref = pdf.len();
    let _ = write!(pdf, "xref\n0 {}\n0000000000 65535 f \n", objects.len() + 1);
    for offset in offsets {
        let _ = write!(pdf, "{offset:010} 00000 n \n");
    }
    let _ = write!(
        pdf,
        "trailer\n<< /Size {} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n",
        objects.len() + 1
    );
    pdf
}

pub fn build(spec: &str, gray: bool, actual_size: bool, out: &str) -> Result<(), String> {
    let mut pages = Vec::new();
    for line in spec.lines().filter(|l| !l.is_empty()) {
        let mut parts = line.split('\t');
        let kind = parts.next().unwrap_or("full").to_string();
        let pics = parts.map(|p| load(p, gray)).collect::<Result<Vec<_>, _>>()?;
        if !pics.is_empty() {
            pages.push((kind, pics));
        }
    }
    if pages.is_empty() {
        return Err("Scan a document first".into());
    }
    std::fs::write(out, write_pdf(&pages, actual_size)).map_err(|e| e.to_string())
}

/// Called from Kotlin. Returns "" on success, otherwise the error message.
#[no_mangle]
pub extern "system" fn Java_com_cxscan_app_Core_buildPdf<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    spec: JString<'a>,
    gray: jboolean,
    actual_size: jboolean,
    out: JString<'a>,
) -> jstring {
    let spec: String = env.get_string(&spec).map(Into::into).unwrap_or_default();
    let out: String = env.get_string(&out).map(Into::into).unwrap_or_default();
    let result = std::panic::catch_unwind(|| build(&spec, gray != 0, actual_size != 0, &out))
        .unwrap_or_else(|_| Err("Could not create PDF".into()));
    env.new_string(result.err().unwrap_or_default())
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

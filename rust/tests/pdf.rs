use image::{Rgb, RgbImage};

fn sample(name: &str, w: u32, h: u32, color: [u8; 3]) -> String {
    let path = std::env::temp_dir().join(name);
    RgbImage::from_fn(w, h, |x, y| {
        let text = y % 80 < 18 && x > 60 && x < w - 60;
        Rgb(if text { [30, 30, 30] } else { color })
    })
    .save(&path)
    .unwrap();
    path.to_string_lossy().into_owned()
}

#[test]
fn makes_a_full_customer_file() {
    let front = sample("front.jpg", 1000, 630, [180, 200, 230]);
    let back = sample("back.jpg", 1000, 630, [230, 200, 170]);
    let ins = sample("ins.jpg", 900, 1270, [215, 215, 205]);
    let spec = format!("card\t{front}\t{back}\ncard\t{front}\nfull\t{ins}\n");
    for (gray, actual, name) in [(true, false, "bw.pdf"), (false, true, "color.pdf")] {
        let out = std::env::temp_dir().join(name);
        cxcore::build(&spec, gray, actual, out.to_str().unwrap()).unwrap();
        assert!(std::fs::read(&out).unwrap().starts_with(b"%PDF"));
    }
}

#[test]
fn empty_is_an_error() {
    assert!(cxcore::build("", true, false, "/dev/null").is_err());
}

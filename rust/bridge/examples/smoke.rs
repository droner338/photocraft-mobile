//! PC-Test der Brücke: baut eine Test-PSD mit Ebenen, lädt sie wie die App und speichert das Ergebnis als PNG.
//! Aufruf: cargo run --release --example smoke -- <ausgabeordner>

use craft_psd::{BlendMode, LayerSpec, PixelData, PsdBuilder};

fn layer(w: u32, h: u32, f: impl Fn(u32, u32) -> [u8; 4]) -> PixelData {
    let mut v = Vec::with_capacity((w * h * 4) as usize);
    for y in 0..h {
        for x in 0..w {
            v.extend_from_slice(&f(x, y));
        }
    }
    PixelData::Rgba8(v)
}

fn main() {
    let out = std::path::PathBuf::from(std::env::args().nth(1).unwrap_or_else(|| ".".into()));
    let (w, h) = (1200u32, 800u32);
    let mut b = PsdBuilder::new(w, h);

    // 1: Hintergrund, Verlauf blau → türkis
    b.push_layer(LayerSpec::new("Hintergrund", 0, 0, w, h, layer(w, h, |x, y| [(x * 60 / w) as u8, (80 + y * 140 / h) as u8, (200 - x * 40 / w) as u8, 255])));
    // 2: roter Kreis, Multiplizieren, 80 %
    let mut circle = LayerSpec::new("Kreis", 200, 150, 500, 500, layer(500, 500, |x, y| {
        let (dx, dy) = (x as i32 - 250, y as i32 - 250);
        if dx * dx + dy * dy < 240 * 240 { [255, 60, 40, 255] } else { [0, 0, 0, 0] }
    }));
    circle.blend_mode = BlendMode::Multiply;
    circle.opacity = 204;
    b.push_layer(circle);
    // 3: gelber Balken, Negativ multiplizieren, halbtransparent
    let mut bar = LayerSpec::new("Balken", 500, 300, 600, 160, layer(600, 160, |_, _| [255, 220, 0, 160]));
    bar.blend_mode = BlendMode::Screen;
    b.push_layer(bar);
    // 4: ausgeblendet – darf nicht sichtbar sein
    let mut hidden = LayerSpec::new("Ausgeblendet", 0, 0, w, h, layer(w, h, |_, _| [255, 0, 255, 255]));
    hidden.visible = false;
    b.push_layer(hidden);

    let bytes = b.to_bytes().expect("PSD bauen");
    let psd_path = out.join("m1-ebenen.psd");
    std::fs::write(&psd_path, &bytes).expect("PSD schreiben");
    println!("PSD: {} ({} KB)", psd_path.display(), bytes.len() / 1024);

    let start = std::time::Instant::now();
    let px = photocraft_android::decode_to_argb("m1-ebenen.psd", &bytes).expect("decode");
    println!("decode: {:?}, {}x{}", start.elapsed(), px[0], px[1]);
    let (pw, ph) = (px[0] as u32, px[1] as u32);
    let rgba: Vec<u8> = px[2..].iter().flat_map(|&p| {
        let p = p as u32;
        [(p >> 16) as u8, (p >> 8) as u8, p as u8, (p >> 24) as u8]
    }).collect();
    let png_path = out.join("m1-ergebnis.png");
    image::save_buffer(&png_path, &rgba, pw, ph, image::ExtendedColorType::Rgba8).expect("PNG schreiben");
    println!("PNG: {}", png_path.display());
}

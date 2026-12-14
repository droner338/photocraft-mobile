//! Erzeugt eine große Test-PSD (Standard 4000×3000 = 12 MP) mit mehreren Ebenen und feinen Details,
//! um Zoom, Mipmaps und Tempo auf dem Handy zu prüfen.
//! Aufruf: cargo run --release --example make_psd -- <datei> [breite] [höhe]

use craft_psd::{BlendMode, Compression, LayerSpec, PixelData, PsdBuilder};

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
    let mut args = std::env::args().skip(1);
    let path = args.next().unwrap_or_else(|| "m2-12mp.psd".into());
    let w: u32 = args.next().and_then(|s| s.parse().ok()).unwrap_or(4000);
    let h: u32 = args.next().and_then(|s| s.parse().ok()).unwrap_or(3000);
    let mut b = PsdBuilder::new(w, h).compression(Compression::Rle);

    // Hintergrund: Verlauf mit 1-px-Gitter alle 100 px (zeigt Schärfe beim Zoomen) und Pixelraster alle 10 px.
    b.push_layer(LayerSpec::new("Hintergrund", 0, 0, w, h, layer(w, h, |x, y| {
        if x % 100 == 0 || y % 100 == 0 {
            [255, 255, 255, 255]
        } else if x % 10 == 0 && y % 10 == 0 {
            [0, 0, 0, 255]
        } else {
            [(x * 255 / w) as u8, (y * 200 / h + 30) as u8, (180 - x * 120 / w) as u8, 255]
        }
    })));
    // Kreise, Multiplizieren.
    let s = w.min(h) / 2;
    let mut circle = LayerSpec::new("Kreis", (w / 4) as i32, (h / 4) as i32, s, s, layer(s, s, |x, y| {
        let (dx, dy) = (x as i64 - s as i64 / 2, y as i64 - s as i64 / 2);
        let r2 = (s as i64 / 2 - 4).pow(2);
        if dx * dx + dy * dy < r2 { [255, 80, 60, 255] } else { [0, 0, 0, 0] }
    }));
    circle.blend_mode = BlendMode::Multiply;
    circle.opacity = 200;
    b.push_layer(circle);
    // Streifen mit weicher Kante, Negativ multiplizieren.
    let bh = h / 6;
    let mut bar = LayerSpec::new("Streifen", 0, (h / 2) as i32, w, bh, layer(w, bh, |_, y| {
        let edge = (y.min(bh - 1 - y) * 255 / (bh / 4).max(1)).min(255) as u8;
        [255, 230, 80, edge]
    }));
    bar.blend_mode = BlendMode::Screen;
    b.push_layer(bar);
    // Ausgeblendete Ebene.
    let mut hidden = LayerSpec::new("Ausgeblendet", 0, 0, w, h, PixelData::Solid(Box::new(PixelData::Rgba8(vec![255, 0, 255, 255]))));
    hidden.visible = false;
    b.push_layer(hidden);

    let bytes = b.to_bytes().expect("PSD bauen");
    std::fs::write(&path, &bytes).expect("schreiben");
    println!("{path}: {w}×{h}, {} MB", bytes.len() / (1024 * 1024));
}

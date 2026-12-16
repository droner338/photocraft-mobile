//! Schneller JPG-Export für deckende 8-Bit-RGB-Bilder: Alle Kerne packen Streifen, während die Engine noch zeichnet.
//! Die Streifen hängen durch „Restart“-Marken zusammen, ein fester Teil des JPG-Formats. Zusatzangaben (Farbprofil,
//! Auflösung, EXIF …) schreibt die Engine.

use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
use photocraft_doc::Document;
use rayon::prelude::*;

/// Zeilen je Streifen: ein Vielfaches der höchsten Blockhöhe (16), klein genug für die Zählung der Marken (16 Bit).
const ROWS: usize = 32;

/// `quality` 1–100, `fine`: Farben in voller Auflösung, `size`: Größe der Datei, höchstens so groß wie das Bild.
/// `None`: durchsichtig oder kein gewöhnliches RGB-Bild.
pub fn encode(doc: &Document, quality: u8, fine: bool, size: (u32, u32)) -> Result<Option<Vec<u8>>, String> {
    let full = (doc.size.width as usize, doc.size.height as usize);
    let (Ok(w), Ok(h)) = (u16::try_from(size.0), u16::try_from(size.1)) else { return Ok(None) };
    if !crate::export::plain(doc) {
        return Ok(None);
    }
    let mut file = vec![0xff, 0xd8];
    for (marker, whole) in segments(&crate::export::one_line(doc, "jpg")?).0 {
        if (0xe0..=0xef).contains(&marker) {
            file.extend_from_slice(whole);
        }
    }
    let mut out = Writer { w, h, quality, fine, file, count: 0 };
    let small = (usize::from(w), usize::from(h));
    let done = if small == full {
        crate::export::stream(doc, OPAQUE, |rgb, _| out.push(rgb))?
    } else {
        let mut shrink = crate::shrink::Shrink::new(full, small);
        let drawn = crate::export::stream(doc, OPAQUE, |rgb, _| {
            shrink.push(rgb);
            Some(())
        })?;
        drawn && out.push(&shrink.finish()).is_some()
    };
    let mut file = out.file;
    file.extend([0xff, 0xd9]);
    Ok((done && out.count == usize::from(h).div_ceil(ROWS)).then_some(file))
}

/// Ab hier rundet die Deckkraft bei 8 Bit auf voll.
const OPAQUE: f32 = 254.5 / 255.0;

struct Writer {
    w: u16,
    h: u16,
    quality: u8,
    fine: bool,
    file: Vec<u8>,
    count: usize,
}

impl Writer {
    /// Die nächsten Zeilen; bis auf die letzten immer ein Vielfaches von [`ROWS`].
    fn push(&mut self, rgb: &[u8]) -> Option<()> {
        let stride = usize::from(self.w) * 3;
        let strips: Vec<Vec<u8>> = rgb
            .par_chunks(stride * ROWS)
            .map(|rows| {
                let mut file = Vec::with_capacity(rows.len() / 4 + 2048);
                let mut e = Encoder::new(&mut file, self.quality);
                e.set_sampling_factor(if self.fine { SamplingFactor::R_4_4_4 } else { SamplingFactor::R_4_2_0 });
                e.encode(rows, self.w, (rows.len() / stride) as u16, ColorType::Rgb).ok().map(|()| file)
            })
            .collect::<Option<_>>()?;
        let out = &mut self.file;
        for strip in strips {
            let (head, scan) = segments(&strip);
            if self.count == 0 {
                let block = if self.fine { 8 } else { 16 };
                let interval = (usize::from(self.w).div_ceil(block) * (ROWS / block)) as u16;
                for (marker, whole) in head {
                    let at = out.len();
                    match marker {
                        0xe0..=0xef => continue,
                        0xda => out.extend([0xff, 0xdd, 0, 4].into_iter().chain(interval.to_be_bytes())),
                        _ => {}
                    }
                    out.extend_from_slice(whole);
                    if marker == 0xc0 {
                        out[at + 5..at + 7].copy_from_slice(&self.h.to_be_bytes());
                    }
                }
            } else {
                out.extend([0xff, 0xd0 + ((self.count - 1) % 8) as u8]);
            }
            out.extend_from_slice(scan.strip_suffix(&[0xff, 0xd9])?);
            self.count += 1;
        }
        Some(())
    }
}

/// Abschnitte bis einschließlich „Start of Scan“ mit ihrer Kennung, dann die Bilddaten samt Ende-Marke.
fn segments(file: &[u8]) -> (Vec<(u8, &[u8])>, &[u8]) {
    let (mut all, mut at) = (Vec::new(), 2);
    while let Some(&[0xff, marker, hi, lo]) = file.get(at..at + 4) {
        let end = at + 2 + usize::from(u16::from_be_bytes([hi, lo]));
        let Some(whole) = file.get(at..end) else { break };
        all.push((marker, whole));
        at = end;
        if marker == 0xda {
            break;
        }
    }
    (all, &file[at.min(file.len())..])
}

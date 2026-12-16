//! Schneller JPG-Export für deckende 8-Bit-RGB-Bilder: Alle Kerne packen Streifen, während die Engine noch zeichnet.
//! Die Streifen hängen durch „Restart“-Marken zusammen, ein fester Teil des JPG-Formats. Zusatzangaben (Farbprofil,
//! Auflösung, EXIF …) schreibt die Engine.

use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
use photocraft_doc::Document;
use rayon::prelude::*;

/// Zeilen je Streifen: ein Vielfaches der höchsten Blockhöhe (16), klein genug für die Zählung der Marken (16 Bit).
const ROWS: usize = 32;

/// `quality` 1–100, `fine`: Farben in voller Auflösung. `None`: durchsichtig oder kein gewöhnliches RGB-Bild.
pub fn encode(doc: &Document, quality: u8, fine: bool) -> Result<Option<Vec<u8>>, String> {
    let (w, h) = (doc.size.width as usize, doc.size.height as usize);
    let (Ok(w16), Ok(h16)) = (u16::try_from(w), u16::try_from(h)) else { return Ok(None) };
    if !crate::export::plain(doc) {
        return Ok(None);
    }
    let block = if fine { 8 } else { 16 };
    let interval = (w.div_ceil(block) * (ROWS / block)) as u16;
    let mut out = vec![0xff, 0xd8];
    let file = crate::export::one_line(doc, "jpg")?;
    for (marker, whole) in segments(&file).0 {
        if (0xe0..=0xef).contains(&marker) {
            out.extend_from_slice(whole);
        }
    }
    let mut count = 0;
    let done = crate::export::stream(doc, 254.5 / 255.0, |rgb, _| {
        let strips: Vec<Vec<u8>> = rgb
            .par_chunks(w * 3 * ROWS)
            .map(|rows| {
                let mut file = Vec::with_capacity(rows.len() / 4 + 2048);
                let mut e = Encoder::new(&mut file, quality);
                e.set_sampling_factor(if fine { SamplingFactor::R_4_4_4 } else { SamplingFactor::R_4_2_0 });
                e.encode(rows, w16, (rows.len() / (w * 3)) as u16, ColorType::Rgb).ok().map(|()| file)
            })
            .collect::<Option<_>>()?;
        for strip in strips {
            let (head, scan) = segments(&strip);
            if count == 0 {
                for (marker, whole) in head {
                    let at = out.len();
                    match marker {
                        0xe0..=0xef => continue,
                        0xda => out.extend([0xff, 0xdd, 0, 4].into_iter().chain(interval.to_be_bytes())),
                        _ => {}
                    }
                    out.extend_from_slice(whole);
                    if marker == 0xc0 {
                        out[at + 5..at + 7].copy_from_slice(&h16.to_be_bytes());
                    }
                }
            } else {
                out.extend([0xff, 0xd0 + ((count - 1) % 8) as u8]);
            }
            out.extend_from_slice(scan.strip_suffix(&[0xff, 0xd9])?);
            count += 1;
        }
        Some(())
    })?;
    out.extend([0xff, 0xd9]);
    Ok((done && count == h.div_ceil(ROWS)).then_some(out))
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

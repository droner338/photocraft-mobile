//! Fertiges Bild als PNG oder JPG: gleich mit neuem Aufnahmedatum, damit die Datei nur einmal geschrieben wird.

use std::sync::Arc;

use photocraft_doc::Document;

/// `date` als `JJJJ:MM:TT hh:mm:ss`, `zone` als `+01:00`.
pub fn encode(doc: &Document, ext: &str, quality: Option<f64>, date: &str, zone: &str) -> Result<Vec<u8>, String> {
    let mut doc = Document::clone(doc);
    doc.metadata.exif = Some(Arc::new(restamp(doc.metadata.exif.as_deref().map(Vec::as_slice), date, zone)));
    if ext == "png" {
        if let Some(bytes) = crate::png::encode(&doc)? {
            return Ok(bytes);
        }
    }
    let mut opts = photocraft_io::ExportOptions::default();
    photocraft_io::apply_file_encoding(&doc, &mut opts.encode);
    opts.encode.png_compression = photocraft_codecs::PngCompression::Fast;
    if let Some(q) = quality {
        opts.encode.jpeg_quality = photocraft_engine::file_cmds::jpeg_quality(q);
    }
    photocraft_io::export(&doc, ext, &opts).map(|r| r.bytes).map_err(|e| e.to_string())
}

const ASCII: u16 = 2;
const LONG: u16 = 4;
const EXIF_IFD: u16 = 0x8769;
const GPS_IFD: u16 = 0x8825;

type Entry = (u16, [u8; 12]);

struct Tiff {
    data: Vec<u8>,
    big: bool,
}

impl Tiff {
    fn parse(data: &[u8]) -> Option<Tiff> {
        let big = match data.get(..4)? {
            [b'I', b'I', 42, 0] => false,
            [b'M', b'M', 0, 42] => true,
            _ => return None,
        };
        Some(Tiff { data: data.to_vec(), big })
    }

    fn u16(&self, at: usize) -> Option<u16> {
        let b = self.data.get(at..at.checked_add(2)?)?.try_into().ok()?;
        Some(if self.big { u16::from_be_bytes(b) } else { u16::from_le_bytes(b) })
    }

    fn u32(&self, at: usize) -> Option<u32> {
        let b = self.data.get(at..at.checked_add(4)?)?.try_into().ok()?;
        Some(if self.big { u32::from_be_bytes(b) } else { u32::from_le_bytes(b) })
    }

    fn b16(&self, v: u16) -> [u8; 2] {
        if self.big { v.to_be_bytes() } else { v.to_le_bytes() }
    }

    fn b32(&self, v: u32) -> [u8; 4] {
        if self.big { v.to_be_bytes() } else { v.to_le_bytes() }
    }

    fn entries(&self, at: usize) -> Option<Vec<Entry>> {
        let n = usize::from(self.u16(at)?);
        (0..n)
            .map(|i| {
                let p = at.checked_add(2 + i * 12)?;
                Some((self.u16(p)?, self.data.get(p..p.checked_add(12)?)?.try_into().ok()?))
            })
            .collect()
    }

    /// Verzeichnis, auf das `tag` zeigt; fehlt es oder ist es kaputt: leer.
    fn sub(&self, dir: &[Entry], tag: u16) -> Vec<Entry> {
        let Some((_, e)) = dir.iter().find(|(t, _)| *t == tag) else { return Vec::new() };
        let b = [e[8], e[9], e[10], e[11]];
        let at = if self.big { u32::from_be_bytes(b) } else { u32::from_le_bytes(b) };
        self.entries(at as usize).unwrap_or_default()
    }

    fn set(&self, dir: &mut Vec<Entry>, tag: u16, kind: u16, count: u32, value: u32) {
        let mut e = [0; 12];
        e[..2].copy_from_slice(&self.b16(tag));
        e[2..4].copy_from_slice(&self.b16(kind));
        e[4..8].copy_from_slice(&self.b32(count));
        e[8..].copy_from_slice(&self.b32(value));
        dir.retain(|(t, _)| *t != tag);
        dir.push((tag, e));
    }

    /// Hängt `bytes` hinten an (auf gerader Stelle) und gibt die Stelle zurück.
    fn append(&mut self, bytes: &[u8]) -> u32 {
        if self.data.len() % 2 == 1 {
            self.data.push(0);
        }
        let at = self.data.len() as u32;
        self.data.extend_from_slice(bytes);
        at
    }

    fn set_text(&mut self, dir: &mut Vec<Entry>, tag: u16, text: &str) {
        let mut b = text.as_bytes().to_vec();
        b.push(0);
        let at = self.append(&b);
        self.set(dir, tag, ASCII, b.len() as u32, at);
    }

    fn append_dir(&mut self, mut dir: Vec<Entry>) -> u32 {
        dir.sort_by_key(|(t, _)| *t);
        let mut b = self.b16(dir.len() as u16).to_vec();
        dir.iter().for_each(|(_, e)| b.extend_from_slice(e));
        b.extend([0; 4]); // kein weiteres Verzeichnis: das alte Vorschaubild zeigt das unbearbeitete Foto
        self.append(&b)
    }
}

/// Setzt alle Datumsangaben auf `date`; die übrigen Angaben (Kamera, Objektiv, Ort …) bleiben. Bestehende Daten
/// werden nicht verschoben, sondern geänderte Verzeichnisse hinten angehängt: Verweise darin bleiben so gültig.
fn restamp(exif: Option<&[u8]>, date: &str, zone: &str) -> Vec<u8> {
    let stamp = |mut t: Tiff, mut root: Vec<Entry>| {
        let mut sub = t.sub(&root, EXIF_IFD);
        sub.retain(|(t, _)| !matches!(t, 0x9290..=0x9292)); // Sekundenbruchteile
        t.set_text(&mut root, 0x0132, date);
        for tag in [0x9003, 0x9004] {
            t.set_text(&mut sub, tag, date);
        }
        for tag in [0x9010, 0x9011, 0x9012] {
            t.set_text(&mut sub, tag, zone);
        }
        let at = t.append_dir(sub);
        t.set(&mut root, EXIF_IFD, LONG, 1, at);
        let mut gps = t.sub(&root, GPS_IFD);
        let had = gps.len();
        gps.retain(|(t, _)| !matches!(t, 0x07 | 0x1d)); // Uhrzeit und Datum
        if gps.len() != had {
            let at = t.append_dir(gps);
            t.set(&mut root, GPS_IFD, LONG, 1, at);
        }
        let at = t.append_dir(root);
        let at = t.b32(at);
        t.data[4..8].copy_from_slice(&at);
        t.data
    };
    let old = exif.and_then(Tiff::parse).and_then(|t| {
        let root = t.entries(t.u32(4)? as usize)?;
        Some(stamp(t, root))
    });
    // Mehr als 64 KB passen nicht in eine JPG-Datei.
    old.filter(|b| b.len() < 65_000).unwrap_or_else(|| stamp(Tiff { data: b"II*\0\x08\0\0\0".to_vec(), big: false }, Vec::new()))
}

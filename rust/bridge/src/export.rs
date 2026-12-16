//! Fertiges Bild als PNG oder JPG: gleich mit neuem Aufnahmedatum, damit die Datei nur einmal geschrieben wird.

use std::sync::Arc;

use photocraft_doc::Rect;
use photocraft_compose::{Buffer, RenderBandsError};
use photocraft_doc::{ColorMode, Document};
use rayon::prelude::*;

/// So groß speichern verbreitete Foto-Apps, hier Foodie auf dem S26 Ultra: 2304 x 4096.
pub const COMPACT: f64 = 2304.0 * 4096.0;

/// `date` als `JJJJ:MM:TT hh:mm:ss`, `zone` als `+01:00`. `ext` `photo`: JPG, wenn dabei nichts verloren geht, was
/// JPG nicht kann (Durchsichtigkeit, mehr als 8 Bit); sonst kommt `None`. `compact`: ebenso, aber höchstens
/// [`COMPACT`] Bildpunkte groß.
pub fn encode(doc: &Document, ext: &str, quality: Option<f64>, date: &str, zone: &str) -> Result<Option<Vec<u8>>, String> {
    let mut doc = Document::clone(doc);
    let full = (doc.size.width, doc.size.height);
    let scale = if ext == "compact" { (COMPACT / (f64::from(full.0) * f64::from(full.1))).sqrt().min(1.0) } else { 1.0 };
    let size = if scale < 1.0 { ((f64::from(full.0) * scale).round().max(1.0) as u32, (f64::from(full.1) * scale).round().max(1.0) as u32) } else { full };
    doc.metadata.exif = Some(Arc::new(restamp(doc.metadata.exif.as_deref().map(Vec::as_slice), date, zone, size)));
    if ext == "png" {
        if let Some(bytes) = crate::png::encode(&doc)? {
            return Ok(Some(bytes));
        }
    }
    let quality = quality.map(|q| (photocraft_engine::file_cmds::jpeg_quality(q), q >= 11.0));
    if let ("photo" | "compact" | "jpg", Some((q, fine))) = (ext, quality) {
        let bytes = crate::jpg::encode(&doc, q, fine, size)?;
        if bytes.is_some() || ext != "jpg" {
            return Ok(bytes);
        }
    }
    let mut opts = photocraft_io::ExportOptions::default();
    photocraft_io::apply_file_encoding(&doc, &mut opts.encode);
    opts.encode.png_compression = photocraft_codecs::PngCompression::Fast;
    if let Some((q, fine)) = quality {
        opts.encode.jpeg_quality = q;
        opts.encode.jpeg_chroma_subsampling = !fine;
    }
    photocraft_io::export(&doc, ext, &opts).map(|r| Some(r.bytes)).map_err(|e| e.to_string())
}

/// Gewöhnliches 8-Bit-RGB-Bild?
pub fn plain(doc: &Document) -> bool {
    doc.mode == ColorMode::Rgb && doc.depth == photocraft_color::SampleType::U8
}

/// Leeres, nur eine Zeile hohes Bild mit denselben Zusatzangaben, von der Engine geschrieben.
pub fn one_line(doc: &Document, ext: &str) -> Result<Vec<u8>, String> {
    let mut line = Document::clone(doc);
    line.size.height = 1;
    line.selection = None;
    line.channels.clear();
    let white = photocraft_doc::Surface::with_default(doc.pixel_format(), &[1.0; 4]);
    line.layers = vec![photocraft_doc::Layer::new("", photocraft_doc::LayerContent::Raster(white))].into();
    photocraft_io::export(&line, ext, &photocraft_io::ExportOptions::default()).map(|r| r.bytes).map_err(|e| e.to_string())
}

/// Zeichnet das Bild streifenweise und gibt jeden Streifen als RGB an `pack`, das nebenher auf einem eigenen Faden
/// läuft. `false`: Das Bild ist nicht überall mindestens `opaque` deckend, oder `pack` hat aufgegeben.
pub fn stream(doc: &Document, opaque: f32, mut pack: impl FnMut(&[u8], Rect) -> Option<()> + Send) -> Result<bool, String> {
    let w = doc.size.width as usize;
    std::thread::scope(|scope| {
        // Höchstens zwei Streifen warten, damit nie viel vom Bild doppelt im Speicher liegt.
        let (tx, rx) = std::sync::mpsc::sync_channel::<Buffer>(2);
        let packer = std::thread::Builder::new()
            .name("pc-export".into())
            .spawn_scoped(scope, move || {
                for band in rx {
                    let rect = band.rect;
                    let mut rgb = vec![0u8; w * 3 * rect.height() as usize];
                    let solid = rgb.par_chunks_mut(w * 3).zip(band.px.par_chunks(w)).map(|(to, from)| {
                        for (t, p) in to.as_chunks_mut::<3>().0.iter_mut().zip(from) {
                            *t = [p[0], p[1], p[2]].map(|v| (v.clamp(0.0, 1.0) * 255.0).round() as u8);
                        }
                        from.iter().all(|p| p[3] >= opaque)
                    });
                    if !solid.reduce(|| true, |a, b| a && b) {
                        return None;
                    }
                    drop(band);
                    pack(&rgb, rect)?;
                }
                Some(())
            })
            .map_err(|e| e.to_string())?;
        let drawn = photocraft_compose::try_render_bands(doc, doc.bounds(), 0, |band: Buffer| {
            tx.send(band).map_err(|_| ()) // der Packer hat aufgehört
        });
        drop(tx);
        let packed = packer.join().map_err(|_| "Bild ließ sich nicht packen".to_string())?;
        match drawn {
            Err(RenderBandsError::Allocation(e)) => Err(format!("Zu wenig Speicher beim Speichern: {e:?}")),
            _ => Ok(packed.is_some()),
        }
    })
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

    /// Schneidet das alte Vorschaubild hinten ab, wenn dahinter nichts anderes mehr steht. Beim S26 Ultra füllt es die
    /// erlaubten 64 KB fast allein.
    fn drop_thumbnail(&mut self) -> Option<()> {
        let at = self.u32(4)? as usize;
        let root = self.entries(at)?;
        let next = self.u32(at + 2 + root.len() * 12)? as usize;
        let value = |e: &[u8; 12], i: usize| {
            let b = [e[i], e[i + 1], e[i + 2], e[i + 3]];
            if self.big { u32::from_be_bytes(b) as usize } else { u32::from_le_bytes(b) as usize }
        };
        let start = self.entries(next).filter(|_| next > 0)?.iter().find(|(t, _)| *t == 0x0201).map(|(_, e)| value(e, 8))?;
        let dirs = [self.sub(&root, EXIF_IFD), self.sub(&root, GPS_IFD), root];
        let ends = dirs.iter().flatten().map(|(tag, e)| {
            let kind = if self.big { u16::from_be_bytes([e[2], e[3]]) } else { u16::from_le_bytes([e[2], e[3]]) };
            let each = match kind {
                3 | 8 => 2,
                4 | 9 | 11 | 13 => 4,
                5 | 10 | 12 => 8,
                _ => 1,
            };
            let len = value(e, 4).saturating_mul(each);
            let points = matches!(*tag, EXIF_IFD | GPS_IFD | 0xa005);
            if len > 4 || points { value(e, 8).saturating_add(len) } else { 0 }
        });
        if ends.max()? <= start {
            self.data.truncate(start);
        }
        Some(())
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
fn restamp(exif: Option<&[u8]>, date: &str, zone: &str, size: (u32, u32)) -> Vec<u8> {
    let stamp = |mut t: Tiff, mut root: Vec<Entry>| {
        let mut sub = t.sub(&root, EXIF_IFD);
        sub.retain(|(t, _)| !matches!(t, 0x0132 | 0x9290..=0x9292)); // doppeltes Datum (Samsung), Sekundenbruchteile
        for (dir, tags) in [(&mut root, [(0x0100, size.0), (0x0101, size.1)]), (&mut sub, [(0x0100, size.0), (0x0101, size.1)])] {
            for (tag, v) in tags {
                if dir.iter().any(|(t, _)| *t == tag) {
                    t.set(dir, tag, LONG, 1, v);
                }
            }
        }
        for (tag, v) in [(0xa002, size.0), (0xa003, size.1)] {
            t.set(&mut sub, tag, LONG, 1, v);
        }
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
    let old = exif.and_then(Tiff::parse).and_then(|mut t| {
        t.drop_thumbnail();
        let root = t.entries(t.u32(4)? as usize)?;
        Some(stamp(t, root))
    });
    // Mehr als 64 KB passen nicht in eine JPG-Datei.
    old.filter(|b| b.len() < 65_000).unwrap_or_else(|| stamp(Tiff { data: b"II*\0\x08\0\0\0".to_vec(), big: false }, Vec::new()))
}

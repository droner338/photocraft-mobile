//! Schneller PNG-Export für deckende 8-Bit-RGB-Bilder, also praktisch jedes Foto: Während die Engine noch zeichnet,
//! packen die übrigen Kerne schon die fertigen Streifen. Die Bildpunkte sind dieselben wie beim Export der Engine;
//! Kopf und Zusatzangaben (Farbprofil, Auflösung, EXIF …) schreibt sie selbst.

use flate2::{Compress, Compression, Crc, FlushCompress, Status};
use photocraft_doc::Document;
use rayon::prelude::*;

/// So viele Bildpunkt-Bytes werden unabhängig voneinander gepackt.
const PART: usize = 1 << 20;

/// `None`: Das Bild ist durchsichtig, hat andere Farben oder mehr als 8 Bit – dann macht es die Engine.
pub fn encode(doc: &Document) -> Result<Option<Vec<u8>>, String> {
    if !crate::export::plain(doc) {
        return Ok(None);
    }
    let Some((mut out, tail)) = frame(doc)? else { return Ok(None) };
    let h = doc.size.height as usize;
    let stride = doc.size.width as usize * 3;
    let mut sum = 1u32;
    let mut above = vec![0; stride];
    let done = crate::export::stream(doc, 1.0, |rgb, rect| {
        let rows = rect.height() as usize;
        let end = rect.y1 as usize == h;
        let per = (PART / stride).max(1);
        let count = rows.div_ceil(per);
        let parts: Vec<_> = (0..count)
            .into_par_iter()
            .map(|i| {
                let from = i * per;
                let before = if from == 0 { &above[..] } else { &rgb[(from - 1) * stride..from * stride] };
                pack(&rgb[from * stride..(from + per).min(rows) * stride], before, stride, end && i + 1 == count)
            })
            .collect::<Option<_>>()?;
        for (i, (z, adler, len)) in parts.into_iter().enumerate() {
            let first = rect.y0 == 0 && i == 0;
            sum = combine(sum, adler, len);
            let close = (end && i + 1 == count).then(|| sum.to_be_bytes());
            chunk(&mut out, b"IDAT", &[if first { &[0x78, 0x01][..] } else { &[] }, &z, close.as_ref().map_or(&[][..], |c| c)]);
        }
        above.copy_from_slice(&rgb[(rows - 1) * stride..]);
        Some(())
    })?;
    out.extend_from_slice(&tail);
    Ok(done.then_some(out))
}

/// Alles vor und nach den Bilddaten, aus einem leeren, nur eine Zeile hohen Dokument mit denselben Angaben.
fn frame(doc: &Document) -> Result<Option<(Vec<u8>, Vec<u8>)>, String> {
    let file = crate::export::one_line(doc, "png")?;
    let (mut head, mut tail) = (file.get(..8).unwrap_or_default().to_vec(), Vec::new());
    let (mut at, mut data) = (8, false);
    while let Some(len) = file.get(at..at + 4) {
        let len = u32::from_be_bytes(len.try_into().unwrap_or_default()) as usize;
        let Some(whole) = file.get(at..at + len + 12) else { return Ok(None) };
        match &whole[4..8] {
            b"IHDR" => {
                let mut body = whole[8..8 + len].to_vec();
                // 8 Bit, RGB, nicht verschachtelt: sonst passt unser Packer nicht dazu.
                if body.get(8..13) != Some(&[8, 2, 0, 0, 0]) {
                    return Ok(None);
                }
                body[4..8].copy_from_slice(&doc.size.height.to_be_bytes());
                chunk(&mut head, b"IHDR", &[&body]);
            }
            b"IDAT" => data = true,
            _ if data => tail.extend_from_slice(whole),
            _ => head.extend_from_slice(whole),
        }
        at += len + 12;
    }
    Ok(data.then_some((head, tail)))
}

fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], parts: &[&[u8]]) {
    let mut crc = Crc::new();
    crc.update(kind);
    out.extend_from_slice(&(parts.iter().map(|p| p.len()).sum::<usize>() as u32).to_be_bytes());
    out.extend_from_slice(kind);
    for p in parts {
        crc.update(p);
        out.extend_from_slice(p);
    }
    out.extend_from_slice(&crc.sum().to_be_bytes());
}

/// Filtert und packt ganze Zeilen: gepackte Bytes, Prüfsumme und Länge der gefilterten.
fn pack<'a>(rows: &'a [u8], mut above: &'a [u8], stride: usize, last: bool) -> Option<(Vec<u8>, u32, usize)> {
    let mut data = Vec::with_capacity(rows.len() + rows.len() / stride);
    let mut tries: [Vec<u8>; 3] = std::array::from_fn(|_| vec![0; stride]);
    for row in rows.chunks_exact(stride) {
        let [sub, up, paeth] = &mut tries;
        for ((t, r), a) in up.iter_mut().zip(row).zip(above) {
            *t = r.wrapping_sub(*a);
        }
        sub[..3].copy_from_slice(&row[..3]);
        for ((t, r), l) in sub[3..].iter_mut().zip(&row[3..]).zip(row) {
            *t = r.wrapping_sub(*l);
        }
        paeth[..3].copy_from_slice(&up[..3]);
        for ((((t, r), l), a), c) in paeth[3..].iter_mut().zip(&row[3..]).zip(row).zip(&above[3..]).zip(above) {
            let (l16, a16, c16) = (i16::from(*l), i16::from(*a), i16::from(*c));
            let (pl, pa, pc) = ((a16 - c16).abs(), (l16 - c16).abs(), (l16 + a16 - 2 * c16).abs());
            let near = if pa <= pc { *a } else { *c };
            *t = r.wrapping_sub(if pl <= pa && pl <= pc { *l } else { near });
        }
        let cost = |v: &[u8]| v.iter().map(|b| u32::from((*b as i8).unsigned_abs())).sum::<u32>();
        let best = (0..3).min_by_key(|i| cost(&tries[*i])).unwrap_or(0);
        data.push([1, 2, 4][best]);
        data.extend_from_slice(&tries[best]);
        above = row;
    }
    // Fotos rauschen: Wiederholungen zu suchen kostet viel Zeit und spart fast nichts. Eine Probe entscheidet.
    let probe = &data[data.len() / 2..(data.len() / 2 + (64 << 10)).min(data.len())];
    let z = if huffman(probe, false).len() * 100 <= deflate(probe, false)?.len() * 103 { huffman(&data, last) } else { deflate(&data, last)? };
    let sum = adler(&data);
    Some((z, sum, data.len()))
}

/// Vollständiges Packen mit Suche nach Wiederholungen.
fn deflate(data: &[u8], last: bool) -> Option<Vec<u8>> {
    let mut z = Vec::with_capacity(data.len() + data.len() / 8 + 1024);
    let mut c = Compress::new(Compression::new(3), false);
    let status = c.compress_vec(data, &mut z, if last { FlushCompress::Finish } else { FlushCompress::Sync }).ok()?;
    let done = if last { status == Status::StreamEnd } else { c.total_in() as usize == data.len() && z.len() < z.capacity() };
    done.then_some(z)
}

struct Bits {
    out: Vec<u8>,
    held: u64,
    count: u32,
}

impl Bits {
    /// Höchstens 48 Bits auf einmal.
    fn put(&mut self, v: u64, n: u32) {
        self.held |= v << self.count;
        self.count += n;
        let full = (self.count / 8) as usize;
        self.out.extend_from_slice(&self.held.to_le_bytes()[..full]);
        self.held = if full == 8 { 0 } else { self.held >> (full * 8) };
        self.count %= 8;
    }

    fn align(&mut self) {
        if self.count > 0 {
            self.put(0, 8 - self.count);
        }
    }
}

/// Deflate nur mit Huffman-Codes, ohne Wiederholungen; endet wie [`deflate`].
fn huffman(data: &[u8], last: bool) -> Vec<u8> {
    let mut w = Bits { out: Vec::with_capacity(data.len() + data.len() / 16 + 1024), held: 0, count: 0 };
    for block in data.chunks(128 << 10) {
        let mut counts = [0u32; 257];
        block.iter().for_each(|b| counts[usize::from(*b)] += 1);
        counts[256] = 1; // Blockende
        let lens = lengths(counts);
        // Kanonische Codes, Bits in umgekehrter Reihenfolge, wie Deflate sie schreibt.
        let mut codes = [(0u64, 0u32); 257];
        let mut code = 0u32;
        for len in 1..=15 {
            for s in (0..257).filter(|s| lens[*s] == len) {
                codes[s] = (u64::from(code.reverse_bits() >> (32 - len)), len);
                code += 1;
            }
            code <<= 1;
        }
        // Dynamischer Block mit 257 Zeichen und 2 (unbenutzten) Abständen. Die Codelängen 0–15 stehen je als 4 Bits da.
        w.put(0b100 | (1 << 8) | (15 << 13), 17);
        for s in [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15] {
            w.put(if s < 16 { 4 } else { 0 }, 3);
        }
        for len in lens.into_iter().chain([1, 1]) {
            w.put(u64::from(len.reverse_bits() >> 28), 4);
        }
        let (threes, rest) = block.as_chunks::<3>();
        for t in threes {
            let [a, b, c] = t.map(|v| codes[usize::from(v)]);
            w.put(a.0 | (b.0 << a.1) | (c.0 << (a.1 + b.1)), a.1 + b.1 + c.1);
        }
        for s in rest.iter().map(|b| usize::from(*b)).chain([256]) {
            w.put(codes[s].0, codes[s].1);
        }
    }
    if last {
        w.put(0b011, 10); // leerer Schlussblock
        w.align();
    } else {
        w.put(0, 3);
        w.align();
        w.out.extend([0, 0, 0xff, 0xff]);
    }
    w.out
}

/// Codelängen (höchstens 15) nach Häufigkeit.
fn lengths(mut counts: [u32; 257]) -> [u32; 257] {
    loop {
        let mut heap: std::collections::BinaryHeap<_> = (0..257).filter(|s| counts[*s] > 0).map(|s| std::cmp::Reverse((counts[s], s))).collect();
        let mut parent = [0usize; 514];
        let mut next = 257;
        while let (Some(std::cmp::Reverse(a)), Some(std::cmp::Reverse(b))) = (heap.pop(), heap.pop()) {
            (parent[a.1], parent[b.1]) = (next, next);
            heap.push(std::cmp::Reverse((a.0 + b.0, next)));
            next += 1;
        }
        let mut depth = [0u32; 514];
        for n in (257..next - 1).rev() {
            depth[n] = depth[parent[n]] + 1;
        }
        let lens = std::array::from_fn(|s| if counts[s] > 0 { depth[parent[s]] + 1 } else { 0 });
        if lens.iter().all(|l| *l <= 15) {
            return lens;
        }
        counts = counts.map(|c| c.div_ceil(4));
    }
}

const MOD: u32 = 65_521;

fn adler(data: &[u8]) -> u32 {
    let (mut a, mut b) = (1u32, 0u32);
    for part in data.chunks(5552) {
        for v in part {
            a += u32::from(*v);
            b += a;
        }
        (a, b) = (a % MOD, b % MOD);
    }
    (b << 16) | a
}

/// Prüfsumme von zwei aneinandergehängten Stücken; `len` ist die Länge des zweiten.
fn combine(x: u32, y: u32, len: usize) -> u32 {
    let n = (len % MOD as usize) as u64;
    let m = u64::from(MOD);
    let (a1, b1, a2, b2) = (u64::from(x & 0xffff), u64::from(x >> 16), u64::from(y & 0xffff), u64::from(y >> 16));
    let a = (a1 + a2 + m - 1) % m;
    let b = (b1 + b2 + n * (a1 + m - 1)) % m;
    ((b << 16) | a) as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Alles, was gepackt wird, muss sich mit einem fremden Entpacker wieder genau so lesen lassen.
    #[test]
    fn huffman_kommt_unveraendert_zurueck() {
        let mut x = 7u32;
        let mut noise = |n: usize, spread: u32| -> Vec<u8> {
            (0..n).map(|_| { x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223); ((x >> 16) % spread) as u8 }).collect()
        };
        let mut steep = Vec::new();
        for s in 0..20u8 { steep.extend(vec![s; 1 << s.min(17)]); } // erzwingt Codes über 15 Bits
        let cases = [vec![0; 300_000], vec![5], noise(400_001, 256), noise(131_072, 9), steep];
        for data in &cases {
            for last in [false, true] {
                let mut z = huffman(data, last);
                if !last {
                    z.extend(huffman(&[1, 2, 3], true));
                }
                let mut back = Vec::with_capacity(data.len() + 10);
                let mut d = flate2::Decompress::new(false);
                let status = d.decompress_vec(&z, &mut back, flate2::FlushDecompress::Finish).unwrap();
                assert_eq!(status, Status::StreamEnd);
                if !last {
                    assert_eq!(back.split_off(data.len()), [1, 2, 3]);
                }
                assert!(back == *data);
            }
        }
    }
}

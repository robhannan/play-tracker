//! Qr.kt. UTF-8 byte mode, error correction level M, versions 1 through 10.
pub const MAX_VERSION: usize = 10;

// Error correction words per block, data lengths in interleave order, alignment centres.
const SPECS: [(usize, &[usize], &[usize]); MAX_VERSION] = [
    (10, &[16], &[]),
    (16, &[28], &[6, 18]),
    (26, &[44], &[6, 22]),
    (18, &[32, 32], &[6, 26]),
    (24, &[43, 43], &[6, 30]),
    (16, &[27; 4], &[6, 34]),
    (18, &[31; 4], &[6, 22, 38]),
    (22, &[38, 38, 39, 39], &[6, 24, 42]),
    (22, &[36, 36, 36, 37, 37], &[6, 26, 46]),
    (26, &[43, 43, 43, 43, 44], &[6, 28, 50]),
];

pub fn capacity(version: usize) -> usize {
    SPECS[version - 1].1.iter().sum::<usize>() - if version == 10 { 3 } else { 2 }
}

pub struct Code {
    pub version: usize,
    pub mask: usize,
    pub size: usize,
    modules: Vec<bool>,
}

impl Code {
    pub fn dark(&self, x: usize, y: usize) -> bool {
        x < self.size && y < self.size && self.modules[y * self.size + x]
    }
    pub fn rows(&self) -> Vec<String> {
        self.modules
            .chunks(self.size)
            .map(|row| row.iter().map(|&b| if b { '#' } else { '.' }).collect())
            .collect()
    }
}

pub fn encode(text: &str) -> Option<Code> {
    let version = (1..=MAX_VERSION).find(|&v| text.len() <= capacity(v))?;
    let n = 17 + 4 * version;
    let words = codewords(text.as_bytes(), version);
    let mut grid = Grid {
        n,
        dark: vec![false; n * n],
        reserved: vec![false; n * n],
    };
    grid.patterns(version);
    grid.place(&words);
    let (mask, best) = (0..8)
        .map(|mask| {
            let mut g = grid.clone();
            for y in 0..n {
                for x in 0..n {
                    let i = y * n + x;
                    if !g.reserved[i] && is_masked(mask, x, y) {
                        g.dark[i] = !g.dark[i]
                    }
                }
            }
            g.format(mask);
            (mask, g)
        })
        .min_by_key(|(_, g)| g.penalty())?;
    Some(Code {
        version,
        mask,
        size: n,
        modules: best.dark,
    })
}

fn codewords(bytes: &[u8], version: usize) -> Vec<u8> {
    let (ec, lens, _) = SPECS[version - 1];
    // Four mode bits, 8 or 16 count bits, bytes, then four zero terminator bits.
    let mut data = vec![0x40];
    if version == 10 {
        data.push(0)
    }
    let mut carry = bytes.len() as u8;
    for &v in bytes {
        *data.last_mut().unwrap() |= carry >> 4;
        data.push(carry << 4);
        carry = v;
    }
    *data.last_mut().unwrap() |= carry >> 4;
    data.push(carry << 4);
    data.extend([0xec, 0x11].into_iter().cycle().take(capacity(version) - bytes.len()));
    let mut rest = data.as_slice();
    let mut blocks = vec![];
    let mut checks = vec![];
    for &len in lens {
        let (block, tail) = rest.split_at(len);
        blocks.push(block);
        checks.push(reed_solomon(block, ec));
        rest = tail;
    }
    let mut out = vec![];
    for i in 0..*lens.last().unwrap() {
        for block in &blocks {
            if let Some(&v) = block.get(i) {
                out.push(v)
            }
        }
    }
    for i in 0..ec {
        for check in &checks {
            out.push(check[i])
        }
    }
    out
}

// GF(256) with the QR primitive polynomial 0x11d.
fn mul(mut a: u8, mut b: u8) -> u8 {
    let mut v = 0;
    while b != 0 {
        if b & 1 != 0 {
            v ^= a
        }
        a = (a << 1) ^ if a & 128 != 0 { 0x1d } else { 0 };
        b >>= 1;
    }
    v
}

fn reed_solomon(data: &[u8], len: usize) -> Vec<u8> {
    let mut generator = vec![1];
    let mut root = 1;
    for _ in 0..len {
        generator.push(0);
        for j in (1..generator.len()).rev() {
            generator[j] ^= mul(generator[j - 1], root)
        }
        root = mul(root, 2);
    }
    let mut rem = vec![0; len];
    for &byte in data {
        let factor = byte ^ rem[0];
        rem.rotate_left(1);
        rem[len - 1] = 0;
        for (v, &c) in rem.iter_mut().zip(&generator[1..]) {
            *v ^= mul(c, factor)
        }
    }
    rem
}

fn bch(value: usize, width: usize, poly: usize) -> usize {
    let mut rem = value;
    for _ in 0..width {
        rem = (rem << 1) ^ ((rem >> (width - 1)) * poly)
    }
    (value << width) | rem
}

fn format_bits(mask: usize) -> usize {
    bch(mask, 10, 0x537) ^ 0x5412
}

fn is_masked(mask: usize, x: usize, y: usize) -> bool {
    let product = x * y;
    match mask {
        0 => (x + y).is_multiple_of(2),
        1 => y.is_multiple_of(2),
        2 => x.is_multiple_of(3),
        3 => (x + y).is_multiple_of(3),
        4 => (y / 2 + x / 3).is_multiple_of(2),
        5 => product.is_multiple_of(6),
        6 => (product % 2 + product % 3).is_multiple_of(2),
        _ => (x + y + product % 3).is_multiple_of(2),
    }
}

#[derive(Clone)]
struct Grid {
    n: usize,
    dark: Vec<bool>,
    reserved: Vec<bool>,
}

impl Grid {
    fn set(&mut self, x: usize, y: usize, v: bool) {
        self.dark[y * self.n + x] = v;
        self.reserved[y * self.n + x] = true
    }
    fn patterns(&mut self, version: usize) {
        let n = self.n;
        for i in 0..n {
            self.set(6, i, i % 2 == 0);
            self.set(i, 6, i % 2 == 0)
        }
        for (cx, cy) in [(3, 3), (n - 4, 3), (3, n - 4)] {
            for y in cy.saturating_sub(4)..n.min(cy + 5) {
                for x in cx.saturating_sub(4)..n.min(cx + 5) {
                    let d = cx.abs_diff(x).max(cy.abs_diff(y));
                    self.set(x, y, d != 2 && d != 4)
                }
            }
        }
        let align = SPECS[version - 1].2;
        for &a in align {
            for &b in align {
                if (a == 6 && (b == 6 || b == n - 7)) || (a == n - 7 && b == 6) {
                    continue;
                }
                for x in a - 2..=a + 2 {
                    for y in b - 2..=b + 2 {
                        self.set(x, y, a.abs_diff(x).max(b.abs_diff(y)) != 1)
                    }
                }
            }
        }
        // Reserve both format strips before placing data.
        self.format(0);
        if version >= 7 {
            let bits = bch(version, 12, 0x1f25);
            for i in 0..18 {
                let a = n - 11 + i % 3;
                let b = i / 3;
                let bit = (bits >> i) & 1 != 0;
                self.set(a, b, bit);
                self.set(b, a, bit);
            }
        }
    }
    fn format(&mut self, mask: usize) {
        let n = self.n;
        let bits = format_bits(mask);
        let bit = |i: usize| (bits >> i) & 1 != 0;
        for i in 0..6 {
            self.set(8, i, bit(i))
        }
        self.set(8, 7, bit(6));
        self.set(8, 8, bit(7));
        self.set(7, 8, bit(8));
        for i in 9..15 {
            self.set(14 - i, 8, bit(i))
        }
        for i in 0..8 {
            self.set(n - 1 - i, 8, bit(i))
        }
        for i in 8..15 {
            self.set(8, n - 15 + i, bit(i))
        }
        self.set(8, n - 8, true)
    }
    fn place(&mut self, words: &[u8]) {
        let mut bit = 0;
        let mut x = self.n - 1;
        while x > 0 {
            if x == 6 {
                x = 5
            }
            for i in 0..self.n {
                let y = if (x + 1) & 2 == 0 { self.n - 1 - i } else { i };
                for j in 0..2 {
                    let at = y * self.n + x - j;
                    if !self.reserved[at] && bit < words.len() * 8 {
                        self.dark[at] = (words[bit / 8] >> (7 - bit % 8)) & 1 != 0;
                        bit += 1;
                    }
                }
            }
            x = x.saturating_sub(2);
        }
        debug_assert_eq!(bit, words.len() * 8);
    }
    fn penalty(&self) -> usize {
        let n = self.n;
        let mut score = 0;
        // Runs of equal colour, and the finder-like pattern with four light modules.
        for line in 0..n {
            for vertical in [false, true] {
                let mut run = 0;
                let mut prev = false;
                let mut window = 0;
                for i in 0..n {
                    let v = self.dark[if vertical { i * n + line } else { line * n + i }];
                    run = if v == prev { run + 1 } else { 1 };
                    prev = v;
                    if run >= 5 {
                        score += if run == 5 { 3 } else { 1 }
                    }
                    window = ((window << 1) | usize::from(v)) & 0x7ff;
                    if i >= 10 && matches!(window, 0b10111010000 | 0b00001011101) {
                        score += 40
                    }
                }
            }
        }
        for y in 0..n - 1 {
            for x in 0..n - 1 {
                let i = y * n + x;
                if [i + 1, i + n, i + n + 1].iter().all(|&j| self.dark[j] == self.dark[i]) {
                    score += 3
                }
            }
        }
        let pct = self.dark.iter().filter(|&&v| v).count() * 100 / (n * n);
        let lower = pct / 5 * 5;
        score + 10 * (lower.abs_diff(50).min((lower + 5).abs_diff(50)) / 5)
    }
}

#[cfg(test)]
mod tests;

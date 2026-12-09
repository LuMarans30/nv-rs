//! Direct3D 9 formats (`D3DFORMAT`) as wgpu formats: how a texture of each is made, how its
//! uploaded bytes are laid out and changed, and how sampling fills the components the format
//! does not have (`fix`, applied by the converted shaders).

/// `D3DFORMAT` values the game can use.
pub mod d3dfmt {
    pub const A8R8G8B8: u32 = 21;
    pub const X8R8G8B8: u32 = 22;
    pub const R5G6B5: u32 = 23;
    pub const X1R5G5B5: u32 = 24;
    pub const A1R5G5B5: u32 = 25;
    pub const A4R4G4B4: u32 = 26;
    pub const A8: u32 = 28;
    pub const X4R4G4B4: u32 = 30;
    pub const A2B10G10R10: u32 = 31;
    pub const A8B8G8R8: u32 = 32;
    pub const X8B8G8R8: u32 = 33;
    pub const G16R16: u32 = 34;
    pub const A16B16G16R16: u32 = 36;
    pub const L8: u32 = 50;
    pub const A8L8: u32 = 51;
    pub const V8U8: u32 = 60;
    pub const Q8W8V8U8: u32 = 63;
    pub const D16_LOCKABLE: u32 = 70;
    pub const D32: u32 = 71;
    pub const D24S8: u32 = 75;
    pub const D24X8: u32 = 77;
    pub const D16: u32 = 80;
    pub const L16: u32 = 81;
    pub const D32F_LOCKABLE: u32 = 82;
    pub const R16F: u32 = 111;
    pub const G16R16F: u32 = 112;
    pub const A16B16G16R16F: u32 = 113;
    pub const R32F: u32 = 114;
    pub const G32R32F: u32 = 115;
    pub const A32B32G32R32F: u32 = 116;
    pub const fn fourcc(s: &[u8; 4]) -> u32 {
        u32::from_le_bytes(*s)
    }
    pub const DXT1: u32 = fourcc(b"DXT1");
    pub const DXT2: u32 = fourcc(b"DXT2");
    pub const DXT3: u32 = fourcc(b"DXT3");
    pub const DXT4: u32 = fourcc(b"DXT4");
    pub const DXT5: u32 = fourcc(b"DXT5");
    pub const ATI1: u32 = fourcc(b"ATI1");
    pub const ATI2: u32 = fourcc(b"ATI2");
    pub const INTZ: u32 = fourcc(b"INTZ");
    pub const NULL: u32 = fourcc(b"NULL");
}

/// How sampling fills a format's missing components (the converted shaders' `fixup` modes).
pub mod fix {
    /// As sampled.
    pub const NONE: u32 = 0;
    /// (r, 1, 1, 1): one-channel float formats.
    pub const R: u32 = 1;
    /// (r, g, 1, 1): two-channel formats.
    pub const RG: u32 = 2;
    /// Alpha 1: X8R8G8B8 and the other formats without alpha.
    pub const OPAQUE: u32 = 3;
    /// (0, 0, 0, r): A8 stored in one channel.
    pub const ALPHA: u32 = 4;
    /// (r, r, r, 1): L8, L16.
    pub const LUMINANCE: u32 = 5;
    /// (r, r, r, g): A8L8.
    pub const LUMINANCE_ALPHA: u32 = 6;
}

/// How the bytes the game uploads become the texture's.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Upload {
    /// As they are.
    Copy,
    /// 16-bit pixels widened to B8G8R8A8 (`R5G6B5` and the 1-5-5-5 and 4-4-4-4 formats).
    Widen16(u32),
    /// Block-compressed blocks (the `D3DFORMAT` named) decoded as they are uploaded, for an
    /// adapter without `TEXTURE_COMPRESSION_BC`: DXT1..5 to R8G8B8A8, ATI1 to R8, ATI2 to R8G8.
    /// The game's format, bytes and pitches stay the compressed ones.
    DecodeBc(u32),
}

/// A Direct3D 9 format on wgpu.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Format {
    pub d3d: u32,
    pub wgpu: wgpu::TextureFormat,
    pub upload: Upload,
    pub fix: u32,
    /// Bytes per pixel, or per 4x4 block for block-compressed formats, as the game lays them
    /// out (a decoded one is [`Format::gpu_bytes`] a pixel on the GPU).
    pub bytes: u32,
    /// The game's levels are blocks of 4 by 4 pixels.
    pub block: bool,
    pub depth: bool,
    /// Has no alpha: render targets keep alpha at 1 (writes masked, clears at 1).
    pub opaque: bool,
}

/// The wgpu format of a Direct3D 9 one, or `None` for one the layer does not provide.
pub fn format(d3d: u32) -> Option<Format> {
    format_for(d3d, true)
}

/// The wgpu format of a Direct3D 9 one on a device with (`bc`) or without block-compressed
/// textures (`TEXTURE_COMPRESSION_BC`: the Mali drivers, among others): without them a DXT or
/// ATI texture is decoded as it is uploaded ([`Upload::DecodeBc`]).
pub fn format_for(d3d: u32, bc: bool) -> Option<Format> {
    use d3dfmt::*;
    use wgpu::TextureFormat as T;
    let f = |wgpu, upload, fix, bytes, block, depth, opaque| {
        Some(Format {
            d3d,
            wgpu,
            upload,
            fix,
            bytes,
            block,
            depth,
            opaque,
        })
    };
    let c = Upload::Copy;
    // A DXT or ATI format without block compression: decoded to the uncompressed format its
    // native one samples as (the same fixups apply).
    let d =
        |wgpu, fix, bytes, opaque| f(wgpu, Upload::DecodeBc(d3d), fix, bytes, true, false, opaque);
    match d3d {
        A8R8G8B8 => f(T::Bgra8Unorm, c, fix::NONE, 4, false, false, false),
        X8R8G8B8 => f(T::Bgra8Unorm, c, fix::OPAQUE, 4, false, false, true),
        A8B8G8R8 => f(T::Rgba8Unorm, c, fix::NONE, 4, false, false, false),
        X8B8G8R8 => f(T::Rgba8Unorm, c, fix::OPAQUE, 4, false, false, true),
        R5G6B5 | X1R5G5B5 | X4R4G4B4 => f(
            T::Bgra8Unorm,
            Upload::Widen16(d3d),
            fix::OPAQUE,
            2,
            false,
            false,
            true,
        ),
        A1R5G5B5 | A4R4G4B4 => f(
            T::Bgra8Unorm,
            Upload::Widen16(d3d),
            fix::NONE,
            2,
            false,
            false,
            false,
        ),
        A8 => f(T::R8Unorm, c, fix::ALPHA, 1, false, false, false),
        L8 => f(T::R8Unorm, c, fix::LUMINANCE, 1, false, false, true),
        A8L8 => f(T::Rg8Unorm, c, fix::LUMINANCE_ALPHA, 2, false, false, false),
        L16 => f(T::R16Unorm, c, fix::LUMINANCE, 2, false, false, true),
        V8U8 => f(T::Rg8Snorm, c, fix::RG, 2, false, false, true),
        Q8W8V8U8 => f(T::Rgba8Snorm, c, fix::NONE, 4, false, false, false),
        A2B10G10R10 => f(T::Rgb10a2Unorm, c, fix::NONE, 4, false, false, false),
        G16R16 => f(T::Rg16Unorm, c, fix::RG, 4, false, false, true),
        A16B16G16R16 => f(T::Rgba16Unorm, c, fix::NONE, 8, false, false, false),
        R16F => f(T::R16Float, c, fix::R, 2, false, false, true),
        G16R16F => f(T::Rg16Float, c, fix::RG, 4, false, false, true),
        A16B16G16R16F => f(T::Rgba16Float, c, fix::NONE, 8, false, false, false),
        R32F => f(T::R32Float, c, fix::R, 4, false, false, true),
        G32R32F => f(T::Rg32Float, c, fix::RG, 8, false, false, true),
        A32B32G32R32F => f(T::Rgba32Float, c, fix::NONE, 16, false, false, false),
        DXT1 if bc => f(T::Bc1RgbaUnorm, c, fix::NONE, 8, true, false, false),
        DXT2 | DXT3 if bc => f(T::Bc2RgbaUnorm, c, fix::NONE, 16, true, false, false),
        DXT4 | DXT5 if bc => f(T::Bc3RgbaUnorm, c, fix::NONE, 16, true, false, false),
        ATI1 if bc => f(T::Bc4RUnorm, c, fix::LUMINANCE, 8, true, false, true),
        ATI2 if bc => f(T::Bc5RgUnorm, c, fix::RG, 16, true, false, true),
        DXT1 => d(T::Rgba8Unorm, fix::NONE, 8, false),
        DXT2 | DXT3 | DXT4 | DXT5 => d(T::Rgba8Unorm, fix::NONE, 16, false),
        ATI1 => d(T::R8Unorm, fix::LUMINANCE, 8, true),
        ATI2 => d(T::Rg8Unorm, fix::RG, 16, true),
        D16 | D16_LOCKABLE => f(T::Depth16Unorm, c, fix::R, 2, false, true, true),
        D24X8 => f(T::Depth24Plus, c, fix::R, 4, false, true, true),
        D24S8 | INTZ => f(T::Depth24PlusStencil8, c, fix::R, 4, false, true, true),
        D32 | D32F_LOCKABLE => f(T::Depth32Float, c, fix::R, 4, false, true, true),
        _ => None,
    }
}

impl Format {
    /// Whether the GPU texture itself is in 4x4 blocks, so its uploads and copies are rounded up
    /// to whole blocks; a decoded one is not, whatever the game's bytes are.
    pub fn gpu_block(&self) -> bool {
        self.block && self.upload == Upload::Copy
    }

    /// The GPU texture's bytes per pixel (per block where [`Format::gpu_block`]).
    pub fn gpu_bytes(&self) -> u32 {
        match self.upload {
            Upload::Copy => self.bytes,
            Upload::Widen16(_) => 4,
            Upload::DecodeBc(d3d) => match d3d {
                d3dfmt::ATI1 => 1,
                d3dfmt::ATI2 => 2,
                _ => 4,
            },
        }
    }
}

/// The bytes of a level `width` x `height` as the game lays them out (rows packed): bytes per
/// row and rows (block rows for block-compressed formats).
pub fn level_layout(f: &Format, width: u32, height: u32) -> (u32, u32) {
    if f.block {
        (width.div_ceil(4) * f.bytes, height.div_ceil(4))
    } else {
        (width * f.bytes, height)
    }
}

/// The game's bytes of one level as the texture takes them (`Upload::Widen16` widens 16-bit
/// pixels to B8G8R8A8; the rest are copied). A level of a block-compressed format is 4 pixels
/// a block: its size is needed ([`convert_level`]).
pub fn convert<'a>(f: &Format, bytes: &'a [u8]) -> std::borrow::Cow<'a, [u8]> {
    convert_level(f, 0, 0, bytes)
}

/// The game's bytes of a `width` x `height` level as the GPU texture takes them.
pub fn convert_level<'a>(
    f: &Format,
    width: u32,
    height: u32,
    bytes: &'a [u8],
) -> std::borrow::Cow<'a, [u8]> {
    match f.upload {
        Upload::Copy => std::borrow::Cow::Borrowed(bytes),
        Upload::DecodeBc(d3d) => std::borrow::Cow::Owned(decode_bc(d3d, width, height, bytes)),
        Upload::Widen16(d3d) => {
            let mut out = Vec::with_capacity(bytes.len() * 2);
            for p in bytes.chunks_exact(2) {
                let v = u16::from_le_bytes([p[0], p[1]]) as u32;
                let (b, g, r, a) = match d3d {
                    d3dfmt::R5G6B5 => (
                        scale(v & 0x1F, 5),
                        scale((v >> 5) & 0x3F, 6),
                        scale(v >> 11, 5),
                        255,
                    ),
                    d3dfmt::X1R5G5B5 | d3dfmt::A1R5G5B5 => (
                        scale(v & 0x1F, 5),
                        scale((v >> 5) & 0x1F, 5),
                        scale((v >> 10) & 0x1F, 5),
                        if d3d == d3dfmt::X1R5G5B5 || v & 0x8000 != 0 {
                            255
                        } else {
                            0
                        },
                    ),
                    _ => (
                        scale(v & 0xF, 4),
                        scale((v >> 4) & 0xF, 4),
                        scale((v >> 8) & 0xF, 4),
                        if d3d == d3dfmt::X4R4G4B4 {
                            255
                        } else {
                            scale(v >> 12, 4)
                        },
                    ),
                };
                out.extend_from_slice(&[b as u8, g as u8, r as u8, a as u8]);
            }
            std::borrow::Cow::Owned(out)
        }
    }
}

/// An `n`-bit unsigned normalized value as 8 bits (bit replication, exact at 0 and the top).
fn scale(v: u32, n: u32) -> u32 {
    (v * 255 + ((1 << n) - 1) / 2) / ((1 << n) - 1)
}

/// The texture's bytes per row and rows once converted (what `write_texture` is given).
pub fn uploaded_layout(f: &Format, width: u32, height: u32) -> (u32, u32) {
    let (row, rows) = level_layout(f, width, height);
    match f.upload {
        Upload::Widen16(_) => (row * 2, rows),
        Upload::Copy => (row, rows),
        Upload::DecodeBc(_) => (width * f.gpu_bytes(), height),
    }
}

/// A block-compressed level `width` x `height` decoded as its hardware samples it into the
/// uncompressed format it stands in for: `bpp` bytes a pixel, rows packed (a DXT1..5 block to
/// RGBA, a BC4 block to R, a BC5 block to RG). A block's pixels past the level's right or bottom
/// edge are left out (a 2x2 or a 6x6 level); a level smaller than a block keeps the block's
/// first pixels (a 1x1 level is its block's top left).
fn decode_bc(d3d: u32, width: u32, height: u32, bytes: &[u8]) -> Vec<u8> {
    let bpp = match d3d {
        d3dfmt::ATI1 => 1usize,
        d3dfmt::ATI2 => 2,
        _ => 4,
    };
    let (w, h) = (width as usize, height as usize);
    let mut out = vec![0u8; w * h * bpp];
    if w == 0 || h == 0 {
        return out;
    }
    let (bw, bh) = (w.div_ceil(4), h.div_ceil(4));
    let block_bytes = if matches!(d3d, d3dfmt::DXT1 | d3dfmt::ATI1) {
        8
    } else {
        16
    };
    for i in 0..bw * bh {
        let Some(block) = bytes.get(i * block_bytes..(i + 1) * block_bytes) else {
            // A level shorter than its blocks: what is there is decoded, the rest stays clear.
            if i * block_bytes >= bytes.len() {
                break;
            }
            continue;
        };
        if matches!(d3d, d3dfmt::ATI1 | d3dfmt::ATI2) {
            let (r, g) = (
                bc4_values(&block[..8]),
                (d3d == d3dfmt::ATI2).then(|| bc4_values(&block[8..16])),
            );
            for (t, rx) in r.iter().enumerate() {
                let (x, y) = ((i % bw) * 4 + t % 4, (i / bw) * 4 + t / 4);
                if x < w && y < h {
                    out[(y * w + x) * bpp] = *rx;
                    if let Some(g) = &g {
                        out[(y * w + x) * bpp + 1] = g[t];
                    }
                }
            }
            continue;
        }
        // The colour block is the last eight bytes of DXT2..5's sixteen and all of DXT1's.
        let colours = match d3d {
            d3dfmt::DXT1 => bc1_colours(block, true),
            d3dfmt::DXT2 | d3dfmt::DXT3 => {
                let mut c = bc1_colours(&block[8..16], false);
                for half in 0..2 {
                    let mut a = u32::from_le_bytes([
                        block[half * 4],
                        block[half * 4 + 1],
                        block[half * 4 + 2],
                        block[half * 4 + 3],
                    ]);
                    for k in 0..8 {
                        let v = ((a & 0xf) * 17) as u8;
                        c[half * 8 + k][3] = v;
                        a >>= 4;
                    }
                }
                c
            }
            // DXT4 and DXT5 interpolate their alpha from two end values (BC3).
            _ => {
                let mut c = bc1_colours(&block[8..16], false);
                let alphas = bc4_values(&block[..8]);
                for k in 0..16 {
                    c[k][3] = alphas[k];
                }
                c
            }
        };
        for (t, px) in colours.iter().enumerate() {
            let (x, y) = ((i % bw) * 4 + t % 4, (i / bw) * 4 + t / 4);
            if x < w && y < h {
                out[(y * w + x) * 4..][..4].copy_from_slice(px);
            }
        }
    }
    out
}

/// A 5-6-5 endpoint as 8 bits a channel (each channel's bits repeated at the bottom).
fn rgb565(w: u16) -> [u8; 3] {
    let rep = |v: u8, bits: u32| (v << (8 - bits)) | (v >> (2 * bits - 8));
    [
        rep((w >> 11) as u8, 5),
        rep(((w >> 5) & 0x3f) as u8, 6),
        rep((w & 0x1f) as u8, 5),
    ]
}

/// A BC1 block's sixteen colours as its hardware samples them: with `transparent` (DXT1's
/// `BC1_RGBA`) a block whose first endpoint is not above its second has three colours and a
/// transparent black; BC2 and BC3's colour blocks (no `transparent`) always have four.
fn bc1_colours(b: &[u8], transparent: bool) -> [[u8; 4]; 16] {
    let w0 = u16::from_le_bytes([b[0], b[1]]);
    let w1 = u16::from_le_bytes([b[2], b[3]]);
    let (c0, c1) = (rgb565(w0), rgb565(w1));
    let mut pal = [[0u8; 4]; 4];
    for (p, c) in pal.iter_mut().zip([c0, c1]) {
        p[..3].copy_from_slice(&c);
        p[3] = 255;
    }
    if transparent && w0 <= w1 {
        for k in 0..3 {
            pal[2][k] = (u16::from(c0[k]) + u16::from(c1[k])).wrapping_div(2) as u8;
        }
        pal[2][3] = 255;
    } else {
        for k in 0..3 {
            let (a, b) = (u16::from(c0[k]), u16::from(c1[k]));
            pal[2][k] = ((2 * a + b) / 3) as u8;
            pal[3][k] = ((a + 2 * b) / 3) as u8;
        }
        pal[2][3] = 255;
        pal[3][3] = 255;
    }
    let bits = u32::from_le_bytes([b[4], b[5], b[6], b[7]]);
    std::array::from_fn(|i| pal[((bits >> (2 * i)) & 3) as usize])
}

/// A BC4 block's sixteen values (BC3 and BC5's alpha block too): `a0 > a1` interpolates six
/// between them, else four and then clear and white.
fn bc4_values(b: &[u8]) -> [u8; 16] {
    let (a0, a1) = (u16::from(b[0]), u16::from(b[1]));
    let mut pal = [0u8; 8];
    pal[..2].copy_from_slice(&b[..2]);
    if a0 > a1 {
        for k in 1..7u16 {
            pal[k as usize + 1] = (((7 - k) * a0 + k * a1) / 7) as u8;
        }
    } else {
        for k in 1..5u16 {
            pal[k as usize + 1] = (((5 - k) * a0 + k * a1) / 5) as u8;
        }
        pal[6..].copy_from_slice(&[0, 255]);
    }
    let bits = u64::from_le_bytes([b[2], b[3], b[4], b[5], b[6], b[7], 0, 0]);
    std::array::from_fn(|i| pal[((bits >> (3 * i)) & 7) as usize])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sixteen_bit_pixels_widen_exactly_at_the_ends() {
        let f = format(d3dfmt::R5G6B5).unwrap();
        let white = 0xFFFFu16.to_le_bytes();
        let red = 0xF800u16.to_le_bytes();
        let bytes = [white, red].concat();
        assert_eq!(&*convert(&f, &bytes), &[255, 255, 255, 255, 0, 0, 255, 255]);
        let a = format(d3dfmt::A4R4G4B4).unwrap();
        assert_eq!(&*convert(&a, &0x7F00u16.to_le_bytes()), &[0, 0, 255, 119]);
    }

    #[test]
    fn block_formats_lay_out_by_block_rows() {
        let f = format(d3dfmt::DXT5).unwrap();
        assert_eq!(level_layout(&f, 256, 128), (64 * 16, 32));
        assert_eq!(level_layout(&f, 2, 1), (16, 1));
        let d = format(d3dfmt::DXT1).unwrap();
        assert_eq!(level_layout(&d, 8, 8), (16, 2));
    }

    /// A DXT1 block: `w0`, `w1` and sixteen two-bit indices (two bits a texel from the fourth
    /// byte, the fifth's low two the sixteenth), or one colour's bits as `bits`.
    fn bc1(w0: u16, w1: u16, indices: [u8; 16]) -> Vec<u8> {
        let mut b = [w0, w1]
            .iter()
            .flat_map(|w| w.to_le_bytes())
            .collect::<Vec<u8>>();
        let bits = indices
            .iter()
            .enumerate()
            .fold(0u32, |acc, (i, &v)| acc | (u32::from(v & 3) << (2 * i)));
        b.extend_from_slice(&bits.to_le_bytes());
        b
    }

    #[test]
    fn without_block_compression_dxt_is_decoded_and_the_game_keeps_its_layout() {
        for (d3d, wgpu, gpu_bytes) in [
            (d3dfmt::DXT1, wgpu::TextureFormat::Rgba8Unorm, 4),
            (d3dfmt::DXT2, wgpu::TextureFormat::Rgba8Unorm, 4),
            (d3dfmt::DXT3, wgpu::TextureFormat::Rgba8Unorm, 4),
            (d3dfmt::DXT5, wgpu::TextureFormat::Rgba8Unorm, 4),
            (d3dfmt::ATI1, wgpu::TextureFormat::R8Unorm, 1),
            (d3dfmt::ATI2, wgpu::TextureFormat::Rg8Unorm, 2),
        ] {
            let f = format_for(d3d, false).unwrap();
            assert_eq!(f.wgpu, wgpu);
            assert!(f.block && !f.gpu_block(), "{d3d:#x}");
            assert_eq!(f.gpu_bytes(), gpu_bytes);
            // The game's bytes still lay out by blocks; the upload does not.
            assert!(level_layout(&f, 16, 8).1 == 2);
            assert_eq!(uploaded_layout(&f, 16, 8), (16 * gpu_bytes, 8));
            // With the feature, the same format keeps its blocks.
            assert_eq!(
                format_for(d3d, true).unwrap().wgpu,
                format(d3d).unwrap().wgpu
            );
        }
        // 8x8 DXT1: four blocks of eight bytes, 256 RGBA bytes.
        let f = format_for(d3dfmt::DXT1, false).unwrap();
        let level = vec![0u8; 4 * 8];
        assert_eq!(convert_level(&f, 8, 8, &level).len(), 8 * 8 * 4);
    }

    #[test]
    fn dxt1_keeps_its_transparent_black_and_bc2_bc3_always_have_four_colours() {
        // Black then white: DXT1's rule is off (the first endpoint is not above the second),
        // so its last index is a transparent black; BC2/3's colour block has four colours.
        let block = bc1(0x0000, 0xffff, [0, 2, 3, 0].repeat(4).try_into().unwrap());
        let dxt1 = bc1_colours(&block, true);
        assert_eq!(dxt1[0], [0, 0, 0, 255], "the first endpoint");
        assert_eq!(dxt1[1], [127, 127, 127, 255], "the half between them");
        assert_eq!(dxt1[2], [0, 0, 0, 0], "the transparent black");
        let four = bc1_colours(&block, false);
        assert_eq!(four[2], [170, 170, 170, 255], "two thirds, opaque");
    }

    #[test]
    fn dxt2_and_dxt3_have_explicit_alpha_and_dxt5_interpolated_alpha() {
        let mut block = vec![0x0f, 0x00, 0x00, 0x00, 0x00, 0x00, 0xf0, 0x00];
        block.extend(bc1(0xffff, 0x0000, [0; 16]));
        for d3d in [d3dfmt::DXT2, d3dfmt::DXT3] {
            let px = decode_bc(d3d, 4, 4, &block);
            assert_eq!(&px[..3], &[255, 255, 255]);
            assert_eq!(
                (px[3], px[4 * 4 + 3]),
                (255, 0),
                "the nibbles 15 and 0: {d3d:#x}"
            );
        }
        // DXT5: a0 255 (above a1 0), so eight values, and the block's indices.
        let mut block = vec![255, 0, 0x08, 0, 0, 0, 0, 0];
        block.extend(bc1(0xffff, 0x0000, [0; 16]));
        let px = decode_bc(d3dfmt::DXT5, 4, 4, &block);
        assert_eq!(&px[3], &255, "index 0 is the first end alpha");
        // Texel 1, index 1: the second end alpha, 0.
        assert_eq!(px[4 + 3], 0);
        assert_eq!(&px[..3], &[255, 255, 255]);
    }

    /// `a0` above `a1`: six values between them; else four, then clear and white.
    #[test]
    fn bc4_has_eight_values_or_six_and_clear_and_white() {
        // Six bits a texel from the third byte.
        let eight = bc4_values(&[255, 0, 0b011_001_000, 0, 0, 0, 0, 0]);
        assert_eq!(&eight[..3], &[255, 0, 182]);
        // The indices after the two end alphas: texel 0's six bits are the third byte's.
        let six = |bits: u64| {
            let mut b = vec![100, 200];
            b.extend_from_slice(&bits.to_le_bytes()[..6]);
            bc4_values(&b)
        };
        assert_eq!(six(0)[1], 100, "index 0 is the first end alpha");
        assert_eq!(
            six(0b010)[0],
            120,
            "index 2: one of five steps from 100 to 200"
        );
        // Texel 4's three bits start at bit 12 (a texel and a half in).
        assert_eq!(six(0b001 << 12)[4], 200, "index 1: the second end alpha");
        assert_eq!(six(0b110 << 12)[4], 0, "index 6: clear");
        assert_eq!(six(0b111 << 12)[4], 255, "index 7: white");
        // BC5: two channels, red and green blocks.
        let mut bc5 = vec![0u8; 16];
        bc5[..8].copy_from_slice(&[255, 0, 0, 0, 0, 0, 0, 0]);
        bc5[8..].copy_from_slice(&[0, 255, 0, 0, 0, 0, 0, 0]);
        assert_eq!(decode_bc(d3dfmt::ATI2, 1, 1, &bc5), vec![255, 0]);
    }

    /// A 1x1 level keeps its block's top left; a 2x1 two of the four; a 6x6 is cropped from four.
    #[test]
    fn levels_smaller_than_their_blocks_keep_their_own_pixels() {
        let white = bc1(0xffff, 0x0000, [0; 16]);
        assert_eq!(
            decode_bc(d3dfmt::DXT1, 1, 1, &white),
            vec![255, 255, 255, 255]
        );
        assert_eq!(decode_bc(d3dfmt::DXT1, 2, 1, &white), vec![255; 8]);
        let four = white.repeat(4);
        let px = decode_bc(d3dfmt::DXT1, 6, 6, &four);
        assert_eq!(px.len(), 6 * 6 * 4);
        assert!(px.iter().all(|&b| b == 255));
    }

    #[test]
    fn the_back_buffer_format_has_no_alpha() {
        let f = format(d3dfmt::X8R8G8B8).unwrap();
        assert!(f.opaque);
        assert_eq!(f.wgpu, wgpu::TextureFormat::Bgra8Unorm);
        assert_eq!(f.fix, fix::OPAQUE);
    }
}

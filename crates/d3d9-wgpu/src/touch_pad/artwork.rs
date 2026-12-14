//! A static two-mask atlas. Only the positions and tints change during play.
use super::{buttons, layout, Button, Control::*, Feedback, Layout, COUNT};

pub(crate) const TILE: u32 = 192;
const W: u32 = TILE * 5;
const H: u32 = TILE * 4;
const KNOB: usize = COUNT;
const CROSS: usize = KNOB + 1;
pub(crate) const MAX_QUADS: usize = 2 * (COUNT + 3);

// A small stroked alphabet: the same weight and rounded terminals as the icons.
// Each pair of digits is a point in a 6 x 8 cell. Spaces lift the pen.
fn glyph(ch: char) -> &'static str {
    match ch {
        'A' => "083068 1555",
        'B' => "08004061634404 4465674808",
        'X' => "0068 6008",
        'Y' => "003460 3438",
        'L' => "000868",
        'R' => "08004061634404 3468",
        'T' => "0060 3038",
        '3' => "005061634465675808 2444",
        _ => "",
    }
}

/// Icon line segments, in logical units from the button centre.
type Line = [f32; 4];
fn lines(b: Button) -> Vec<Line> {
    let (label, size) = match b.control {
        A => ("A", 1.8),
        B => ("B", 1.6),
        X => ("X", 1.6),
        Y => ("Y", 1.6),
        LB => ("LB", 1.25),
        RB => ("RB", 1.25),
        LT => ("LT", 1.25),
        RT => ("RT", 1.25),
        L3 => ("L3", 1.1),
        R3 => ("R3", 1.1),
        Start => return vec![[-7., -5., 7., -5.], [-7., 0., 7., 0.], [-7., 5., 7., 5.]],
        Back => {
            return vec![
                [-8., -2., 3., -2.],
                [3., -2., 3., 6.],
                [3., 6., -8., 6.],
                [-8., 6., -8., -2.],
                [-3., -6., 8., -6.],
                [8., -6., 8., 2.],
            ]
        }
        Up | Down | Left | Right => {
            let (dx, dy) = match b.control {
                Up => (0., -1.),
                Down => (0., 1.),
                Left => (-1., 0.),
                _ => (1., 0.),
            };
            return [-5., 5.]
                .map(|s| [dx * 3., dy * 3., -dx * 2. + dy * s, -dy * 2. - dx * s])
                .to_vec();
        }
        Move | Look => return Vec::new(),
    };
    let mut out = Vec::new();
    for (i, ch) in label.chars().enumerate() {
        let origin = 9.5 * (i as f32 - (label.len() - 1) as f32 * 0.5);
        for path in glyph(ch).split_whitespace() {
            for p in path.as_bytes().windows(4).step_by(2) {
                let x = |v: u8| (origin + (v - b'0') as f32 - 3.) * size;
                let y = |v: u8| ((v - b'0') as f32 - 4.) * size;
                out.push([x(p[0]), y(p[1]), x(p[2]), y(p[3])]);
            }
        }
    }
    out
}

fn stroke(x: f32, y: f32, [a, b, c, d]: Line) -> f32 {
    let (dx, dy) = (c - a, d - b);
    let t = (((x - a) * dx + (y - b) * dy) / (dx * dx + dy * dy)).clamp(0., 1.);
    (x - a - t * dx).hypot(y - b - t * dy)
}

fn tile(i: usize) -> (u32, u32) {
    (i as u32 % 5 * TILE, i as u32 / 5 * TILE)
}
fn extent(b: Button) -> f32 {
    b.half_width.max(b.half_height) + 1.
}
fn knob() -> Button {
    Button {
        control: Move,
        x: 0.,
        y: 0.,
        half_width: 17.,
        half_height: 17.,
        corner: 17.,
        unit: 1.,
    }
}

fn cross() -> Button {
    Button {
        half_width: 43.,
        half_height: 14.,
        corner: 6.,
        ..knob()
    }
}

pub(crate) fn image() -> (u32, u32, Vec<u8>) {
    let mut pixels = vec![0; (W * H * 8) as usize];
    // Always rasterize at unit size. Custom sizes are applied to the quads only.
    for (i, b) in buttons(&Layout::default(), 480., 360.)
        .into_iter()
        .chain([knob(), cross()])
        .enumerate()
    {
        let (u, v) = tile(i);
        let px = 2. * extent(b) / TILE as f32;
        let cover = |distance: f32| (0.5 - distance / px).clamp(0., 1.);
        let icon = lines(b);
        let stick = i < 2;
        let weight = match b.control {
            A | B | X | Y => 1.15,
            Up | Down | Left | Right => 1.4,
            _ => 0.9,
        };
        for row in 0..TILE {
            let y = (row as f32 + 0.5) * px - extent(b);
            for col in 0..TILE {
                let x = (col as f32 + 0.5) * px - extent(b);
                let d = if i == CROSS {
                    b.distance(x, y).min(b.distance(y, x))
                } else {
                    b.distance(x, y)
                };
                let base = ((v + row) * W + u + col) as usize * 4 + 3;
                let rim = cover(d) - cover(d + 1.0);
                let mut ink = rim
                    * match b.control {
                        Up | Down | Left | Right => 0.,
                        _ if stick => 0.5,
                        _ => 0.72,
                    };
                if stick && d > -6. && d < -2. && x.abs().min(y.abs()) < 1. {
                    ink = 0.95;
                }
                if i == KNOB {
                    ink = ink.max(cover(d + 3.) * 0.34);
                }
                for &line in &icon {
                    ink = ink.max(cover(stroke(x, y, line) - weight));
                }
                pixels[base] = (255. * cover(d)) as u8;
                pixels[base + (W * H * 4) as usize] = (255. * ink) as u8;
            }
        }
    }
    (W, H * 2, pixels)
}

/// Coordinates for the shared alpha-mask pipeline. Draw plates before their ink.
pub(crate) fn quads(size: (u32, u32), menu: bool, feedback: Feedback) -> Vec<u8> {
    let (w, h) = (size.0 as f32, size.1 as f32);
    let mut bytes = Vec::with_capacity(MAX_QUADS * 48);
    static STRENGTH: std::sync::LazyLock<f32> = std::sync::LazyLock::new(|| {
        std::env::var("NV_ANDROID_TOUCH_OPACITY")
            .ok()
            .and_then(|s| s.parse::<u8>().ok())
            .filter(|&n| n <= 100)
            .unwrap_or(100) as f32
            / 100.
    });
    let opacity = if menu { 0.58 } else { 0.85 };
    layers(
        &layout(w, h),
        (w, h),
        menu,
        opacity,
        feedback,
        |[u, v], x, y, radius, mut colour| {
            // Include the pressed highlights and stick bases, not just idle ink.
            colour[3] *= *STRENGTH;
            let rect = [
                2. * (x - radius) / w - 1.,
                1. - 2. * (y + radius) / h,
                4. * radius / w,
                4. * radius / h,
            ];
            let uv = [
                u as f32 / W as f32,
                v as f32 / (2 * H) as f32,
                TILE as f32 / W as f32,
                TILE as f32 / (2 * H) as f32,
            ];
            for f in rect.into_iter().chain(uv).chain(colour) {
                bytes.extend(f.to_le_bytes());
            }
        },
    );
    bytes
}

/// The launcher draws these same atlas tiles on a Canvas, without loading wgpu.
pub(crate) fn layers(
    buttons: &[Button; COUNT],
    (w, h): (f32, f32),
    menu: bool,
    opacity: f32,
    feedback: Feedback,
    mut emit: impl FnMut([u32; 2], f32, f32, f32, [f32; 4]),
) {
    let mut draw = |i, x, y, radius, layer, colour| {
        let (u, v) = tile(i);
        emit([u, v + H * layer], x, y, radius, colour);
    };
    for layer in 0..2 {
        let plate = [0.075, 0.052, 0.029, 0.46 * opacity];
        let amber = [1., 0.82, 0.49, opacity];
        draw(
            CROSS,
            buttons[Up as usize].x,
            buttons[Left as usize].y,
            extent(cross()) * buttons[Up as usize].unit,
            layer,
            if layer == 0 { plate } else { amber },
        );
        for (i, b) in buttons.iter().enumerate() {
            let s = b.unit;
            let active = feedback.pressed & (1 << i) != 0;
            if b.control == Look && !menu {
                continue;
            }
            let mut x = b.x;
            let mut y = b.y;
            let stick = matches!(b.control, Move | Look);
            let mut offset = [0., 0.];
            if stick {
                if let Some([cx, cy, dx, dy]) = feedback.sticks[i] {
                    x = cx * w;
                    y = cy * h;
                    let travel = b.half_width - 17. * s;
                    offset = [dx * travel, -dy * travel];
                }
            }
            let colour = match (layer, active) {
                (0, true) => [0.87, 0.49, 0.11, 0.72],
                (0, false) if matches!(b.control, Up | Down | Left | Right) => continue,
                (0, false) => plate,
                (_, true) => [1., 0.96, 0.78, 1.],
                (_, false) => amber,
            };
            let radius = b.half_width.max(b.half_height) + s;
            let base = if stick && layer == 0 {
                [0.075, 0.052, 0.029, 0.25]
            } else {
                colour
            };
            draw(i, x, y, radius, layer, base);
            if stick {
                draw(
                    KNOB,
                    x + offset[0],
                    y + offset[1],
                    extent(knob()) * s,
                    layer,
                    colour,
                );
            }
        }
    }
}

#[test]
fn atlas_and_draws_fit_the_overlay_buffers() {
    let (w, h, bytes) = image();
    assert_eq!(bytes.len(), (w * h * 4) as usize);
    for i in 0..=CROSS {
        let (u, v) = tile(i);
        for layer in [0, H] {
            assert!((v..v + TILE).any(
                |y| (u..u + TILE).any(|x| bytes[(((y + layer) * w + x) * 4 + 3) as usize] > 0)
            ));
        }
    }
    for menu in [true, false] {
        let data = quads(
            (2772, 1280),
            menu,
            Feedback {
                pressed: u32::MAX,
                ..Default::default()
            },
        );
        assert_eq!(
            data.len(),
            48 * if menu { MAX_QUADS } else { MAX_QUADS - 4 }
        );
    }
}

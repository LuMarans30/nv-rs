//! Android's touch layout, shared by the hit test and by the presentation overlay.

#[cfg(target_os = "android")]
use std::sync::atomic::{AtomicBool, Ordering};

#[cfg(target_os = "android")]
static VISIBLE: AtomicBool = AtomicBool::new(false);

#[cfg(target_os = "android")]
pub fn set_visible(on: bool) {
    VISIBLE.store(on, Ordering::Relaxed);
}

#[cfg(target_os = "android")]
pub(crate) fn visible() -> bool {
    VISIBLE.load(Ordering::Relaxed)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Control {
    Move,
    Look,
    A,
    B,
    X,
    Y,
    Up,
    Down,
    Left,
    Right,
    LB,
    RB,
    LT,
    RT,
    L3,
    R3,
    Back,
    Start,
}

#[derive(Clone, Copy, Debug)]
pub struct Circle {
    pub control: Control,
    pub label: &'static str,
    pub x: f32,
    pub y: f32,
    pub radius: f32,
}

impl Circle {
    pub fn hit(self, x: f32, y: f32) -> bool {
        (x - self.x).hypot(y - self.y) <= self.radius
    }
}

pub const COUNT: usize = 18;

/// The nominal view is 360 units high in landscape. Scale down on narrow/portrait surfaces so
/// controls don't overlap. Leave the middle mostly free for the world and direct menu taps.
pub fn layout(width: f32, height: f32) -> [Circle; COUNT] {
    use Control::*;
    let scale = (height / 360.0).min(width / 480.0);
    let l = |control, label, x, from_bottom, r| Circle {
        control,
        label,
        x: x * scale,
        y: height - from_bottom * scale,
        radius: r * scale,
    };
    let r = |control, label, x, from_bottom, radius| Circle {
        x: width - x * scale,
        ..l(control, label, x, from_bottom, radius)
    };
    [
        l(Move, "MOVE", 79.0, 71.0, 45.0),
        r(Look, "LOOK", 111.0, 71.0, 45.0),
        r(A, "A", 45.0, 123.0, 20.0),
        r(B, "B", 22.0, 156.0, 18.0),
        r(X, "X", 79.0, 156.0, 19.0),
        r(Y, "Y", 50.0, 189.0, 20.0),
        l(Up, "^", 71.0, 204.0, 15.0),
        l(Down, "v", 71.0, 142.0, 15.0),
        l(Left, "<", 40.0, 173.0, 15.0),
        l(Right, ">", 102.0, 173.0, 15.0),
        l(LB, "LB", 104.0, 261.0, 20.0),
        r(RB, "RB", 105.0, 231.0, 20.0),
        l(LT, "LT", 51.0, 261.0, 22.0),
        r(RT, "RT", 51.0, 245.0, 23.0),
        l(L3, "L3", 151.0, 39.0, 18.0),
        r(R3, "R3", 37.0, 39.0, 18.0),
        l(Back, "BACK", 189.0, 326.0, 22.0),
        r(Start, "START", 189.0, 326.0, 24.0),
    ]
}

/// Two halves of a BGRA atlas (dark plates, then pale borders and labels). Built on resize only.
#[cfg(target_os = "android")]
pub(crate) fn image(size: (u32, u32)) -> (u32, u32, Vec<u8>) {
    let height = 360;
    let width = ((f64::from(size.0) / f64::from(size.1)) * f64::from(height))
        .round()
        .clamp(1.0, 1440.0) as u32;
    let mut px = vec![0; (width * height * 8) as usize];
    let index = |x, y| ((y * width + x) * 4) as usize + 3;
    for c in layout(width as f32, height as f32) {
        for y in
            (c.y - c.radius).floor().max(0.0) as u32..((c.y + c.radius).ceil() as u32).min(height)
        {
            for x in (c.x - c.radius).floor().max(0.0) as u32
                ..((c.x + c.radius).ceil() as u32).min(width)
            {
                let dist = (x as f32 + 0.5 - c.x).hypot(y as f32 + 0.5 - c.y);
                let cover = (c.radius - dist + 0.5).clamp(0.0, 1.0);
                px[index(x, y)] = (118.0 * cover) as u8;
                if dist >= c.radius - 1.5 {
                    px[index(x, y + height)] = (166.0 * cover) as u8;
                }
            }
        }
        let glyph = if c.radius < 30.0 && c.label.len() > 2 {
            8
        } else {
            15
        };
        if let Some((w, h, text)) = crate::loading::text_image(c.label, glyph, ("Consolas", 700)) {
            let x0 = (c.x - w as f32 * 0.5).round().max(0.0) as u32;
            let y0 = (c.y - h as f32 * 0.5).round().max(0.0) as u32;
            for y in 0..h.min(height - y0) {
                for x in 0..w.min(width - x0) {
                    let a = text[((y * w + x) * 4 + 3) as usize];
                    let dst = &mut px[index(x0 + x, y0 + y + height)];
                    *dst = (*dst).max(a);
                }
            }
        }
    }
    (width, height * 2, px)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn controls_are_in_bounds_and_disjoint() {
        for (w, h) in [
            (2772.0, 1280.0),
            (1920.0, 1080.0),
            (700.0, 500.0),
            (500.0, 700.0),
        ] {
            let circles = layout(w, h);
            for (i, c) in circles.iter().enumerate() {
                assert!(c.x >= c.radius && c.x + c.radius <= w);
                assert!(c.y >= c.radius && c.y + c.radius <= h);
                assert!(!c.hit(w * 0.5, h * 0.5));
                for b in &circles[..i] {
                    assert!(
                        (c.x - b.x).hypot(c.y - b.y) >= c.radius + b.radius,
                        "{:?} and {:?} overlap",
                        c.control,
                        b.control
                    );
                }
            }
        }
    }
}

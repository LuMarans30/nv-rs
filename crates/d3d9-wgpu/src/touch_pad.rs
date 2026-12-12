//! Android touch controls. The renderer and hit test use the same landscape coordinates.

use std::sync::atomic::{AtomicBool, Ordering};

#[cfg(target_os = "android")]
static VISIBLE: AtomicBool = AtomicBool::new(false);
// Until the interface manager exists, leave the screen available for taps.
static MENU: AtomicBool = AtomicBool::new(true);

#[cfg(target_os = "android")]
pub fn set_visible(on: bool) {
    VISIBLE.store(on, Ordering::Relaxed);
}

#[cfg(target_os = "android")]
pub(crate) fn visible() -> bool {
    VISIBLE.load(Ordering::Relaxed)
}

pub fn set_menu(menu: bool) {
    MENU.store(menu, Ordering::Relaxed);
}

pub fn menu() -> bool {
    MENU.load(Ordering::Relaxed)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
#[repr(usize)]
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

pub const COUNT: usize = Control::Start as usize + 1;

#[derive(Clone, Copy, Debug)]
pub struct Button {
    pub control: Control,
    pub x: f32,
    pub y: f32,
    pub half_width: f32,
    pub half_height: f32,
    corner: f32,
}

impl Button {
    // Signed distance to a rounded rectangle (including a circle).
    fn distance(self, x: f32, y: f32) -> f32 {
        let dx = x.abs() - self.half_width + self.corner;
        let dy = y.abs() - self.half_height + self.corner;
        dx.max(0.0).hypot(dy.max(0.0)) + dx.max(dy).min(0.0) - self.corner
    }
}

pub fn scale(width: f32, height: f32) -> f32 {
    (height / 360.0).min(width / 480.0)
}

/// Inset side controls from gesture edges; keep the centre free for menu targets.
pub fn layout(width: f32, height: f32) -> [Button; COUNT] {
    use Control::*;
    let s = scale(width, height);
    let w = width / s;
    let h = height / s;
    let button = |control, x: f32, y: f32, a: f32, b: f32, r: f32| Button {
        control,
        x: x * s,
        y: y * s,
        half_width: a * s,
        half_height: b * s,
        corner: r * s,
    };
    let round = |c, x, y, r| button(c, x, y, r, r, r);
    let arm = |c, x, y| button(c, x, y, 13.5, 13.5, 4.0);
    let shoulder = |c, x, y| button(c, x, y, 26.0, 15.0, 8.0);
    [
        round(Move, 81.0, h - 75.0, 43.0),
        round(Look, w - 143.0, h - 67.0, 40.0),
        round(A, w - 69.0, h - 89.0, 21.0),
        round(B, w - 30.0, h - 129.0, 18.0),
        round(X, w - 108.0, h - 129.0, 18.0),
        round(Y, w - 69.0, h - 169.0, 18.0),
        arm(Up, 68.0, h - 207.0),
        arm(Down, 68.0, h - 149.0),
        arm(Left, 39.0, h - 178.0),
        arm(Right, 97.0, h - 178.0),
        // Triggers (L2/R2) sit above the bumpers (L1/R1) on each side.
        shoulder(LB, 51.0, 77.0),
        shoulder(RB, w - 51.0, 77.0),
        shoulder(LT, 119.0, 55.0),
        shoulder(RT, w - 119.0, 55.0),
        button(L3, 157.0, h - 35.0, 19.0, 14.0, 10.0),
        button(R3, w - 49.0, h - 35.0, 19.0, 14.0, 10.0),
        button(Back, w * 0.5 - 29.0, 26.0, 21.0, 13.0, 7.0),
        button(Start, w * 0.5 + 29.0, 26.0, 21.0, 13.0, 7.0),
    ]
}

/// The nearest padded button wins over a gesture, even at the edge of its artwork.
pub fn hit(size: (u32, u32), x: f32, y: f32, menu: bool) -> Option<Control> {
    use Control::*;
    let (w, h) = (size.0 as f32, size.1 as f32);
    let s = scale(w, h);
    // A sliding thumb can change direction through the cross without lifting.
    let dx = x / s - 68.;
    let dy = (y - h) / s + 178.;
    if dx.abs().max(dy.abs()) <= 16. && dx.abs().max(dy.abs()) >= 3. {
        return Some(if dx.abs() > dy.abs() {
            if dx < 0. {
                Left
            } else {
                Right
            }
        } else if dy < 0. {
            Up
        } else {
            Down
        });
    }
    let mut closest = None;
    let mut best = 6.0 * s;
    for b in layout(w, h) {
        if !menu && matches!(b.control, Move | Look) {
            continue;
        }
        let d = b.distance(x - b.x, y - b.y);
        if d < best {
            best = d;
            closest = Some(b.control);
        }
    }
    if menu || closest.is_some() {
        return closest;
    }
    if x < w * 0.42 && y > h - 143.0 * s {
        Some(Move)
    } else if x >= w * 0.5 {
        Some(Look)
    } else {
        None
    }
}

/// One small snapshot shared between the Android event thread and presentation.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Feedback {
    pub pressed: u32,
    /// Normalized centre and stick deflection, so render and input resolutions can differ.
    pub sticks: [Option<[f32; 4]>; 2],
}

#[cfg(target_os = "android")]
pub(crate) static FEEDBACK: std::sync::Mutex<Feedback> = std::sync::Mutex::new(Feedback {
    pressed: 0,
    sticks: [None; 2],
});

#[cfg(target_os = "android")]
pub fn update(feedback: Feedback) {
    *FEEDBACK.lock().unwrap() = feedback;
}

#[cfg(any(target_os = "android", test))]
mod artwork;
#[cfg(target_os = "android")]
pub(crate) use artwork::{image, quads, MAX_QUADS};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn targets_match_their_art_and_leave_menu_centre_free() {
        for size in [
            (2772, 1280),
            (1920, 1080),
            (700, 500),
            (480, 360),
            (500, 700),
        ] {
            let (w, h) = (size.0 as f32, size.1 as f32);
            let buttons = layout(w, h);
            for (i, b) in buttons.iter().enumerate() {
                assert_eq!(i, b.control as usize);
                assert!(b.x >= b.half_width && b.x + b.half_width <= w);
                assert!(b.y >= b.half_height && b.y + b.half_height <= h);
                for other in &buttons[..i] {
                    assert!(
                        (b.x - other.x).abs() >= b.half_width + other.half_width
                            || (b.y - other.y).abs() >= b.half_height + other.half_height,
                        "{:?} {:?}",
                        b.control,
                        other.control
                    );
                }
                for menu in [true, false] {
                    assert_eq!(hit(size, b.x, b.y, menu), Some(b.control));
                }
            }
            assert_eq!(hit(size, w * 0.5, h * 0.5, true), None);
            assert_eq!(hit(size, w * 0.65, h * 0.5, false), Some(Control::Look));
        }
    }
}

//! Android keeps the full surface for the pad but fits the game inside it.
use std::sync::atomic::{AtomicU32, Ordering};

// The event thread can have a different pixel size than the swap chain.
static ASPECT: AtomicU32 = AtomicU32::new(0);

fn fit(aspect: f32, w: f32, h: f32) -> [f32; 4] {
    if aspect <= 0. || w <= 0. || h <= 0. {
        return [0., 0., w, h];
    }
    let x = ((w - h * aspect) * 0.5).max(0.).round();
    let y = ((h - w / aspect) * 0.5).max(0.).round();
    [x, y, w - x, h - y]
}

pub(crate) fn present(size: (u32, u32), w: u32, h: u32) -> [f32; 4] {
    let aspect = size.0 as f32 / size.1.max(1) as f32;
    ASPECT.store(aspect.to_bits(), Ordering::Relaxed);
    fit(aspect, w as f32, h as f32)
}

/// Unclamped so that a new press in a black bar can be ignored without losing releases.
pub fn pointer(at: (f64, f64), size: (f64, f64)) -> [f64; 2] {
    pointer_in_eye(at, size, None)
}

/// During a drag, stay in the half where the press began. The input layer
/// clamps out-of-range coordinates to that eye's edge, including on release.
pub fn pointer_in_eye(
    (x, y): (f64, f64),
    (w, h): (f64, f64),
    right_half: Option<bool>,
) -> [f64; 2] {
    let aspect = f32::from_bits(ASPECT.load(Ordering::Relaxed));
    let [l, t, r, b] = fit(aspect, w as f32, h as f32).map(f64::from);
    let uv = [(x - l) / (r - l).max(1.), (y - t) / (b - t).max(1.)];
    if crate::stereo::requested().is_some_and(|s| s.paired()) {
        paired_pointer(uv, right_half)
    } else {
        uv
    }
}

/// Inverse of stereo.wgsl's paired_uv. Do not wrap taps in the side bars.
fn paired_pointer([x, y]: [f64; 2], right_half: Option<bool>) -> [f64; 2] {
    let offset = if right_half.unwrap_or(x >= 0.5) {
        1.
    } else {
        0.
    };
    [x * 2. - offset, y * 2. - 0.5]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stereo_pointer_matches_both_eyes_and_excludes_bars() {
        let tap = |uv| paired_pointer(uv, None);
        assert_eq!(tap([0.125, 0.375]), [0.25, 0.25]);
        assert_eq!(tap([0.625, 0.375]), [0.25, 0.25]);
        assert!(tap([-0.01, 0.5])[0] < 0.);
        assert!(tap([1.01, 0.5])[0] > 1.);
        assert!(tap([0.25, 0.24])[1] < 0.);
        assert!(tap([0.75, 0.76])[1] > 1.);
    }

    #[test]
    fn stereo_drag_stays_in_the_starting_eye_across_the_seam() {
        let drag = |right, x| paired_pointer([x, 0.5], Some(right))[0].clamp(0., 1.);
        assert_eq!(drag(false, 0.5), 1.);
        assert_eq!(drag(false, 0.75), 1.);
        assert_eq!(drag(false, 0.375), 0.75);
        assert_eq!(drag(true, 0.25), 0.);
        assert_eq!(drag(true, 0.625), 0.25);
    }

    #[test]
    fn game_and_pointer_share_the_centered_picture() {
        assert_eq!(present((1280, 720), 2400, 1080), [240., 0., 2160., 1080.]);
        assert_eq!(pointer((120., 0.), (1200., 540.)), [0., 0.]);
        assert_eq!(pointer((1080., 540.), (1200., 540.)), [1., 1.]);
        assert!(pointer((100., 270.), (1200., 540.))[0] < 0.);
        assert_eq!(present((1280, 720), 1600, 1200), [0., 150., 1600., 1050.]);
        assert_eq!(pointer((800., 600.), (1600., 1200.)), [0.5, 0.5]);
        assert_eq!(present((1800, 810), 2400, 1080), [0., 0., 2400., 1080.]);
    }
}

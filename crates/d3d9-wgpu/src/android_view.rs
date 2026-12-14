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
pub fn pointer((x, y): (f64, f64), (w, h): (f64, f64)) -> [f64; 2] {
    let aspect = f32::from_bits(ASPECT.load(Ordering::Relaxed));
    let [l, t, r, b] = fit(aspect, w as f32, h as f32).map(f64::from);
    [(x - l) / (r - l).max(1.), (y - t) / (b - t).max(1.)]
}

#[cfg(test)]
mod tests {
    use super::*;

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

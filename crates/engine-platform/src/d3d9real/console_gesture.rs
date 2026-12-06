//! A hidden double tap just below the top edge of the game surface. Android delivers both
//! screen taps and primary cursor clicks through winit's touch path.

use std::time::{Duration, Instant};
use winit::dpi::PhysicalPosition;
use winit::event::{DeviceId, Touch, TouchPhase};

const MAX_HOLD: Duration = Duration::from_millis(250);
const MAX_GAP: Duration = Duration::from_millis(350);

type Point = PhysicalPosition<f64>;

struct Press {
    id: (DeviceId, u64),
    start: Point,
    time: Instant,
    valid: bool,
}

struct Tap {
    device: DeviceId,
    at: Point,
    time: Instant,
}

#[derive(Default)]
pub(super) struct ConsoleGesture {
    press: Option<Press>,
    previous: Option<Tap>,
}

#[derive(Debug, PartialEq, Eq)]
pub(super) enum Gesture {
    Ignore,
    Consume,
    Toggle,
}

impl ConsoleGesture {
    pub(super) fn event(&mut self, touch: &Touch, (w, h): (u32, u32), now: Instant) -> Gesture {
        if w == 0 || h == 0 {
            *self = Self::default();
            return Gesture::Ignore;
        }
        let (w, h) = (f64::from(w), f64::from(h));
        // Match the virtual pad's scale, keeping the gesture between its Back and Start circles.
        let scale = (h / 360.0).min(w / 480.0);
        let at = touch.location;
        let in_zone =
            (at.x - w * 0.5).abs() <= 24.0 * scale && (12.0 * scale..=56.0 * scale).contains(&at.y);
        let id = (touch.device_id, touch.id);
        if touch.phase == TouchPhase::Started {
            if !in_zone {
                self.previous = None;
                return Gesture::Ignore;
            }
            // Reserve the entire tap so the gesture can't also click a menu or fire a weapon.
            if let Some(press) = &mut self.press {
                press.valid = false;
                self.previous = None;
            } else {
                self.press = Some(Press {
                    id,
                    start: at,
                    time: now,
                    valid: true,
                });
            }
            return Gesture::Consume;
        }
        let Some(press) = self.press.as_mut().filter(|press| press.id == id) else {
            return Gesture::Ignore;
        };
        press.valid &= in_zone && distance(at, press.start) <= 12.0 * scale;
        if touch.phase == TouchPhase::Moved {
            return Gesture::Consume;
        }
        let completed =
            touch.phase == TouchPhase::Ended && press.valid && now - press.time <= MAX_HOLD;
        self.press = None;
        let previous = self.previous.take();
        if !completed {
            return Gesture::Consume;
        }
        if previous.is_some_and(|tap| {
            tap.device == touch.device_id
                && now - tap.time <= MAX_GAP
                && distance(at, tap.at) <= 24.0 * scale
        }) {
            return Gesture::Toggle;
        }
        self.previous = Some(Tap {
            device: touch.device_id,
            at,
            time: now,
        });
        Gesture::Consume
    }
}

fn distance(a: Point, b: Point) -> f64 {
    (a.x - b.x).hypot(a.y - b.y)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn touch(phase: TouchPhase, x: f64, y: f64) -> Touch {
        Touch {
            phase,
            location: Point::new(x, y),
            device_id: DeviceId::dummy(),
            id: 0,
            force: None,
        }
    }

    #[test]
    fn two_quick_taps_toggle_once_without_leaking_clicks() {
        let start = Instant::now();
        let mut gesture = ConsoleGesture::default();
        for (i, phase) in [TouchPhase::Started, TouchPhase::Ended]
            .into_iter()
            .cycle()
            .take(6)
            .enumerate()
        {
            let at = start + Duration::from_millis(i as u64 * 70);
            let expected = if i == 3 {
                Gesture::Toggle
            } else {
                Gesture::Consume
            };
            assert_eq!(
                gesture.event(&touch(phase, 400.0, 30.0), (800, 360), at),
                expected
            );
        }
    }

    #[test]
    fn slow_pairs_and_drags_do_not_toggle() {
        let start = Instant::now();
        let mut gesture = ConsoleGesture::default();
        for (ms, phase, y) in [
            (0, TouchPhase::Started, 30.0),
            (50, TouchPhase::Ended, 30.0),
            (475, TouchPhase::Started, 30.0),
            (525, TouchPhase::Ended, 30.0),
            (600, TouchPhase::Started, 30.0),
            (650, TouchPhase::Moved, 100.0),
            (700, TouchPhase::Ended, 30.0),
        ] {
            assert_eq!(
                gesture.event(
                    &touch(phase, 400.0, y),
                    (800, 360),
                    start + Duration::from_millis(ms)
                ),
                Gesture::Consume
            );
        }
        assert_eq!(
            gesture.event(&touch(TouchPhase::Started, 50.0, 30.0), (800, 360), start),
            Gesture::Ignore
        );
    }
}

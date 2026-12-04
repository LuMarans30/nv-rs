//! Touch-pad fingers own the control they started on, including while sliding outside it.

use super::{axis_unit, Controls};
use d3d9_wgpu::touch_pad::{layout, Circle, Control, COUNT};
use winit::event::{DeviceId, Touch, TouchPhase};

type Id = (DeviceId, u64);

#[derive(Clone, Copy)]
struct Finger {
    id: Id,
    sampled: bool,
    axes: (i16, i16),
}

#[derive(Default)]
pub(super) struct TouchPad {
    fingers: [Option<Finger>; COUNT],
    // A quick down/up between game polls must still be visible on the next poll.
    taps: [bool; COUNT],
    last: Controls,
    packet: u32,
}

impl TouchPad {
    pub(super) fn clear(&mut self) {
        self.fingers.fill(None);
        self.taps.fill(false);
    }

    pub(super) fn event(&mut self, touch: &Touch, (w, h): (u32, u32)) -> bool {
        if w == 0 || h == 0 {
            self.clear();
            return false;
        }
        let id = (touch.device_id, touch.id);
        let (x, y) = (touch.location.x as f32, touch.location.y as f32);
        let circles = layout(w as f32, h as f32);
        if touch.phase == TouchPhase::Started {
            let Some(i) = circles.iter().position(|c| c.hit(x, y)) else {
                return false;
            };
            if self.fingers[i].is_none() {
                self.fingers[i] = Some(Finger {
                    id,
                    sampled: false,
                    axes: axes(circles[i], x, y),
                });
            }
            return true;
        }
        let Some(i) = self
            .fingers
            .iter()
            .position(|f| f.is_some_and(|f| f.id == id))
        else {
            return false;
        };
        if touch.phase == TouchPhase::Moved {
            self.fingers[i].as_mut().unwrap().axes = axes(circles[i], x, y);
        } else {
            let sampled = self.fingers[i].take().unwrap().sampled;
            self.taps[i] |= !sampled
                && touch.phase == TouchPhase::Ended
                && !matches!(circles[i].control, Control::Move | Control::Look);
        }
        true
    }

    pub(super) fn state(&mut self) -> [u8; 16] {
        use Control::*;
        let mut c = Controls::default();
        for (i, circle) in layout(480.0, 360.0).iter().enumerate() {
            let f = self.fingers[i].as_mut();
            let on = f.is_some() || self.taps[i];
            let axes = f
                .map(|f| {
                    f.sampled = true;
                    f.axes
                })
                .unwrap_or_default();
            match circle.control {
                Move => (c.left_x, c.left_y) = axes,
                Look => (c.right_x, c.right_y) = axes,
                A => c.south = on,
                B => c.east = on,
                X => c.west = on,
                Y => c.north = on,
                Up => c.up = on,
                Down => c.down = on,
                Left => c.left = on,
                Right => c.right = on,
                LB => c.left_shoulder = on,
                RB => c.right_shoulder = on,
                LT => c.left_trigger = u8::from(on) * 255,
                RT => c.right_trigger = u8::from(on) * 255,
                L3 => c.left_stick = on,
                R3 => c.right_stick = on,
                Back => c.back = on,
                Start => c.start = on,
            }
        }
        self.taps.fill(false);
        if c != self.last {
            self.last = c;
            self.packet = self.packet.wrapping_add(1);
        }
        c.state(self.packet).to_bytes()
    }
}

fn axes(c: Circle, x: f32, y: f32) -> (i16, i16) {
    let (x, y) = (x - c.x, c.y - y);
    let scale = c.radius.max(x.hypot(y));
    (axis_unit(x / scale), axis_unit(y / scale))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::xinput::{buttons, PadState};
    use winit::dpi::PhysicalPosition;

    #[test]
    fn touches_keep_ownership_and_a_short_tap_is_polled_once() {
        let mut pad = TouchPad::default();
        let size = (2772, 1280);
        let circle = |which| {
            layout(size.0 as f32, size.1 as f32)
                .into_iter()
                .find(|c| c.control == which)
                .unwrap()
        };
        let device_id = DeviceId::dummy();
        let touch = |id, phase, x: f32, y: f32| Touch {
            id,
            phase,
            device_id,
            location: PhysicalPosition::new(x.into(), y.into()),
            force: None,
        };
        let a = circle(Control::A);
        let stick = circle(Control::Move);
        assert!(!pad.event(&touch(3, TouchPhase::Started, 1200.0, 680.0), size));
        assert!(pad.event(&touch(0, TouchPhase::Started, stick.x, stick.y), size));
        assert!(pad.event(&touch(1, TouchPhase::Started, a.x, a.y), size));
        assert!(pad.event(&touch(0, TouchPhase::Moved, stick.x, stick.y - 500.0), size));
        assert!(pad.event(&touch(1, TouchPhase::Ended, a.x, a.y), size));
        // Cancelling a second finger on the same button must not eat the completed tap.
        assert!(pad.event(&touch(2, TouchPhase::Started, a.x, a.y), size));
        assert!(pad.event(&touch(2, TouchPhase::Cancelled, a.x, a.y), size));
        let both = PadState::from_bytes(&pad.state());
        assert_eq!((both.buttons, both.thumb_ly), (buttons::A, i16::MAX));
        let held = PadState::from_bytes(&pad.state());
        assert_eq!((held.buttons, held.thumb_ly), (0, i16::MAX));
        assert!(pad.event(&touch(0, TouchPhase::Cancelled, stick.x, stick.y), size));
        assert_eq!(PadState::from_bytes(&pad.state()).thumb_ly, 0);
        assert!(pad.event(&touch(1, TouchPhase::Started, a.x, a.y), size));
        pad.clear();
        assert_eq!(PadState::from_bytes(&pad.state()).buttons, 0);
    }
}

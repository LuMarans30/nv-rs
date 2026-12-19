//! A finger keeps its original control until lift. Only D-pad directions slide into
//! one another. Gameplay gestures never capture the centre of an open menu.

use super::{axis_unit, Controls, TouchRoute};
use d3d9_wgpu::touch_pad::{self, hit, layout, scale, Control, Feedback, COUNT};
use std::time::Instant;
use winit::event::{DeviceId, Touch, TouchPhase};

type Id = (DeviceId, u64);

#[derive(Clone, Copy)]
struct Finger {
    id: Id,
    sampled: bool,
    origin: (f32, f32),
    axes: (f32, f32),
    swipe: bool,
}

/// Percentages sent once with Play by TouchLayoutActivity. Only the virtual pad uses them.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Tuning {
    horizontal: f32,
    vertical: f32,
    dead_zone: u8,
}

impl Default for Tuning {
    fn default() -> Self {
        #[cfg(target_os = "android")]
        if let Ok(text) = std::env::var("NV_ANDROID_TOUCH_TUNING") {
            return Self::parse(&text);
        }
        Self::parse("")
    }
}

impl Tuning {
    fn parse(text: &str) -> Self {
        let mut values = text.split(',').map(|s| s.parse::<u8>().ok());
        let mut percent = |min, max, fallback| {
            values
                .next()
                .flatten()
                .filter(|v| (min..=max).contains(v))
                .unwrap_or(fallback)
        };
        Self {
            horizontal: f32::from(percent(25, 250, 100)) / 100.,
            vertical: f32::from(percent(25, 250, 100)) / 100.,
            dead_zone: percent(0, 50, 24),
        }
    }

    fn movement_axis(self, axis: f32) -> f32 {
        // PlayerCharacter::Update already thresholds each axis at 7849/32767 (~24%).
        // Map the requested travel onto the game's usable range, not a second dead zone.
        // Leave the stock signal untouched at 24%, including any mod's own threshold.
        if self.dead_zone == 24 {
            return axis;
        }
        let start = f32::from(self.dead_zone) / 100.;
        // Even at 0%, don't amplify a rounding error in the normalized finger origin.
        if axis.abs() <= start || axis_unit(axis) == 0 {
            return 0.;
        }
        let stock = 7849. / 32767.;
        let travel = (axis.abs() - start) / (1. - start);
        (stock + travel * (1. - stock)).copysign(axis)
    }
}

#[derive(Default)]
pub(super) struct TouchPad {
    tuning: Tuning,
    fingers: [Option<Finger>; COUNT],
    gyro_finger: Option<Id>,
    // A quick down/up between game polls must still be visible on the next poll.
    taps: [bool; COUNT],
    look_delta: (f32, f32),
    // XInput can be polled several times per frame, including by menu code.
    // Keep the frame's actual travel independent of those stick queries.
    camera_delta: (f32, f32),
    last_poll: Option<Instant>,
    last: Controls,
    packet: u32,
}

fn direction(c: Control) -> bool {
    matches!(
        c,
        Control::Up | Control::Down | Control::Left | Control::Right
    )
}

fn stick(dx: f32, dy: f32, radius: f32) -> (f32, f32) {
    let divisor = radius.max(dx.hypot(dy));
    (dx / divisor, dy / divisor)
}

impl TouchPad {
    pub(super) fn clear(&mut self) {
        self.fingers.fill(None);
        self.gyro_finger = None;
        self.taps.fill(false);
        self.look_delta = (0., 0.);
        self.camera_delta = (0., 0.);
        self.last_poll = None;
        self.feedback();
    }

    fn feedback(&self) {
        #[cfg(target_os = "android")]
        touch_pad::update(self.snapshot());
    }

    fn snapshot(&self) -> Feedback {
        let mut frame = Feedback::default();
        for (i, finger) in self.fingers.iter().enumerate() {
            if let Some(f) = finger {
                frame.pressed |= 1 << i;
                if i < 2 && !f.swipe {
                    frame.sticks[i] = Some([f.origin.0, f.origin.1, f.axes.0, f.axes.1]);
                }
            }
        }
        frame
    }

    pub(super) fn event(&mut self, touch: &Touch, size: (u32, u32)) -> bool {
        let handled = self.handle(touch, size, touch_pad::menu());
        if handled {
            self.feedback();
        }
        handled
    }

    fn handle(&mut self, touch: &Touch, size: (u32, u32), menu: bool) -> bool {
        use Control::*;
        let (w, h) = (size.0 as f32, size.1 as f32);
        if w == 0. || h == 0. {
            self.clear();
            return false;
        }
        let id = (touch.device_id, touch.id);
        let (x, y) = (touch.location.x as f32, touch.location.y as f32);
        let s = scale(w, h);
        let buttons = layout(w, h);
        if touch.phase == TouchPhase::Started {
            let Some(control) = hit(size, x, y, menu) else {
                return false;
            };
            let i = control as usize;
            if self.fingers[i].is_none() {
                let b = buttons[i];
                let fixed = menu && matches!(control, Move | Look);
                let (cx, cy) = if fixed { (b.x, b.y) } else { (x, y) };
                self.fingers[i] = Some(Finger {
                    id,
                    sampled: false,
                    origin: (cx / w, cy / h),
                    axes: stick(x - cx, cy - y, b.half_width),
                    swipe: !menu && control == Look,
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
        let mut f = self.fingers[i].take().unwrap();
        let b = buttons[i];
        if f.swipe {
            // Sum movement between polls, not the distance from the initial press.
            if menu || touch.phase == TouchPhase::Cancelled {
                self.look_delta = (0., 0.);
                self.camera_delta = (0., 0.);
            } else {
                let dx = (x - f.origin.0 * w) / s;
                let dy = (y - f.origin.1 * h) / s;
                self.look_delta.0 += dx;
                self.look_delta.1 -= dy;
                self.camera_delta.0 += dx;
                self.camera_delta.1 += dy;
            }
            f.origin = (x / w, y / h);
        }
        if touch.phase == TouchPhase::Moved {
            if direction(b.control) {
                if let Some(next) = hit(size, x, y, menu).filter(|c| direction(*c)) {
                    if self.fingers[next as usize].is_none() {
                        self.fingers[next as usize] = Some(f);
                        return true;
                    }
                }
            } else if !f.swipe {
                f.axes = stick(x - f.origin.0 * w, f.origin.1 * h - y, b.half_width);
            }
            self.fingers[i] = Some(f);
        } else {
            self.taps[i] |=
                !f.sampled && touch.phase == TouchPhase::Ended && !matches!(b.control, Move | Look);
        }
        true
    }

    /// Hold Look with the software pad hidden. Do not feed this gesture into
    /// XInput or accumulate swipe travel while a controller owns the stick.
    pub(super) fn gyro_event(&mut self, touch: &Touch, size: (u32, u32), menu: bool) -> TouchRoute {
        let id = (touch.device_id, touch.id);
        if touch.phase == TouchPhase::Started
            && !menu
            && self.gyro_finger.is_none()
            && touch.location.x >= f64::from(size.0) * 0.5
        {
            self.gyro_finger = Some(id);
        }
        if self.gyro_finger != Some(id) {
            return TouchRoute::Pointer;
        }
        if matches!(touch.phase, TouchPhase::Ended | TouchPhase::Cancelled) {
            self.gyro_finger = None;
        }
        TouchRoute::Gyro
    }

    /// Use live finger ownership, not a queued tap or the most recent stick delta.
    /// A stationary Look finger keeps aiming; lifting or cancelling stops it.
    pub(super) fn gyro_active(&self, mode: crate::gyro::Activation) -> bool {
        use crate::gyro::Activation;
        match mode {
            Activation::Aim => self.fingers[Control::LT as usize].is_some(),
            Activation::Always => true,
            Activation::Look => {
                self.gyro_finger.is_some()
                    || self.fingers[Control::Look as usize].is_some_and(|f| f.swipe)
            }
        }
    }

    /// At 100%, a horizontal swipe of half the landscape view height turns 180 degrees.
    /// Pitch is gentler so small vertical deviations don't spoil a horizontal turn.
    pub(super) fn take_camera_turn(&mut self, menu: bool) -> Option<[f32; 2]> {
        let (dx, dy) = std::mem::take(&mut self.camera_delta);
        if menu || dx.hypot(dy) <= 0.15 {
            return None;
        }
        Some([
            (dx * self.tuning.horizontal).to_radians(),
            (dy * self.tuning.vertical * 0.6).to_radians(),
        ])
    }

    pub(super) fn state(&mut self) -> [u8; 16] {
        self.sample(Instant::now(), touch_pad::menu())
    }

    fn sample(&mut self, now: Instant, menu: bool) -> [u8; 16] {
        use Control::*;
        let mut c = Controls::default();
        let dt = self
            .last_poll
            .replace(now)
            .map_or(1. / 60., |t| now.duration_since(t).as_secs_f32())
            .clamp(1. / 120., 1. / 20.);
        let delta = std::mem::take(&mut self.look_delta);
        for (i, b) in layout(480., 360.).iter().enumerate() {
            let f = self.fingers[i].as_mut();
            let on = f.is_some() || self.taps[i];
            let axes = f
                .map(|f| {
                    f.sampled = true;
                    let axis = |v| {
                        if b.control == Move && !menu {
                            axis_unit(self.tuning.movement_axis(v))
                        } else {
                            axis_unit(v)
                        }
                    };
                    (axis(f.axes.0), axis(f.axes.1))
                })
                .unwrap_or_default();
            match b.control {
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
        // A swipe of one view height per second reaches full deflection. Compensate
        // for the game's right-stick dead zone, but ignore subpixel contact noise.
        if !menu && delta.0.hypot(delta.1) > 0.15 {
            let dx = delta.0 * self.tuning.horizontal;
            let dy = delta.1 * self.tuning.vertical;
            let length = dx.hypot(dy);
            let gain = (0.27 + 0.73 * (length / (360. * dt)).min(1.)) / length;
            c.right_x = axis_unit(dx * gain);
            c.right_y = axis_unit(dy * gain);
        }
        self.taps.fill(false);
        if c != self.last {
            self.last = c;
            self.packet = self.packet.wrapping_add(1);
        }
        c.state(self.packet).to_bytes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::xinput::{buttons, PadState};
    use winit::dpi::PhysicalPosition;
    use TouchPhase::*;

    fn touch(id: u64, phase: TouchPhase, x: f32, y: f32) -> Touch {
        Touch {
            id,
            phase,
            device_id: DeviceId::dummy(),
            location: PhysicalPosition::new(x.into(), y.into()),
            force: None,
        }
    }

    #[test]
    fn tuning_defaults_are_transparent_and_bad_fields_fall_back_independently() {
        let stock = Tuning::parse("100,100,24");
        assert_eq!(Tuning::parse(""), stock);
        assert_eq!(Tuning::parse("0,255,51"), stock);
        assert_eq!(Tuning::parse("NaN,125,-1"), Tuning::parse("100,125,24"));
        for v in [-1., -0.2, 0., 0.5, 1.] {
            assert_eq!(stock.movement_axis(v), v);
        }
    }

    #[test]
    fn gyro_hold_look_with_controller_ignores_menus_and_does_not_swipe() {
        use crate::gyro::Activation::Look;
        let mut pad = TouchPad::default();
        let size = (780, 360);
        use TouchRoute::{Gyro, Pointer};
        assert_eq!(
            pad.gyro_event(&touch(0, Started, 600., 100.), size, true),
            Pointer
        );
        assert_eq!(
            pad.gyro_event(&touch(0, Started, 100., 100.), size, false),
            Pointer
        );
        assert_eq!(
            pad.gyro_event(&touch(1, Started, 600., 100.), size, false),
            Gyro
        );
        assert_eq!(
            pad.gyro_event(&touch(1, Moved, 200., 100.), size, false),
            Gyro
        );
        assert!(pad.gyro_active(Look));
        assert_eq!(pad.take_camera_turn(false), None);
        assert_eq!(
            pad.gyro_event(&touch(1, Ended, 200., 100.), size, true),
            Gyro
        );
        assert!(!pad.gyro_active(Look));
    }

    #[test]
    fn gyro_activation_tracks_held_controls_not_taps_or_menu_sticks() {
        use crate::gyro::Activation::*;
        let mut pad = TouchPad::default();
        let size = (780, 360);
        let buttons = layout(780., 360.);
        let lt = buttons[Control::LT as usize];
        let look = buttons[Control::Look as usize];
        assert!(pad.gyro_active(Always));
        assert!(!pad.gyro_active(Aim));
        assert!(pad.handle(&touch(0, Started, lt.x, lt.y), size, false));
        assert!(pad.gyro_active(Aim));
        assert!(!pad.gyro_active(Look));
        assert!(pad.handle(&touch(1, Started, 450., 210.), size, false));
        assert!(pad.gyro_active(Look));
        assert!(pad.handle(&touch(0, Ended, lt.x, lt.y), size, false));
        assert!(!pad.gyro_active(Aim));
        pad.sample(Instant::now(), false);
        assert!(pad.gyro_active(Look));
        assert!(pad.handle(&touch(1, Cancelled, 450., 210.), size, false));
        assert!(!pad.gyro_active(Look));
        assert!(pad.handle(&touch(2, Started, look.x, look.y), size, true));
        assert!(!pad.gyro_active(Look));
    }

    #[test]
    fn swipe_gains_are_independent_and_do_not_change_menu_sticks() {
        let mut pad = TouchPad {
            tuning: Tuning::parse("200,50,45"),
            ..Default::default()
        };
        let size = (780, 360);
        pad.handle(&touch(0, Started, 400., 170.), size, false);
        pad.handle(&touch(0, Moved, 430., 150.), size, false);
        // The finger origin makes a pixel -> normalized -> pixel round trip.
        let [yaw, pitch] = pad.take_camera_turn(false).unwrap();
        assert!((yaw - 60f32.to_radians()).abs() < 0.00001);
        assert!((pitch + 6f32.to_radians()).abs() < 0.00001);
        pad.clear();
        for (i, b) in layout(780., 360.)[..2].iter().enumerate() {
            pad.handle(
                &touch(i as u64, Started, b.x + b.half_width * 0.25, b.y),
                size,
                true,
            );
        }
        let state = PadState::from_bytes(&pad.sample(Instant::now(), true));
        assert_eq!(
            (state.thumb_lx, state.thumb_rx),
            (axis_unit(0.25), axis_unit(0.25))
        );
    }

    #[test]
    fn move_dead_zone_can_be_lower_or_higher_than_the_game_threshold() {
        for setting in [0, 10, 40, 50] {
            let mut pad = TouchPad {
                tuning: Tuning::parse(&format!("100,100,{setting}")),
                ..Default::default()
            };
            let size = (780, 360);
            pad.handle(&touch(0, Started, 80., 290.), size, false);
            let mut move_x = |travel| {
                pad.handle(&touch(0, Moved, 80. + 43. * travel, 290.), size, false);
                PadState::from_bytes(&pad.sample(Instant::now(), false)).thumb_lx
            };
            let threshold = setting as f32 / 100.;
            assert_eq!(move_x((threshold - 0.01).max(0.)), 0);
            assert!(move_x(threshold + 0.01) >= 7849);
            assert!(move_x(-threshold - 0.01) <= -7849);
            assert_eq!(move_x(1.1), i16::MAX);
            assert_eq!(move_x(-1.1), i16::MIN);
        }
    }

    #[test]
    fn touches_keep_ownership_and_a_short_tap_is_polled_once() {
        let mut pad = TouchPad::default();
        let size = (2772, 1280);
        let buttons = layout(size.0 as f32, size.1 as f32);
        let a = buttons[Control::A as usize];
        let stick = buttons[Control::Move as usize];
        assert!(!pad.event(&touch(3, Started, 1200., 680.), size));
        assert!(pad.event(&touch(0, Started, stick.x, stick.y), size));
        assert!(pad.event(&touch(1, Started, a.x, a.y), size));
        assert!(pad.event(&touch(0, Moved, stick.x, stick.y - 500.), size));
        assert!(pad.event(&touch(1, Ended, a.x, a.y), size));
        assert!(pad.event(&touch(2, Started, a.x, a.y), size));
        assert!(pad.event(&touch(2, Cancelled, a.x, a.y), size));
        let both = PadState::from_bytes(&pad.state());
        assert_eq!((both.buttons, both.thumb_ly), (buttons::A, i16::MAX));
        let held = PadState::from_bytes(&pad.state());
        assert_eq!((held.buttons, held.thumb_ly), (0, i16::MAX));
        assert!(pad.event(&touch(0, Cancelled, stick.x, stick.y), size));
        assert_eq!(PadState::from_bytes(&pad.state()).thumb_ly, 0);
        assert!(pad.event(&touch(1, Started, a.x, a.y), size));
        pad.clear();
        assert_eq!(PadState::from_bytes(&pad.state()).buttons, 0);
        assert_eq!(pad.snapshot(), Feedback::default());
    }

    #[test]
    fn menu_x_tap_between_polls_sends_x_then_release() {
        let mut pad = TouchPad::default();
        let x = layout(2400., 1080.)[Control::X as usize];
        for phase in [Started, Ended] {
            assert!(pad.handle(&touch(0, phase, x.x, x.y), (2400, 1080), true));
        }
        for expected in [buttons::X, 0] {
            let state = PadState::from_bytes(&pad.sample(Instant::now(), true));
            assert_eq!(state.buttons, expected);
        }
    }

    #[test]
    fn floating_move_and_relative_look_are_independent() {
        let mut pad = TouchPad::default();
        let size = (780, 360);
        let sample = |p: &mut TouchPad| PadState::from_bytes(&p.sample(Instant::now(), false));
        assert!(pad.handle(&touch(0, Started, 197., 230.), size, false));
        assert_eq!(sample(&mut pad).thumb_lx, 0);
        assert!(pad.handle(&touch(0, Moved, 247., 230.), size, false));
        assert!(!pad.handle(&touch(1, Started, 450., 210.), size, true));
        assert!(pad.handle(&touch(1, Started, 450., 210.), size, false));
        assert!(pad.handle(&touch(1, Moved, 480., 210.), size, false));
        let state = sample(&mut pad);
        assert_eq!((state.thumb_lx, state.thumb_rx), (i16::MAX, i16::MAX));
        assert_eq!(
            sample(&mut pad).thumb_rx,
            0,
            "holding still must stop turning"
        );
        pad.handle(&touch(1, Moved, 470., 210.), size, false);
        assert!(sample(&mut pad).thumb_rx < 0);
        pad.handle(&touch(1, Moved, 500., 210.), size, false);
        pad.handle(&touch(1, Cancelled, 500., 210.), size, false);
        assert_eq!(sample(&mut pad).thumb_rx, 0);
        assert_eq!(pad.snapshot().pressed, 1);
    }

    #[test]
    fn camera_turn_depends_on_travel_not_frame_rate_or_xinput_polls() {
        for (size, steps) in [((780, 360), 1), ((2772, 1280), 30)] {
            let mut pad = TouchPad::default();
            let swipe = |phase, step| {
                touch(
                    1,
                    phase,
                    size.0 as f32 * 0.52 + size.1 as f32 * 0.5 * step as f32 / steps as f32,
                    180.,
                )
            };
            pad.handle(&swipe(Started, 0), size, false);
            let mut yaw = 0.;
            for i in 1..=steps {
                pad.handle(&swipe(Moved, i), size, false);
                pad.sample(Instant::now(), false);
                pad.sample(Instant::now(), false);
                let [turn, pitch] = pad.take_camera_turn(false).unwrap();
                assert_eq!(pitch, 0.);
                yaw += turn;
            }
            assert!((yaw - std::f32::consts::PI).abs() < 0.0001);
            assert_eq!(pad.take_camera_turn(false), None);
            pad.handle(&swipe(Moved, 0), size, false);
            assert_eq!(pad.take_camera_turn(true), None);
            assert_eq!(pad.take_camera_turn(false), None);
        }
    }

    #[test]
    fn dpad_slides_but_face_buttons_keep_ownership() {
        let mut pad = TouchPad::default();
        let size = (780, 360);
        let buttons = layout(780., 360.);
        for (id, phase, key) in [
            (0, Started, Control::Left),
            (0, Moved, Control::Up),
            (1, Started, Control::A),
            (1, Moved, Control::X),
        ] {
            let b = buttons[key as usize];
            assert!(pad.handle(&touch(id, phase, b.x, b.y), size, false));
        }
        assert_eq!(
            PadState::from_bytes(&pad.state()).buttons,
            buttons::DPAD_UP | buttons::A
        );
    }
}

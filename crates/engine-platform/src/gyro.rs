//! Integrate Android gyroscope events on the sensor thread. The game consumes the
//! accumulated yaw and pitch once per frame, in the same radians as a Look swipe.

use std::sync::{LazyLock, Mutex};

const DEAD_BAND: f32 = 0.004; // rad/s, about 0.23 degrees/s of resting bias
const MAX_INTERVAL_NS: i64 = 50_000_000;
const SMOOTH_SECONDS: f32 = 0.008;

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Activation {
    Aim,
    Always,
    Look,
}

#[derive(Debug, PartialEq)]
struct Tuning {
    activation: Option<Activation>,
    horizontal: f32,
    vertical: f32,
}

impl Tuning {
    // TouchSettings.Gyro: enabled, horizontal %, vertical %, mode, invert X, invert Y.
    fn parse(text: &str) -> Self {
        let mut fields = text.split(',');
        let enabled = fields.next() == Some("1");
        let mut gain = |fallback| {
            let percent = fields
                .next()
                .and_then(|v| v.parse::<u16>().ok())
                .filter(|v| (25..=500).contains(v))
                .unwrap_or(fallback);
            f32::from(percent) / 100.
        };
        let x = gain(200);
        let y = gain(150);
        let mode = match fields.next() {
            Some("1") => Activation::Always,
            Some("2") => Activation::Look,
            _ => Activation::Aim,
        };
        Self {
            activation: enabled.then_some(mode),
            horizontal: if fields.next() == Some("1") { -x } else { x },
            vertical: if fields.next() == Some("1") { -y } else { y },
        }
    }
}

/// Android reports both sensors in the device's natural orientation. Screen Z
/// always points out of the display, irrespective of Surface.ROTATION_*.
fn screen_axes([x, y, z]: [f32; 3], rotation: i32) -> [f32; 3] {
    match rotation {
        0 => [x, y, z],
        1 => [-y, x, z],
        2 => [-x, -y, z],
        3 => [y, -x, z],
        _ => [0.; 3],
    }
}

/// Return pitch and yaw rates. With the phone nearly flat, turning in the chair
/// rotates around screen Z rather than Y. Project onto Android's gravity sensor
/// (world up) and use the horizontal component of screen right for pitch.
fn screen_rates(rates: [f32; 3], gravity: [f32; 3], rotation: i32) -> [f32; 2] {
    let [x, y, z] = screen_axes(rates, rotation);
    let [gx, gy, gz] = screen_axes(gravity, rotation);
    let yz = gy.hypot(gz);
    let length = gx.hypot(yz);
    if !(7.0..=12.0).contains(&length) || yz < 0.2 * length {
        // Missing gravity sensor, or screen right is almost vertical.
        return [x, y];
    }
    let up = (x * gx + y * gy + z * gz) / length;
    let right = (x * length - up * gx) / yz;
    [right, up]
}

#[derive(Default)]
struct Motion {
    last_ns: Option<i64>,
    filtered: Option<[f32; 2]>,
    pending: [f32; 2],
    blocked: bool,
}

impl Motion {
    fn sample(&mut self, tuning: &Tuning, timestamp_ns: i64, rates: [f32; 2]) {
        if tuning.activation.is_none() || self.blocked || timestamp_ns <= 0 {
            return;
        }
        let Some(last) = self.last_ns else {
            self.last_ns = Some(timestamp_ns);
            return;
        };
        if timestamp_ns <= last {
            return; // A late sample must not move the next interval's start backwards.
        }
        self.last_ns = Some(timestamp_ns);
        let elapsed = timestamp_ns - last;
        let dt = elapsed.min(MAX_INTERVAL_NS) as f32 * 1e-9;
        if elapsed > MAX_INTERVAL_NS {
            self.filtered = None;
        }
        // Filter sensor rates, not render frames or touch swipes. Start at the
        // first measured rate so pressing LT doesn't ramp up from zero.
        let alpha = dt / (SMOOTH_SECONDS + dt);
        let rates = rates.map(|r| {
            if r.is_finite() && r.abs() >= DEAD_BAND {
                r
            } else {
                0.
            }
        });
        let filtered = self.filtered.get_or_insert(rates);
        for (rate, input) in filtered.iter_mut().zip(rates) {
            *rate += alpha * (input - *rate);
            if input == 0. && rate.abs() < DEAD_BAND {
                *rate = 0.;
            }
        }
        // Turning right is negative about world up. Aiming up is positive
        // about screen right and must match the negative Y of an upward swipe.
        let [right, up] = *filtered;
        self.pending[0] -= up * dt * tuning.horizontal;
        self.pending[1] -= right * dt * tuning.vertical;
    }

    fn reset(&mut self) {
        self.last_ns = None;
        self.filtered = None;
        self.pending = [0.; 2];
    }

    fn take(&mut self, active: bool) -> Option<[f32; 2]> {
        // Ignore events until the first active frame, even when polling stops
        // for a long time in a menu or between presses of the activation control.
        self.blocked = !active;
        if !active {
            self.reset();
            return None;
        }
        let turn = std::mem::take(&mut self.pending);
        (turn != [0.; 2]).then_some(turn)
    }
}

static TUNING: LazyLock<Tuning> =
    LazyLock::new(|| Tuning::parse(&std::env::var("NV_ANDROID_GYRO_TUNING").unwrap_or_default()));
static MOTION: LazyLock<Mutex<Motion>> = LazyLock::new(|| {
    Mutex::new(Motion {
        blocked: true,
        ..Motion::default()
    })
});

pub fn sample(timestamp_ns: i64, rates: [f32; 3], gravity: [f32; 3], rotation: i32) {
    let rates = screen_rates(rates, gravity, rotation);
    MOTION.lock().unwrap().sample(&TUNING, timestamp_ns, rates);
}

pub fn reset() {
    MOTION.lock().unwrap().take(false);
}

pub fn activation() -> Option<Activation> {
    TUNING.activation
}

/// Keep fractional counts across quiet frames, but not across a sensor reset
/// (which can happen between game polls when the window loses focus).
pub fn take(active: bool) -> Option<[f32; 2]> {
    let mut motion = MOTION.lock().unwrap();
    let continuing = active && !motion.blocked;
    let turn = motion.take(active);
    continuing.then_some(turn.unwrap_or_default())
}

#[cfg(test)]
mod tests {
    use super::*;

    const STEP: i64 = 20_000_000;
    const RIGHT_AND_UP: [f32; 2] = [2., -1.];

    fn close(actual: [f32; 2], expected: [f32; 2]) {
        for (a, b) in actual.into_iter().zip(expected) {
            assert!((a - b).abs() < 1e-5, "{actual:?} != {expected:?}");
        }
    }

    #[test]
    fn fields_fall_back_independently() {
        let defaults = Tuning::parse("0,200,150");
        assert_eq!(defaults.activation, None);
        assert_eq!((defaults.horizontal, defaults.vertical), (2., 1.5));
        for invalid in ["", "2,24,501", " 1,NaN, 25"] {
            assert_eq!(Tuning::parse(invalid), defaults);
        }
        assert_eq!(Tuning::parse("1,25,NaN"), Tuning::parse("1,25,150"));
        assert_eq!(Tuning::parse("1,,500").vertical, 5.);
        for (value, mode) in [
            ("0", Activation::Aim),
            ("1", Activation::Always),
            ("2", Activation::Look),
            ("3", Activation::Aim),
        ] {
            assert_eq!(
                Tuning::parse(&format!("1,,,{value}")).activation,
                Some(mode)
            );
        }
    }

    #[test]
    fn right_turn_and_upward_tilt_match_right_and_up_swipes() {
        let tuning = Tuning::parse("1,100,100,0,0,0");
        // Same physical movement in Surface.ROTATION_0, 90, 180, 270 order.
        for (rotation, [x, y]) in [[2., -1.], [-1., -2.], [-2., 1.], [1., 2.]]
            .into_iter()
            .enumerate()
        {
            let rates = screen_rates([x, y, 42.], [0.; 3], rotation as i32);
            assert_eq!(rates, RIGHT_AND_UP);
            let mut motion = Motion::default();
            motion.sample(&tuning, STEP, rates);
            motion.sample(&tuning, 2 * STEP, rates);
            close(motion.take(true).unwrap(), [0.02, -0.04]);
        }
    }

    #[test]
    fn gravity_keeps_turns_consistent_upright_tilted_flat_and_rolled() {
        for gravity in [[0., 10., 0.], [0., 8., 6.], [0., 0., 10.], [6., 8., 0.]] {
            let rates = gravity.map(|v| -v / 10.);
            close(screen_rates(rates, gravity, 0), [0., -1.]);
        }
        close(
            screen_rates([-0.8, -2., -0.6], [8., 0., 6.], 1),
            RIGHT_AND_UP,
        );
        close(screen_rates([-0.8, 0.6, 0.], [6., 8., 0.], 0), [-1., 0.]);
        for bad in [[10., 0., 0.], [f32::NAN; 3], [0.; 3]] {
            close(screen_rates([2., -1., 3.], bad, 0), RIGHT_AND_UP);
        }
    }

    #[test]
    fn one_second_at_independent_gains_is_poll_rate_independent() {
        for (text, expected) in [
            ("1", [2., -3.]),
            ("1,100,100", [1., -2.]),
            ("1,100,100,0,0,1", [1., 2.]),
            ("1,50,125", [0.5, -2.5]),
            ("1,500,150,0,1,0", [-5., -3.]),
            ("1,200,500,2,0,1", [2., 10.]),
        ] {
            let tuning = Tuning::parse(text);
            for poll_every in [1, 5, 50] {
                let mut motion = Motion::default();
                let mut total = [0.; 2];
                for i in 0..=50 {
                    motion.sample(&tuning, (i + 1) * STEP, RIGHT_AND_UP);
                    if i % poll_every == 0 {
                        let [yaw, pitch] = motion.take(true).unwrap_or_default();
                        total[0] += yaw;
                        total[1] += pitch;
                    }
                }
                close(total, expected);
                assert_eq!(motion.take(true), None);
            }
        }
    }

    #[test]
    fn invalid_timestamps_stalls_and_inactive_frames() {
        let tuning = Tuning::parse("1,100,100");
        let mut motion = Motion::default();
        for time in [-1, 0, 2 * STEP, 2 * STEP, STEP] {
            motion.sample(&tuning, time, RIGHT_AND_UP);
        }
        assert_eq!(motion.take(true), None);
        motion.sample(&tuning, 3 * STEP, RIGHT_AND_UP);
        close(motion.take(true).unwrap(), [0.02, -0.04]);
        motion.sample(&tuning, 100 * STEP, RIGHT_AND_UP);
        close(motion.take(true).unwrap(), [0.05, -0.10]);
        motion.sample(&tuning, 101 * STEP, RIGHT_AND_UP);
        assert_eq!(motion.take(false), None);
        for i in 102..105 {
            motion.sample(&tuning, i * STEP, RIGHT_AND_UP);
        }
        assert_eq!(motion.take(true), None);
        motion.sample(&tuning, 105 * STEP, [0.; 2]);
        assert_eq!(motion.take(true), None);
        motion.sample(&tuning, 106 * STEP, [0.; 2]);
        assert_eq!(motion.take(true), None);
    }

    #[test]
    fn smoothing_softens_a_spike_without_losing_the_turn_or_drifting() {
        let tuning = Tuning::parse("1,100,100");
        let mut motion = Motion::default();
        motion.sample(&tuning, STEP, [0.; 2]);
        motion.sample(&tuning, 2 * STEP, [0.; 2]);
        motion.sample(&tuning, 3 * STEP, [0.003, -1.]);
        let [mut yaw, pitch] = motion.take(true).unwrap();
        assert!(yaw > 0.01 && yaw < 0.02);
        assert_eq!(pitch, 0.);
        for i in 4..15 {
            motion.sample(&tuning, i * STEP, [0.; 2]);
        }
        yaw += motion.take(true).unwrap()[0];
        assert!((yaw - 0.02).abs() < 0.0001);
        motion.sample(&tuning, 15 * STEP, [0.; 2]);
        assert_eq!(motion.take(true), None);
    }

    #[test]
    fn disabled_stationary_and_noise_do_not_move_the_camera() {
        for (text, rates) in [
            ("0,100,100", RIGHT_AND_UP),
            ("1", [0.; 2]),
            ("1", [0.003, -0.003]),
            ("1", [f32::NAN, f32::INFINITY]),
        ] {
            let mut motion = Motion::default();
            let tuning = Tuning::parse(text);
            motion.sample(&tuning, STEP, rates);
            motion.sample(&tuning, 2 * STEP, rates);
            assert_eq!(motion.take(true), None);
        }
    }
}

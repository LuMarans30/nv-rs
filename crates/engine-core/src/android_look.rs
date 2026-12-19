//! Android's per-frame angular displacement, separate from stick velocity.

#[derive(Default)]
pub struct AndroidLook {
    swipe: Option<[f32; 2]>,
    gyro: Option<[f32; 2]>,
    gyro_remainder: [f32; 2],
}

impl AndroidLook {
    /// Replace unconsumed motion each frame. An active but quiet gyro supplies
    /// Some([0, 0]); None ends the gesture and discards its fractional counts.
    pub fn begin_frame(&mut self, swipe: Option<[f32; 2]>, gyro: Option<[f32; 2]>) {
        if gyro.is_none() || self.gyro.is_some() {
            self.gyro_remainder = [0.; 2];
        }
        self.swipe = swipe;
        self.gyro = gyro;
    }

    pub fn pending(&self) -> bool {
        self.swipe.is_some() || self.gyro.is_some()
    }

    pub fn counts(&mut self, input: [i32; 2], using_pad: bool, sensitivity: f32) -> [i32; 2] {
        let swipe = self.swipe.take().filter(|_| using_pad);
        let gyro = self.gyro.take().unwrap_or_default();
        if sensitivity <= 0. || !sensitivity.is_finite() {
            self.gyro_remainder = [0.; 2];
            return input;
        }
        std::array::from_fn(|i| {
            // Swipes replace the emulated stick. Keep their rounding independent
            // so that a swipe cannot donate a fractional count to a later tilt.
            let base = swipe.map_or(input[i], |s| (s[i] / sensitivity).round() as i32);
            if gyro[i] == 0. {
                return base;
            }
            let counts = self.gyro_remainder[i] + gyro[i] / sensitivity;
            let whole = counts.round();
            self.gyro_remainder[i] = counts - whole;
            base.saturating_add(whole as i32)
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gyro_adds_to_the_real_stick_but_swipes_replace_the_emulated_stick() {
        let input = [12, -4];
        let counts = |swipe, gyro, pad| {
            let mut look = AndroidLook::default();
            look.begin_frame(swipe, gyro);
            let result = look.counts(input, pad, 0.25);
            assert!(!look.pending());
            result
        };
        let gyro = Some([-0.5, 0.25]);
        assert_eq!(counts(None, None, true), input);
        assert_eq!(counts(None, gyro, true), [10, -3]);
        assert_eq!(counts(Some([0.75, -0.5]), gyro, true), [1, -1]);
        assert_eq!(counts(Some([0.; 2]), None, true), [0, 0]);
        assert_eq!(counts(Some([0.; 2]), gyro, false), [10, -3]);
    }

    #[test]
    fn slow_turn_survives_rounding_and_quiet_frames() {
        for fps in [25, 50, 120] {
            let mut look = AndroidLook::default();
            let mut total = [0; 2];
            for _ in 0..fps {
                let step = 0.02 / fps as f32;
                look.begin_frame(None, Some([step, -step]));
                total = look.counts(total, true, 0.001);
                look.begin_frame(None, Some([0.; 2]));
                assert_eq!(look.counts(total, true, 0.001), total);
            }
            assert_eq!(total, [20, -20]);
        }
    }

    #[test]
    fn release_discards_fractional_motion() {
        let mut look = AndroidLook::default();
        for _ in 0..2 {
            look.begin_frame(None, Some([0.4, -0.4]));
            assert_eq!(look.counts([0; 2], true, 1.), [0; 2]);
            look.begin_frame(None, None);
        }
    }
}

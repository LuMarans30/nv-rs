//! Game pads on Android, read from `winit`'s Android events (`d3d9real/winit_window.rs`) and
//! `android.view.InputDevice` over JNI (`InputDevice.getDeviceIds`, `getMotionRanges`,
//! `getVibratorManager`/`getVibrator`).
//!
//! Android's input subsystem (`EventHub` + `/system/usr/keylayout/*.kl`) already maps Linux
//! gamepad and HID codes for DualShock 4, DualSense, Xbox and Switch Pro pads into standard
//! `AKEYCODE_BUTTON_*` / `AKEYCODE_DPAD_*` key events and `AMOTION_EVENT_AXIS_*` motion events:
//! - Left stick: `AXIS_X`, `AXIS_Y` (`Y` growing downward, flipped for XInput).
//! - Right stick: `AXIS_Z`/`AXIS_RZ` when explicit trigger axes (`AXIS_LTRIGGER`/`AXIS_RTRIGGER`
//!   or `AXIS_BRAKE`/`AXIS_GAS`) exist, or when `AXIS_RX`/`AXIS_RY` are absent; `AXIS_RX`/`AXIS_RY`
//!   when paired with `AXIS_Z`/`AXIS_RZ` and no explicit trigger axes (unmapped pads via
//!   `Generic.kl`, where `ABS_Z`/`ABS_RZ` map to `Z`/`RZ` and `ABS_RX`/`ABS_RY` to `RX`/`RY`).
//! - Triggers: `AXIS_LTRIGGER`/`AXIS_RTRIGGER` (else `AXIS_BRAKE`/`AXIS_GAS`, else `Generic.kl`'s
//!   `AXIS_Z`/`AXIS_RZ`), falling back to digital `AKEYCODE_BUTTON_L2`/`R2` only when a side has no
//!   analog trigger axis (Switch Pro Controller).
//! - D-pad: `AXIS_HAT_X`/`AXIS_HAT_Y` combined with `AKEYCODE_DPAD_*` keys.
//! - Rumble: `InputDevice.getVibratorManager()` on API 31+ (two motors if present, else one),
//!   falling back to `InputDevice.getVibrator()` on API 26–30, driven on a dedicated thread so the
//!   game's thread never waits on JNI/Binder calls.

// The state, layout, mapping and rumble timing are compiled and tested on every host; the JNI
// calls, and the code that only feeds them, exist only on Android.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use super::chain::PadList;
use super::layout::{axis_unit, trigger_unit, Controls};
use super::sdl_hints::DeviceLists;
use super::{ERROR_DEVICE_NOT_CONNECTED, ERROR_SUCCESS};
use std::collections::HashSet;
use std::sync::{Arc, Condvar, Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant};

mod touch;

/// Android `InputDevice` source flags (`android.view.InputDevice` / `<android/input.h>`).
pub const SOURCE_CLASS_JOYSTICK: u32 = 0x0000_0010;
pub const SOURCE_GAMEPAD: u32 = 0x0000_0401;
pub const SOURCE_JOYSTICK: u32 = 0x0100_0010;

/// Android `MotionEvent` axes (`AMOTION_EVENT_AXIS_*`, `<android/input.h>`).
pub const AXIS_X: u32 = 0;
pub const AXIS_Y: u32 = 1;
pub const AXIS_Z: u32 = 11;
pub const AXIS_RX: u32 = 12;
pub const AXIS_RY: u32 = 13;
pub const AXIS_RZ: u32 = 14;
pub const AXIS_HAT_X: u32 = 15;
pub const AXIS_HAT_Y: u32 = 16;
pub const AXIS_LTRIGGER: u32 = 17;
pub const AXIS_RTRIGGER: u32 = 18;
pub const AXIS_GAS: u32 = 22;
pub const AXIS_BRAKE: u32 = 23;

/// Android `KeyEvent` keycodes (`AKEYCODE_*`, `<android/keycodes.h>`).
pub const KEYCODE_DPAD_UP: u32 = 19;
pub const KEYCODE_DPAD_DOWN: u32 = 20;
pub const KEYCODE_DPAD_LEFT: u32 = 21;
pub const KEYCODE_DPAD_RIGHT: u32 = 22;
pub const KEYCODE_BUTTON_A: u32 = 96;
pub const KEYCODE_BUTTON_B: u32 = 97;
pub const KEYCODE_BUTTON_C: u32 = 98;
pub const KEYCODE_BUTTON_X: u32 = 99;
pub const KEYCODE_BUTTON_Y: u32 = 100;
pub const KEYCODE_BUTTON_Z: u32 = 101;
pub const KEYCODE_BUTTON_L1: u32 = 102;
pub const KEYCODE_BUTTON_R1: u32 = 103;
pub const KEYCODE_BUTTON_L2: u32 = 104;
pub const KEYCODE_BUTTON_R2: u32 = 105;
pub const KEYCODE_BUTTON_THUMBL: u32 = 106;
pub const KEYCODE_BUTTON_THUMBR: u32 = 107;
pub const KEYCODE_BUTTON_START: u32 = 108;
pub const KEYCODE_BUTTON_SELECT: u32 = 109;
pub const KEYCODE_BUTTON_MODE: u32 = 110;
pub const KEYCODE_BUTTON_1: u32 = 188;
pub const KEYCODE_BUTTON_16: u32 = 203;

/// How often `InputDevice.getDeviceIds()` is polled for connected/disconnected controllers.
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
const LOOK_EVERY: Duration = Duration::from_secs(1);
/// Duration of each `VibrationEffect.createOneShot` (milliseconds); continuous rumbles are
/// refreshed every [`RUMBLE_AGAIN`].
#[cfg_attr(not(target_os = "android"), allow(dead_code))]
const RUMBLE_DURATION_MS: i64 = 60_000;
const RUMBLE_AGAIN: Duration = Duration::from_secs(25);

/// Initial pad filter. Button-only candidates also need a usable gamepad key.
pub fn accepts_device(sources: u32, is_virtual: bool, id: (u16, u16), lists: &DeviceLists) -> bool {
    !is_virtual
        && ((sources & SOURCE_GAMEPAD) == SOURCE_GAMEPAD
            || (sources & SOURCE_JOYSTICK) == SOURCE_JOYSTICK)
        && !lists.leave_out(id)
}

// Android can label a system keyboard GAMEPAD for a single unmapped button (e.g.
// uinput-xiaomi's BUTTON_C). D-pad arrows alone aren't evidence of a pad either.
// Keep these in sync with the non-D-pad bindings in PadModel::key.
#[cfg(any(target_os = "android", test))]
const PAD_BUTTONS: &[u32] = &[
    KEYCODE_BUTTON_A,
    KEYCODE_BUTTON_B,
    KEYCODE_BUTTON_X,
    KEYCODE_BUTTON_Y,
    KEYCODE_BUTTON_L1,
    KEYCODE_BUTTON_R1,
    KEYCODE_BUTTON_L2,
    KEYCODE_BUTTON_R2,
    KEYCODE_BUTTON_THUMBL,
    KEYCODE_BUTTON_THUMBR,
    KEYCODE_BUTTON_START,
    KEYCODE_BUTTON_SELECT,
];

/// Whether `keycode` belongs to a gamepad (so a hybrid device does not also emit keyboard arrows
/// or leave gamepad buttons unhandled).
pub fn is_gamepad_key(keycode: u32) -> bool {
    matches!(
        keycode,
        KEYCODE_DPAD_UP..=KEYCODE_DPAD_RIGHT
            | KEYCODE_BUTTON_A..=KEYCODE_BUTTON_MODE
            | KEYCODE_BUTTON_1..=KEYCODE_BUTTON_16
    )
}

/// An axis range reported by `InputDevice.MotionRange`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct AxisRange {
    pub axis: u32,
    pub min: f32,
    pub max: f32,
}

impl AxisRange {
    fn mid(self) -> f32 {
        (self.min + self.max) * 0.5
    }
}

/// Which Android motion axis maps to each XInput analog control for one device.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct AxisLayout {
    pub left_x: Option<AxisRange>,
    pub left_y: Option<AxisRange>,
    pub right_x: Option<AxisRange>,
    pub right_y: Option<AxisRange>,
    pub left_trigger: Option<AxisRange>,
    pub right_trigger: Option<AxisRange>,
    pub hat_x: Option<AxisRange>,
    pub hat_y: Option<AxisRange>,
}

impl AxisLayout {
    pub fn of(ranges: &[AxisRange]) -> AxisLayout {
        let find = |axis: u32| ranges.iter().copied().find(|r| r.axis == axis);
        let explicit_lt = find(AXIS_LTRIGGER).or_else(|| find(AXIS_BRAKE));
        let explicit_rt = find(AXIS_RTRIGGER).or_else(|| find(AXIS_GAS));
        let (right_x, right_y, left_trigger, right_trigger) =
            if explicit_lt.is_some() || explicit_rt.is_some() {
                if find(AXIS_Z).is_some() || find(AXIS_RZ).is_some() {
                    (find(AXIS_Z), find(AXIS_RZ), explicit_lt, explicit_rt)
                } else {
                    (find(AXIS_RX), find(AXIS_RY), explicit_lt, explicit_rt)
                }
            } else if find(AXIS_RX).is_some()
                && find(AXIS_RY).is_some()
                && (find(AXIS_Z).is_some() || find(AXIS_RZ).is_some())
            {
                // Generic.kl on an Xbox-style pad: ABS_Z/ABS_RZ are triggers, ABS_RX/ABS_RY right stick.
                (find(AXIS_RX), find(AXIS_RY), find(AXIS_Z), find(AXIS_RZ))
            } else if find(AXIS_Z).is_some() || find(AXIS_RZ).is_some() {
                (find(AXIS_Z), find(AXIS_RZ), None, None)
            } else {
                (find(AXIS_RX), find(AXIS_RY), None, None)
            };
        AxisLayout {
            left_x: find(AXIS_X),
            left_y: find(AXIS_Y),
            right_x,
            right_y,
            left_trigger,
            right_trigger,
            hat_x: find(AXIS_HAT_X),
            hat_y: find(AXIS_HAT_Y),
        }
    }
}

/// Normalizes a stick axis reading onto `-32768..=32767` (right positive).
pub fn stick_axis(value: f32, range: AxisRange) -> i16 {
    if !value.is_finite()
        || !range.min.is_finite()
        || !range.max.is_finite()
        || range.max <= range.min
    {
        return 0;
    }
    let unit = 2.0 * (value - range.min) / (range.max - range.min) - 1.0;
    axis_unit(unit)
}

/// [`stick_axis`] for an axis growing downward (Android's `Y`, `RZ`, `RY`).
pub fn stick_axis_down(value: f32, range: AxisRange) -> i16 {
    if !value.is_finite()
        || !range.min.is_finite()
        || !range.max.is_finite()
        || range.max <= range.min
    {
        return 0;
    }
    let unit = 2.0 * (value - range.min) / (range.max - range.min) - 1.0;
    axis_unit(-unit)
}

/// Normalizes a trigger axis reading onto `0..=255`.
pub fn trigger_axis(value: f32, range: AxisRange) -> u8 {
    if !value.is_finite()
        || !range.min.is_finite()
        || !range.max.is_finite()
        || range.max <= range.min
    {
        return 0;
    }
    let unit = (value - range.min) / (range.max - range.min);
    trigger_unit(unit)
}

/// High byte of an XInput motor speed (`0..=255`).
pub fn motor_amplitude(speed: u16) -> u8 {
    (speed >> 8) as u8
}

/// Combines XInput's strong (`left`) and weak (`right`) motors onto a single vibrator (`0..=255`).
pub fn single_motor_amplitude(left: u16, right: u16) -> u8 {
    let l = u32::from(motor_amplitude(left));
    let r = u32::from(motor_amplitude(right));
    if l == 0 && r == 0 {
        return 0;
    }
    ((l * 6 + r * 4 + 5) / 10).clamp(1, 255) as u8
}

/// Key and axis state folded into [`Controls`] for one Android pad.
#[derive(Clone, Debug)]
pub struct PadModel {
    layout: AxisLayout,
    south: bool,
    east: bool,
    west: bool,
    north: bool,
    left_shoulder: bool,
    right_shoulder: bool,
    back: bool,
    start: bool,
    left_stick: bool,
    right_stick: bool,
    key_up: bool,
    key_down: bool,
    key_left: bool,
    key_right: bool,
    digital_lt: bool,
    digital_rt: bool,
    raw_lx: f32,
    raw_ly: f32,
    raw_rx: f32,
    raw_ry: f32,
    raw_lt: f32,
    raw_rt: f32,
    raw_hat_x: f32,
    raw_hat_y: f32,
}

impl PadModel {
    pub fn new(layout: AxisLayout) -> PadModel {
        let mut pad = PadModel {
            layout,
            south: false,
            east: false,
            west: false,
            north: false,
            left_shoulder: false,
            right_shoulder: false,
            back: false,
            start: false,
            left_stick: false,
            right_stick: false,
            key_up: false,
            key_down: false,
            key_left: false,
            key_right: false,
            digital_lt: false,
            digital_rt: false,
            raw_lx: 0.0,
            raw_ly: 0.0,
            raw_rx: 0.0,
            raw_ry: 0.0,
            raw_lt: 0.0,
            raw_rt: 0.0,
            raw_hat_x: 0.0,
            raw_hat_y: 0.0,
        };
        pad.release_all();
        pad
    }

    pub fn release_all(&mut self) {
        self.south = false;
        self.east = false;
        self.west = false;
        self.north = false;
        self.left_shoulder = false;
        self.right_shoulder = false;
        self.back = false;
        self.start = false;
        self.left_stick = false;
        self.right_stick = false;
        self.key_up = false;
        self.key_down = false;
        self.key_left = false;
        self.key_right = false;
        self.digital_lt = false;
        self.digital_rt = false;
        self.raw_lx = self.layout.left_x.map_or(0.0, AxisRange::mid);
        self.raw_ly = self.layout.left_y.map_or(0.0, AxisRange::mid);
        self.raw_rx = self.layout.right_x.map_or(0.0, AxisRange::mid);
        self.raw_ry = self.layout.right_y.map_or(0.0, AxisRange::mid);
        self.raw_lt = self.layout.left_trigger.map_or(0.0, |r| r.min);
        self.raw_rt = self.layout.right_trigger.map_or(0.0, |r| r.min);
        self.raw_hat_x = 0.0;
        self.raw_hat_y = 0.0;
    }

    /// Applies one `AKEYCODE_*` button state; returns `true` when the keycode is a gamepad key.
    pub fn key(&mut self, keycode: u32, down: bool) -> bool {
        match keycode {
            KEYCODE_BUTTON_A => self.south = down,
            KEYCODE_BUTTON_B => self.east = down,
            KEYCODE_BUTTON_X => self.west = down,
            KEYCODE_BUTTON_Y => self.north = down,
            KEYCODE_BUTTON_L1 => self.left_shoulder = down,
            KEYCODE_BUTTON_R1 => self.right_shoulder = down,
            KEYCODE_BUTTON_SELECT => self.back = down,
            KEYCODE_BUTTON_START => self.start = down,
            KEYCODE_BUTTON_THUMBL => self.left_stick = down,
            KEYCODE_BUTTON_THUMBR => self.right_stick = down,
            KEYCODE_DPAD_UP => self.key_up = down,
            KEYCODE_DPAD_DOWN => self.key_down = down,
            KEYCODE_DPAD_LEFT => self.key_left = down,
            KEYCODE_DPAD_RIGHT => self.key_right = down,
            KEYCODE_BUTTON_L2 => self.digital_lt = down,
            KEYCODE_BUTTON_R2 => self.digital_rt = down,
            _ => return is_gamepad_key(keycode),
        }
        true
    }

    /// Applies one `AMOTION_EVENT_AXIS_*` value.
    pub fn axis(&mut self, axis: u32, value: f32) {
        if self.layout.left_x.is_some_and(|r| r.axis == axis) {
            self.raw_lx = value;
        } else if self.layout.left_y.is_some_and(|r| r.axis == axis) {
            self.raw_ly = value;
        } else if self.layout.right_x.is_some_and(|r| r.axis == axis) {
            self.raw_rx = value;
        } else if self.layout.right_y.is_some_and(|r| r.axis == axis) {
            self.raw_ry = value;
        } else if self.layout.left_trigger.is_some_and(|r| r.axis == axis) {
            self.raw_lt = value;
        } else if self.layout.right_trigger.is_some_and(|r| r.axis == axis) {
            self.raw_rt = value;
        } else if self.layout.hat_x.is_some_and(|r| r.axis == axis) {
            self.raw_hat_x = value;
        } else if self.layout.hat_y.is_some_and(|r| r.axis == axis) {
            self.raw_hat_y = value;
        }
    }

    pub fn controls(&self) -> Controls {
        let hat_x = if self.layout.hat_x.is_some() && self.raw_hat_x.is_finite() {
            self.raw_hat_x
        } else {
            0.0
        };
        let hat_y = if self.layout.hat_y.is_some() && self.raw_hat_y.is_finite() {
            self.raw_hat_y
        } else {
            0.0
        };
        Controls {
            south: self.south,
            east: self.east,
            west: self.west,
            north: self.north,
            left_shoulder: self.left_shoulder,
            right_shoulder: self.right_shoulder,
            back: self.back,
            start: self.start,
            left_stick: self.left_stick,
            right_stick: self.right_stick,
            up: self.key_up || hat_y < -0.5,
            down: self.key_down || hat_y > 0.5,
            left: self.key_left || hat_x < -0.5,
            right: self.key_right || hat_x > 0.5,
            left_x: self.layout.left_x.map_or(0, |r| stick_axis(self.raw_lx, r)),
            left_y: self
                .layout
                .left_y
                .map_or(0, |r| stick_axis_down(self.raw_ly, r)),
            right_x: self
                .layout
                .right_x
                .map_or(0, |r| stick_axis(self.raw_rx, r)),
            right_y: self
                .layout
                .right_y
                .map_or(0, |r| stick_axis_down(self.raw_ry, r)),
            left_trigger: match self.layout.left_trigger {
                Some(r) => trigger_axis(self.raw_lt, r),
                None => u8::from(self.digital_lt) * 255,
            },
            right_trigger: match self.layout.right_trigger {
                Some(r) => trigger_axis(self.raw_rt, r),
                None => u8::from(self.digital_rt) * 255,
            },
        }
    }
}

/// Vibrators attached to an `InputDevice` on Android.
#[cfg(target_os = "android")]
#[derive(Clone)]
enum Vibrators {
    None,
    Single(VibratorSlot),
    Dual(VibratorSlot, VibratorSlot),
}

#[cfg(target_os = "android")]
#[derive(Clone)]
struct VibratorSlot {
    vibrator: Arc<jni::refs::Global<jni::objects::JObject<'static>>>,
    has_amplitude: bool,
}

#[cfg(not(target_os = "android"))]
#[derive(Clone)]
enum Vibrators {
    None,
}

impl Vibrators {
    fn is_some(&self) -> bool {
        !matches!(self, Vibrators::None)
    }
}

struct Pad {
    key: u64,
    device_id: i32,
    controller_number: i32,
    model: PadModel,
    controls: Controls,
    packet: u32,
    vibrators: Vibrators,
    can_rumble: bool,
    wanted: (u16, u16),
    sent: (u16, u16),
    sent_at: Option<Instant>,
    gone: bool,
}

impl Pad {
    fn new(
        device_id: i32,
        controller_number: i32,
        layout: AxisLayout,
        vibrators: Vibrators,
    ) -> Pad {
        let model = PadModel::new(layout);
        let controls = model.controls();
        let can_rumble = vibrators.is_some();
        Pad {
            key: 0,
            device_id,
            controller_number,
            model,
            controls,
            packet: 0,
            vibrators,
            can_rumble,
            wanted: (0, 0),
            sent: (0, 0),
            sent_at: None,
            gone: false,
        }
    }

    fn refresh(&mut self) {
        let controls = self.model.controls();
        if controls != self.controls {
            self.controls = controls;
            self.packet = self.packet.wrapping_add(1);
        }
    }

    fn order_key(&self) -> (bool, i32, u64) {
        (
            self.controller_number <= 0,
            self.controller_number,
            self.key,
        )
    }

    fn resend_at(&self) -> Option<Instant> {
        if self.gone || !self.can_rumble || self.sent == (0, 0) {
            return None;
        }
        self.sent_at.map(|at| at + RUMBLE_AGAIN)
    }

    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    fn rumble_due(&self, now: Instant) -> Option<RumbleJob> {
        if self.gone || !self.can_rumble {
            return None;
        }
        let again = self.resend_at().is_some_and(|at| now >= at);
        (self.wanted != self.sent || again).then(|| RumbleJob {
            key: self.key,
            vibrators: self.vibrators.clone(),
            speeds: self.wanted,
        })
    }
}

#[cfg_attr(not(target_os = "android"), allow(dead_code))]
struct RumbleJob {
    key: u64,
    vibrators: Vibrators,
    speeds: (u16, u16),
}

#[derive(Default)]
struct List {
    pads: Vec<Pad>,
    not_pads: HashSet<i32>,
    next_key: u64,
    touch_enabled: bool,
    touch: touch::TouchPad,
}

impl List {
    fn touch_available(&self) -> bool {
        self.touch_enabled && !self.pads.iter().any(|p| !p.gone)
    }

    #[cfg(any(target_os = "android", test))]
    fn gyro_active(&self, mode: crate::gyro::Activation) -> bool {
        use crate::gyro::Activation;
        let Some(pad) = self.pads.iter().find(|pad| !pad.gone) else {
            return self.touch.gyro_active(mode);
        };
        match mode {
            Activation::Aim => pad.controls.left_trigger > 30, // Same threshold as PadState.
            Activation::Always => true,
            Activation::Look => self.touch.gyro_active(mode),
        }
    }

    fn update_touch_overlay(&self) {
        #[cfg(target_os = "android")]
        d3d9_wgpu::touch_pad::set_visible(self.touch_available());
    }

    fn live(&mut self) -> impl Iterator<Item = &mut Pad> {
        self.pads.iter_mut().filter(|p| !p.gone)
    }

    fn add(&mut self, mut pad: Pad) {
        if self
            .pads
            .iter()
            .any(|p| !p.gone && p.device_id == pad.device_id)
        {
            return;
        }
        pad.key = self.next_key;
        self.next_key += 1;
        let order = pad.order_key();
        let at = self
            .pads
            .iter()
            .position(|p| p.order_key() > order)
            .unwrap_or(self.pads.len());
        self.pads.insert(at, pad);
        self.moved_from(at + 1);
        self.touch.clear();
        self.update_touch_overlay();
    }

    fn mark_gone(&mut self, device_id: i32) {
        if let Some(at) = self
            .pads
            .iter()
            .position(|p| !p.gone && p.device_id == device_id)
        {
            self.pads[at].gone = true;
            self.pads[at].wanted = (0, 0);
            self.touch.clear();
            self.moved_from(at + 1);
            self.update_touch_overlay();
        }
    }

    fn moved_from(&mut self, at: usize) {
        for pad in self.pads.iter_mut().skip(at) {
            pad.wanted = (0, 0);
        }
    }
}

#[derive(Default)]
struct Shared {
    list: Mutex<List>,
    changed: Condvar,
}

impl Shared {
    fn list(&self) -> MutexGuard<'_, List> {
        self.list
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn release_all(&self) {
        let mut list = self.list();
        list.touch.clear();
        let mut stopped_rumble = false;
        for pad in list.live() {
            pad.model.release_all();
            pad.refresh();
            if pad.wanted != (0, 0) {
                pad.wanted = (0, 0);
                stopped_rumble = true;
            }
        }
        if stopped_rumble {
            self.changed.notify_all();
        }
    }
}

fn shared() -> &'static Arc<Shared> {
    static SHARED: OnceLock<Arc<Shared>> = OnceLock::new();
    SHARED.get_or_init(Default::default)
}

/// The Android pads, in controller order (`PadList`).
#[derive(Clone)]
pub struct AndroidPads {
    shared: Arc<Shared>,
}

impl PadList for AndroidPads {
    fn count(&mut self) -> usize {
        let mut list = self.shared.list();
        if list.touch_available() {
            1
        } else {
            list.live().count()
        }
    }

    fn get_state(&mut self, n: usize, state: &mut [u8; 16]) -> u32 {
        let mut list = self.shared.list();
        if n == 0 && list.touch_available() {
            *state = list.touch.state();
            return ERROR_SUCCESS;
        }
        let Some(pad) = list.live().nth(n) else {
            return ERROR_DEVICE_NOT_CONNECTED;
        };
        *state = pad.controls.state(pad.packet).to_bytes();
        ERROR_SUCCESS
    }

    fn set_state(&mut self, n: usize, left: u16, right: u16) -> u32 {
        let mut list = self.shared.list();
        if n == 0 && list.touch_available() {
            return ERROR_SUCCESS; // The software pad has no motors.
        }
        let Some(pad) = list.live().nth(n) else {
            return ERROR_DEVICE_NOT_CONNECTED;
        };
        if pad.wanted != (left, right) {
            pad.wanted = (left, right);
            self.shared.changed.notify_all();
        }
        ERROR_SUCCESS
    }
}

/// Releases all held controls and stops motors on all pads (window focus lost / activity suspended).
pub fn release_all() {
    shared().release_all();
    crate::gyro::reset();
}

#[derive(Debug, PartialEq)]
pub(crate) enum TouchRoute {
    Pad,
    Gyro,
    Pointer,
}

#[cfg(target_os = "android")]
pub(crate) fn touch_event(event: &winit::event::Touch, size: (u32, u32)) -> TouchRoute {
    let mut list = shared().list();
    if list.touch_available() {
        if list.touch.event(event, size) {
            return TouchRoute::Pad;
        }
    } else if crate::gyro::activation() == Some(crate::gyro::Activation::Look) {
        return list
            .touch
            .gyro_event(event, size, d3d9_wgpu::touch_pad::menu());
    }
    TouchRoute::Pointer
}

/// Sample free look once on the main thread, not once per XInput query. An idle
/// software pad still supplies zero so a later stick poll can't count a swipe twice.
#[cfg(target_os = "android")]
pub fn camera_turn(menu: bool, look: &mut engine_core::android_look::AndroidLook) {
    let (swipe, activated) = {
        let mut list = shared().list();
        let turn = list.touch.take_camera_turn(menu);
        let swipe = (!menu && list.touch_available()).then_some(turn.unwrap_or_default());
        let Some(mode) = crate::gyro::activation() else {
            return look.begin_frame(swipe, None);
        };
        (swipe, list.gyro_active(mode))
    };
    let active = !menu
        && activated
        && !crate::console_editor::is_open()
        && !crate::text_editor::is_open()
        && !d3d9_wgpu::is_suspended();
    look.begin_frame(swipe, crate::gyro::take(active));
}

#[cfg(target_os = "android")]
pub(crate) fn clear_touch() {
    shared().list().touch.clear();
}

/// Starts the Android pad poll and rumble threads (once) and returns the [`PadList`].
#[cfg(target_os = "android")]
pub fn start() -> AndroidPads {
    static STARTED: std::sync::Once = std::sync::Once::new();
    let s = shared().clone();
    STARTED.call_once(|| {
        {
            let mut list = s.list();
            list.touch_enabled = true;
            list.update_touch_overlay();
        }
        let reading = s.clone();
        let _ = std::thread::Builder::new()
            .name("nv-rs pads".into())
            .spawn(move || poll_devices(&reading, device_lists()));
        let rumbling = s.clone();
        let _ = std::thread::Builder::new()
            .name("nv-rs pad rumble".into())
            .spawn(move || rumble_pads(&rumbling));
    });
    AndroidPads { shared: s }
}

/// A new press or deflection can take menu focus from the pointer. Device discovery, button
/// releases, stick drift and repeated reports of a held control must not take it back.
#[cfg(any(target_os = "android", test))]
fn menu_input_started(before: Controls, after: Controls) -> bool {
    after.state(0).action_started(before.state(0))
}

/// Feeds a key into the pad. `None` lets the key reach DirectInput; `Some` consumes it, with
/// `true` for a new pad action that can take menu focus.
#[cfg(target_os = "android")]
pub fn key(device_id: i32, keycode: u32, down: bool) -> Option<bool> {
    if !is_gamepad_key(keycode) || !ensure_device(device_id) {
        return None;
    }
    let mut list = shared().list();
    let pad = list.live().find(|p| p.device_id == device_id)?;
    let before = pad.controls;
    if !pad.model.key(keycode, down) {
        return None;
    }
    pad.refresh();
    Some(menu_input_started(before, pad.controls))
}

/// Feeds one motion axis into the pad. Returns whether this started a new pad action.
#[cfg(target_os = "android")]
pub fn axis(device_id: i32, axis: u32, value: f32) -> bool {
    if !ensure_device(device_id) {
        return false;
    }
    let mut list = shared().list();
    let Some(pad) = list.live().find(|p| p.device_id == device_id) else {
        return false;
    };
    let before = pad.controls;
    pad.model.axis(axis, value);
    pad.refresh();
    menu_input_started(before, pad.controls)
}

#[cfg(target_os = "android")]
fn device_lists() -> &'static DeviceLists {
    static LISTS: OnceLock<DeviceLists> = OnceLock::new();
    LISTS.get_or_init(DeviceLists::from_env)
}

#[cfg(target_os = "android")]
fn android_vm() -> Option<jni::JavaVM> {
    crate::android_activity::app().map(crate::android_activity::vm)
}

#[cfg(target_os = "android")]
fn sdk_version() -> i32 {
    winit::platform::android::activity::AndroidApp::sdk_version()
}

#[cfg(target_os = "android")]
struct DeviceInfo {
    device_id: i32,
    controller_number: i32,
    vendor: u16,
    product: u16,
    name: String,
    layout: AxisLayout,
    vibrators: Vibrators,
}

#[cfg(target_os = "android")]
fn ensure_device(device_id: i32) -> bool {
    let s = shared();
    {
        let mut list = s.list();
        if list.live().any(|p| p.device_id == device_id) {
            return true;
        }
        if list.not_pads.contains(&device_id) {
            return false;
        }
    }
    let Some(vm) = android_vm() else {
        return false;
    };
    let sdk = sdk_version();
    let lists = device_lists();
    let probed = vm.attach_current_thread(|env| {
        let res = probe_device(env, device_id, sdk, lists);
        if res.is_err() && env.exception_check() {
            env.exception_clear();
        }
        res
    });
    let Ok(found) = probed else {
        return false;
    };
    let mut list = s.list();
    if list.live().any(|p| p.device_id == device_id) {
        return true;
    }
    match found {
        Some(info) => {
            eprintln!(
                "nv-rs: game pads: connected {:?} ({:04x}:{:04x}, controller #{})",
                info.name, info.vendor, info.product, info.controller_number
            );
            list.add(Pad::new(
                info.device_id,
                info.controller_number,
                info.layout,
                info.vibrators,
            ));
            s.changed.notify_all();
            true
        }
        None => {
            list.not_pads.insert(device_id);
            false
        }
    }
}

#[cfg(target_os = "android")]
fn poll_devices(shared: &Shared, lists: &DeviceLists) {
    loop {
        d3d9_wgpu::wait_while_suspended();
        if let Some(vm) = android_vm() {
            let sdk = sdk_version();
            let live_ids = vm
                .attach_current_thread(|env| {
                    let res = device_ids(env);
                    if res.is_err() && env.exception_check() {
                        env.exception_clear();
                    }
                    res
                })
                .ok();
            if let Some(live_ids) = live_ids {
                let to_probe: Vec<i32> = {
                    let list = shared.list();
                    live_ids
                        .iter()
                        .copied()
                        .filter(|id| {
                            !list.not_pads.contains(id)
                                && !list.pads.iter().any(|p| !p.gone && p.device_id == *id)
                        })
                        .collect()
                };
                let mut added = Vec::new();
                let mut rejected = Vec::new();
                if !to_probe.is_empty() {
                    let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
                        for id in to_probe {
                            match probe_device(env, id, sdk, lists) {
                                Ok(Some(info)) => added.push(info),
                                Ok(None) => rejected.push(id),
                                Err(_) => {
                                    if env.exception_check() {
                                        env.exception_clear();
                                    }
                                }
                            }
                        }
                        Ok(())
                    });
                }
                let mut list = shared.list();
                let gone_ids: Vec<i32> = list
                    .pads
                    .iter()
                    .filter(|p| !p.gone && !live_ids.contains(&p.device_id))
                    .map(|p| p.device_id)
                    .collect();
                let changed = !gone_ids.is_empty() || !added.is_empty();
                for id in gone_ids {
                    eprintln!("nv-rs: game pads: disconnected device #{id}");
                    list.mark_gone(id);
                }
                list.pads.retain(|p| !p.gone);
                list.not_pads.retain(|id| live_ids.contains(id));
                for id in rejected {
                    list.not_pads.insert(id);
                }
                for info in added {
                    eprintln!(
                        "nv-rs: game pads: connected {:?} ({:04x}:{:04x}, controller #{})",
                        info.name, info.vendor, info.product, info.controller_number
                    );
                    list.add(Pad::new(
                        info.device_id,
                        info.controller_number,
                        info.layout,
                        info.vibrators,
                    ));
                }
                if changed {
                    shared.changed.notify_all();
                }
            }
        }
        std::thread::sleep(LOOK_EVERY);
    }
}

#[cfg(target_os = "android")]
fn device_ids(env: &mut jni::Env<'_>) -> jni::errors::Result<Vec<i32>> {
    use jni::objects::JIntArray;
    use jni::{jni_sig, jni_str};
    let obj = env
        .call_static_method(
            jni_str!("android/view/InputDevice"),
            jni_str!("getDeviceIds"),
            jni_sig!("()[I"),
            &[],
        )?
        .l()?;
    if obj.is_null() {
        return Ok(Vec::new());
    }
    let arr = JIntArray::cast_local(env, obj)?;
    let len = arr.len(env)?;
    let mut ids = vec![0i32; len];
    if len > 0 {
        arr.get_region(env, 0, &mut ids)?;
    }
    Ok(ids)
}

#[cfg(target_os = "android")]
fn probe_device(
    env: &mut jni::Env<'_>,
    device_id: i32,
    sdk: i32,
    lists: &DeviceLists,
) -> jni::errors::Result<Option<DeviceInfo>> {
    use jni::objects::{JBooleanArray, JIntArray, JString};
    use jni::{jni_sig, jni_str, JValue};

    let device = env
        .call_static_method(
            jni_str!("android/view/InputDevice"),
            jni_str!("getDevice"),
            jni_sig!("(I)Landroid/view/InputDevice;"),
            &[JValue::Int(device_id)],
        )?
        .l()?;
    if device.is_null() {
        return Ok(None);
    }
    let is_virtual = env
        .call_method(&device, jni_str!("isVirtual"), jni_sig!("()Z"), &[])?
        .z()?;
    let sources = env
        .call_method(&device, jni_str!("getSources"), jni_sig!("()I"), &[])?
        .i()? as u32;
    let vendor = env
        .call_method(&device, jni_str!("getVendorId"), jni_sig!("()I"), &[])?
        .i()? as u16;
    let product = env
        .call_method(&device, jni_str!("getProductId"), jni_sig!("()I"), &[])?
        .i()? as u16;
    if !accepts_device(sources, is_virtual, (vendor, product), lists) {
        return Ok(None);
    }
    if sources & SOURCE_JOYSTICK != SOURCE_JOYSTICK {
        let codes: Vec<i32> = PAD_BUTTONS.iter().map(|&key| key as i32).collect();
        let keys = env.new_int_array(codes.len())?;
        keys.set_region(env, 0, &codes)?;
        let result = env
            .call_method(
                &device,
                jni_str!("hasKeys"),
                jni_sig!("([I)[Z"),
                &[JValue::Object(&keys)],
            )?
            .l()?;
        let mut supported = [false; PAD_BUTTONS.len()];
        JBooleanArray::cast_local(env, result)?.get_region(env, 0, &mut supported)?;
        if !supported.contains(&true) {
            eprintln!("nv-rs: game pads: skipping {vendor:04x}:{product:04x} (no joystick or mapped gamepad buttons)");
            return Ok(None);
        }
    }
    let controller_number = env
        .call_method(
            &device,
            jni_str!("getControllerNumber"),
            jni_sig!("()I"),
            &[],
        )?
        .i()?;
    let name_obj = env
        .call_method(
            &device,
            jni_str!("getName"),
            jni_sig!("()Ljava/lang/String;"),
            &[],
        )?
        .l()?;
    let name = if name_obj.is_null() {
        String::new()
    } else {
        JString::cast_local(env, name_obj)?.try_to_string(env)?
    };
    let ranges_obj = env
        .call_method(
            &device,
            jni_str!("getMotionRanges"),
            jni_sig!("()Ljava/util/List;"),
            &[],
        )?
        .l()?;
    let mut ranges = Vec::new();
    if !ranges_obj.is_null() {
        let count = env
            .call_method(&ranges_obj, jni_str!("size"), jni_sig!("()I"), &[])?
            .i()?;
        for i in 0..count {
            let range = env
                .call_method(
                    &ranges_obj,
                    jni_str!("get"),
                    jni_sig!("(I)Ljava/lang/Object;"),
                    &[JValue::Int(i)],
                )?
                .l()?;
            if range.is_null() {
                continue;
            }
            let source = env
                .call_method(&range, jni_str!("getSource"), jni_sig!("()I"), &[])?
                .i()? as u32;
            if source & SOURCE_CLASS_JOYSTICK != 0 {
                let axis = env
                    .call_method(&range, jni_str!("getAxis"), jni_sig!("()I"), &[])?
                    .i()? as u32;
                let min = env
                    .call_method(&range, jni_str!("getMin"), jni_sig!("()F"), &[])?
                    .f()?;
                let max = env
                    .call_method(&range, jni_str!("getMax"), jni_sig!("()F"), &[])?
                    .f()?;
                if !ranges.iter().any(|r: &AxisRange| r.axis == axis) {
                    ranges.push(AxisRange { axis, min, max });
                }
            }
            env.delete_local_ref(range);
        }
    }

    let mut slots: Vec<VibratorSlot> = Vec::new();
    if sdk >= 31 {
        if let Ok(vm_val) = env.call_method(
            &device,
            jni_str!("getVibratorManager"),
            jni_sig!("()Landroid/os/VibratorManager;"),
            &[],
        ) {
            if let Ok(manager) = vm_val.l() {
                if !manager.is_null() {
                    if let Ok(ids_val) =
                        env.call_method(&manager, jni_str!("getVibratorIds"), jni_sig!("()[I"), &[])
                    {
                        if let Ok(ids_obj) = ids_val.l() {
                            if !ids_obj.is_null() {
                                if let Ok(arr) = JIntArray::cast_local(env, ids_obj) {
                                    if let Ok(len) = arr.len(env) {
                                        let mut ids = vec![0i32; len];
                                        if len > 0 && arr.get_region(env, 0, &mut ids).is_ok() {
                                            for vid in ids.into_iter().take(2) {
                                                if let Ok(v_val) = env.call_method(
                                                    &manager,
                                                    jni_str!("getVibrator"),
                                                    jni_sig!("(I)Landroid/os/Vibrator;"),
                                                    &[JValue::Int(vid)],
                                                ) {
                                                    if let Ok(v_obj) = v_val.l() {
                                                        if let Some(slot) =
                                                            probe_vibrator_slot(env, v_obj)
                                                        {
                                                            slots.push(slot);
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if env.exception_check() {
            env.exception_clear();
        }
    }
    if slots.is_empty() {
        if let Ok(v_val) = env.call_method(
            &device,
            jni_str!("getVibrator"),
            jni_sig!("()Landroid/os/Vibrator;"),
            &[],
        ) {
            if let Ok(v_obj) = v_val.l() {
                if let Some(slot) = probe_vibrator_slot(env, v_obj) {
                    slots.push(slot);
                }
            }
        }
        if env.exception_check() {
            env.exception_clear();
        }
    }

    let vibrators = match slots.len() {
        0 => Vibrators::None,
        1 => Vibrators::Single(slots.remove(0)),
        _ => {
            let mut iter = slots.into_iter();
            Vibrators::Dual(iter.next().unwrap(), iter.next().unwrap())
        }
    };

    Ok(Some(DeviceInfo {
        device_id,
        controller_number,
        vendor,
        product,
        name,
        layout: AxisLayout::of(&ranges),
        vibrators,
    }))
}

#[cfg(target_os = "android")]
fn probe_vibrator_slot(
    env: &mut jni::Env<'_>,
    obj: jni::objects::JObject<'_>,
) -> Option<VibratorSlot> {
    use jni::{jni_sig, jni_str};
    if obj.is_null() {
        return None;
    }
    let has = env
        .call_method(&obj, jni_str!("hasVibrator"), jni_sig!("()Z"), &[])
        .ok()?
        .z()
        .ok()?;
    if !has {
        return None;
    }
    let has_amplitude = env
        .call_method(&obj, jni_str!("hasAmplitudeControl"), jni_sig!("()Z"), &[])
        .ok()?
        .z()
        .ok()?;
    let vibrator = Arc::new(env.new_global_ref(obj).ok()?);
    Some(VibratorSlot {
        vibrator,
        has_amplitude,
    })
}

#[cfg(target_os = "android")]
fn rumble_pads(shared: &Shared) {
    loop {
        let due = {
            let mut list = shared.list();
            loop {
                let now = Instant::now();
                let due: Vec<RumbleJob> =
                    list.pads.iter().filter_map(|p| p.rumble_due(now)).collect();
                if !due.is_empty() {
                    break due;
                }
                let resend_at = list.pads.iter().filter_map(Pad::resend_at).min();
                list = match resend_at {
                    Some(at) => {
                        shared
                            .changed
                            .wait_timeout(list, at.saturating_duration_since(now))
                            .unwrap_or_else(std::sync::PoisonError::into_inner)
                            .0
                    }
                    None => shared
                        .changed
                        .wait(list)
                        .unwrap_or_else(std::sync::PoisonError::into_inner),
                };
            }
        };
        let Some(vm) = android_vm() else {
            std::thread::sleep(LOOK_EVERY);
            continue;
        };
        for job in due {
            let ok = vm
                .attach_current_thread(|env| -> jni::errors::Result<bool> {
                    Ok(send_rumble(env, &job.vibrators, job.speeds))
                })
                .unwrap_or(false);
            let mut list = shared.list();
            if let Some(pad) = list.pads.iter_mut().find(|p| p.key == job.key) {
                pad.sent = job.speeds;
                pad.sent_at = Some(Instant::now());
                pad.can_rumble &= ok;
            }
        }
    }
}

#[cfg(target_os = "android")]
fn send_rumble(env: &mut jni::Env<'_>, vibrators: &Vibrators, (left, right): (u16, u16)) -> bool {
    match vibrators {
        Vibrators::None => false,
        Vibrators::Single(slot) => vibrate_slot(env, slot, single_motor_amplitude(left, right)),
        Vibrators::Dual(low, high) => {
            let a = vibrate_slot(env, low, motor_amplitude(left));
            let b = vibrate_slot(env, high, motor_amplitude(right));
            a && b
        }
    }
}

#[cfg(target_os = "android")]
fn vibrate_slot(env: &mut jni::Env<'_>, slot: &VibratorSlot, amp: u8) -> bool {
    use jni::sys::jint;
    use jni::{jni_sig, jni_str, JValue};
    let res: jni::errors::Result<()> = if amp == 0 {
        env.call_method(&*slot.vibrator, jni_str!("cancel"), jni_sig!("()V"), &[])
            .map(|_| ())
    } else {
        let effect_amp: jint = if slot.has_amplitude {
            i32::from(amp)
        } else {
            -1
        };
        env.call_static_method(
            jni_str!("android/os/VibrationEffect"),
            jni_str!("createOneShot"),
            jni_sig!("(JI)Landroid/os/VibrationEffect;"),
            &[JValue::Long(RUMBLE_DURATION_MS), JValue::Int(effect_amp)],
        )
        .and_then(|v| v.l())
        .and_then(|effect| {
            env.call_method(
                &*slot.vibrator,
                jni_str!("vibrate"),
                jni_sig!("(Landroid/os/VibrationEffect;)V"),
                &[JValue::Object(&effect)],
            )
            .map(|_| ())
        })
    };
    if res.is_err() {
        if env.exception_check() {
            env.exception_clear();
        }
        return false;
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::xinput::buttons;

    #[test]
    fn gyro_follows_the_first_connected_controller_without_requiring_touch() {
        use crate::gyro::Activation::*;
        let layout = AxisLayout::of(&standard_ranges());
        let mut list = List::default();
        assert!(list.gyro_active(Always));
        list.add(Pad::new(1, 1, layout, Vibrators::None));
        list.add(Pad::new(2, 2, layout, Vibrators::None));
        list.pads[1].controls.left_trigger = 255;
        list.pads[0].controls.left_trigger = 30;
        assert!(list.gyro_active(Always));
        assert!(!list.gyro_active(Aim));
        list.pads[0].controls.left_trigger = 31;
        assert!(list.gyro_active(Aim));
        list.mark_gone(1);
        assert!(list.gyro_active(Aim));
        list.mark_gone(2);
        assert!(!list.gyro_active(Aim));
    }

    fn range(axis: u32, min: f32, max: f32) -> AxisRange {
        AxisRange { axis, min, max }
    }

    fn standard_ranges() -> Vec<AxisRange> {
        vec![
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
            range(AXIS_LTRIGGER, 0.0, 1.0),
            range(AXIS_RTRIGGER, 0.0, 1.0),
            range(AXIS_HAT_X, -1.0, 1.0),
            range(AXIS_HAT_Y, -1.0, 1.0),
        ]
    }

    #[test]
    fn button_only_pad_requires_a_mapped_button() {
        let qualifies = |keys: &[u32]| PAD_BUTTONS.iter().any(|key| keys.contains(key));
        assert!(!qualifies(&[KEYCODE_BUTTON_C])); // uinput-xiaomi
        assert!(!qualifies(&[
            KEYCODE_DPAD_UP,
            KEYCODE_BUTTON_MODE,
            KEYCODE_BUTTON_1
        ]));
        assert!(qualifies(&[KEYCODE_DPAD_UP, KEYCODE_BUTTON_A]));
        assert!(qualifies(&[KEYCODE_BUTTON_L2]));
    }

    #[test]
    fn which_devices_are_gamepads() {
        // SDL's built-in lists, without the player's variables.
        let lists = DeviceLists::with(|_| None);
        let sony = (0x054c, 0x09cc);
        assert!(accepts_device(SOURCE_GAMEPAD, false, sony, &lists));
        assert!(accepts_device(SOURCE_JOYSTICK, false, sony, &lists));
        assert!(accepts_device(
            SOURCE_GAMEPAD | SOURCE_JOYSTICK,
            false,
            sony,
            &lists
        ));
        assert!(accepts_device(0x0000_0501, false, sony, &lists));
        assert!(!accepts_device(SOURCE_GAMEPAD, true, sony, &lists));
        // Keyboard, DPAD-only remote, touchscreen, mouse, and SDL-blacklisted devices.
        assert!(!accepts_device(0x0000_0101, false, sony, &lists));
        assert!(!accepts_device(0x0000_0201, false, sony, &lists));
        assert!(!accepts_device(0x0000_1002, false, sony, &lists));
        assert!(!accepts_device(0x0000_2002, false, sony, &lists));
        assert!(!accepts_device(
            SOURCE_JOYSTICK,
            false,
            (0x0b05, 0x18e3),
            &lists
        ));
    }

    #[test]
    fn axis_layouts_for_sony_xbox_switch_and_generic() {
        let std_layout = AxisLayout::of(&standard_ranges());
        assert_eq!(std_layout.right_x.map(|r| r.axis), Some(AXIS_Z));
        assert_eq!(std_layout.right_y.map(|r| r.axis), Some(AXIS_RZ));
        assert_eq!(std_layout.left_trigger.map(|r| r.axis), Some(AXIS_LTRIGGER));
        assert_eq!(
            std_layout.right_trigger.map(|r| r.axis),
            Some(AXIS_RTRIGGER)
        );

        // Older Bluetooth Xbox One layout: BRAKE and GAS as triggers.
        let brake_gas = AxisLayout::of(&[
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
            range(AXIS_BRAKE, 0.0, 1.0),
            range(AXIS_GAS, 0.0, 1.0),
        ]);
        assert_eq!(brake_gas.left_trigger.map(|r| r.axis), Some(AXIS_BRAKE));
        assert_eq!(brake_gas.right_trigger.map(|r| r.axis), Some(AXIS_GAS));
        assert_eq!(brake_gas.right_x.map(|r| r.axis), Some(AXIS_Z));

        // Unmapped Xbox-style controller under Generic.kl: RX/RY right stick, Z/RZ triggers.
        let generic_kl = AxisLayout::of(&[
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RX, -1.0, 1.0),
            range(AXIS_RY, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
        ]);
        assert_eq!(generic_kl.right_x.map(|r| r.axis), Some(AXIS_RX));
        assert_eq!(generic_kl.right_y.map(|r| r.axis), Some(AXIS_RY));
        assert_eq!(generic_kl.left_trigger.map(|r| r.axis), Some(AXIS_Z));
        assert_eq!(generic_kl.right_trigger.map(|r| r.axis), Some(AXIS_RZ));

        // Switch Pro: Z/RZ right stick, no analog trigger axes.
        let switch_pro = AxisLayout::of(&[
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
        ]);
        assert_eq!(switch_pro.right_x.map(|r| r.axis), Some(AXIS_Z));
        assert_eq!(switch_pro.left_trigger, None);
        assert_eq!(switch_pro.right_trigger, None);
    }

    #[test]
    fn dualshock4_and_dualsense_inputs_map_to_xinput() {
        let mut model = PadModel::new(AxisLayout::of(&standard_ranges()));
        assert_eq!(model.controls(), Controls::default());

        assert!(model.key(KEYCODE_BUTTON_A, true));
        assert!(model.key(KEYCODE_BUTTON_Y, true));
        assert!(model.key(KEYCODE_BUTTON_L1, true));
        assert!(model.key(KEYCODE_BUTTON_SELECT, true));
        assert!(model.key(KEYCODE_BUTTON_THUMBR, true));
        // PS button and DS4 touchpad click (BUTTON_1) are consumed without setting XInput bits.
        assert!(model.key(KEYCODE_BUTTON_MODE, true));
        assert!(model.key(KEYCODE_BUTTON_1, true));
        // Keyboard keys on a hybrid device are not consumed.
        assert!(!model.key(29, true));

        model.axis(AXIS_X, -1.0);
        model.axis(AXIS_Y, -1.0);
        model.axis(AXIS_Z, 1.0);
        model.axis(AXIS_RZ, 1.0);
        model.axis(AXIS_LTRIGGER, 0.5);
        model.axis(AXIS_RTRIGGER, 1.0);
        model.axis(AXIS_HAT_X, -1.0);
        model.axis(AXIS_HAT_Y, 1.0);
        // Digital L2 does not clobber analog LTRIGGER when the analog axis exists.
        assert!(model.key(KEYCODE_BUTTON_L2, true));

        let s = model.controls().state(1);
        assert_eq!(
            s.buttons,
            buttons::A
                | buttons::Y
                | buttons::LEFT_SHOULDER
                | buttons::BACK
                | buttons::RIGHT_THUMB
                | buttons::DPAD_LEFT
                | buttons::DPAD_DOWN
        );
        assert_eq!(
            (s.thumb_lx, s.thumb_ly, s.thumb_rx, s.thumb_ry),
            (-32768, 32767, 32767, -32768)
        );
        assert_eq!((s.left_trigger, s.right_trigger), (128, 255));
    }

    #[test]
    fn switch_pro_digital_triggers_and_generic_kl_rest_values() {
        let mut switch_pro = PadModel::new(AxisLayout::of(&[
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
        ]));
        assert!(switch_pro.key(KEYCODE_BUTTON_L2, true));
        assert!(switch_pro.key(KEYCODE_DPAD_UP, true));
        let c = switch_pro.controls();
        assert_eq!((c.left_trigger, c.right_trigger), (255, 0));
        assert!(c.up);

        // Generic.kl triggers use [-1.0, 1.0]: resting value must be 0, not 128.
        let mut generic = PadModel::new(AxisLayout::of(&[
            range(AXIS_X, -1.0, 1.0),
            range(AXIS_Y, -1.0, 1.0),
            range(AXIS_Z, -1.0, 1.0),
            range(AXIS_RX, -1.0, 1.0),
            range(AXIS_RY, -1.0, 1.0),
            range(AXIS_RZ, -1.0, 1.0),
        ]));
        assert_eq!(generic.controls().left_trigger, 0);
        assert_eq!(generic.controls().right_trigger, 0);
        generic.axis(AXIS_Z, 0.0);
        generic.axis(AXIS_RZ, 1.0);
        assert_eq!(
            (
                generic.controls().left_trigger,
                generic.controls().right_trigger
            ),
            (128, 255)
        );
        generic.release_all();
        assert_eq!(generic.controls(), Controls::default());
    }

    #[test]
    fn list_ordering_packet_numbers_and_displacement_stops_rumble() {
        let layout = AxisLayout::of(&standard_ranges());
        let shared = Arc::new(Shared::default());
        let mut pads = AndroidPads {
            shared: shared.clone(),
        };
        assert_eq!(pads.count(), 0);
        let mut state = [0xaa; 16];
        assert_eq!(pads.get_state(0, &mut state), ERROR_DEVICE_NOT_CONNECTED);

        let mut p2 = Pad::new(20, 2, layout, Vibrators::None);
        p2.wanted = (0x8000, 0x4000);
        let mut p0 = Pad::new(30, 0, layout, Vibrators::None);
        p0.wanted = (0x1000, 0);
        let p1 = Pad::new(10, 1, layout, Vibrators::None);

        {
            let mut list = shared.list();
            list.add(p0);
            list.add(p2);
            // Controller #1 inserted ahead of #2 and #0 stops their wanted rumble.
            list.add(p1);
            let ids: Vec<i32> = list.pads.iter().map(|p| p.device_id).collect();
            assert_eq!(ids, [10, 20, 30]);
            assert_eq!(list.pads[1].wanted, (0, 0));
            assert_eq!(list.pads[2].wanted, (0, 0));
        }

        assert_eq!(pads.count(), 3);
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        let first = super::super::PadState::from_bytes(&state);
        assert_eq!(first.packet, 0);

        {
            let mut list = shared.list();
            let pad = list.live().find(|p| p.device_id == 10).unwrap();
            assert!(pad.model.key(KEYCODE_BUTTON_A, true));
            pad.refresh();
        }
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        let second = super::super::PadState::from_bytes(&state);
        assert_eq!((second.packet, second.buttons), (1, buttons::A));

        assert_eq!(pads.set_state(0, 0xffff, 0x8000), ERROR_SUCCESS);
        shared.release_all();
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        let released = super::super::PadState::from_bytes(&state);
        assert_eq!(released.buttons, 0);
        assert_eq!(shared.list().pads[0].wanted, (0, 0));

        shared.list().mark_gone(10);
        assert_eq!(pads.count(), 2);
    }

    #[test]
    fn menu_input_started_ignores_drift_holds_and_releases() {
        let idle = Controls::default();
        for action in [
            Controls {
                south: true,
                ..idle
            },
            Controls { up: true, ..idle },
            Controls {
                left_x: -15000,
                ..idle
            },
            Controls {
                right_y: 15000,
                ..idle
            },
            Controls {
                right_trigger: 128,
                ..idle
            },
        ] {
            assert!(menu_input_started(idle, action));
            assert!(!menu_input_started(action, action));
            assert!(!menu_input_started(action, idle));
        }
        let drift = Controls {
            left_x: 1000,
            right_y: -2000,
            left_trigger: 5,
            ..idle
        };
        assert!(!menu_input_started(idle, drift));
    }

    #[test]
    fn physical_pad_preempts_the_touch_slot_until_disconnected() {
        let shared = Arc::new(Shared::default());
        shared.list().touch_enabled = true;
        let mut pads = AndroidPads {
            shared: shared.clone(),
        };
        let mut state = [0; 16];
        assert_eq!(pads.count(), 1);
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        assert_eq!(pads.set_state(0, 1, 0), ERROR_SUCCESS);
        let mut physical = Pad::new(12, 1, AxisLayout::default(), Vibrators::None);
        physical.model.key(KEYCODE_BUTTON_B, true);
        physical.refresh();
        shared.list().add(physical);
        assert_eq!(pads.count(), 1);
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        assert_eq!(
            super::super::PadState::from_bytes(&state).buttons,
            buttons::B
        );
        shared.list().mark_gone(12);
        assert_eq!(pads.count(), 1);
        assert_eq!(pads.get_state(0, &mut state), ERROR_SUCCESS);
        assert_eq!(super::super::PadState::from_bytes(&state).buttons, 0);
        assert_eq!(pads.get_state(1, &mut state), ERROR_DEVICE_NOT_CONNECTED);
    }

    #[test]
    fn rumble_amplitude_and_resend_timing() {
        assert_eq!(motor_amplitude(0), 0);
        assert_eq!(motor_amplitude(0x00ff), 0);
        assert_eq!(motor_amplitude(0x0100), 1);
        assert_eq!(motor_amplitude(0xffff), 255);
        assert_eq!(single_motor_amplitude(0, 0), 0);
        assert_eq!(single_motor_amplitude(0xffff, 0xffff), 255);
        assert_eq!(single_motor_amplitude(0x0100, 0), 1);
        assert_eq!(single_motor_amplitude(0, 0x0100), 1);

        let mut pad = Pad::new(1, 1, AxisLayout::default(), Vibrators::None);
        pad.can_rumble = true;
        let now = Instant::now();
        assert!(pad.rumble_due(now).is_none());
        pad.wanted = (0x8000, 0);
        assert_eq!(pad.rumble_due(now).unwrap().speeds, (0x8000, 0));
        pad.sent = (0x8000, 0);
        pad.sent_at = Some(now);
        assert!(pad
            .rumble_due(now + RUMBLE_AGAIN - Duration::from_millis(1))
            .is_none());
        assert_eq!(
            pad.rumble_due(now + RUMBLE_AGAIN).unwrap().speeds,
            (0x8000, 0)
        );
        pad.gone = true;
        assert!(pad.rumble_due(now + RUMBLE_AGAIN).is_none());
    }
}

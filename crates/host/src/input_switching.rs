//! Select controls without disconnecting the controller or changing the game's INI setting.

use engine::prelude::*;
use engine_platform::xinput::PadState;
use std::sync::atomic::{AtomicBool, Ordering::Relaxed};

pub const FIX: crate::fixes::Fix = crate::fixes::Fix {
    name: "automatic input switching",
    env: "NV_AUTO_INPUT_SWITCHING",
    addresses: &[0x004b_71d0, 0x00a2_3010],
    summary: "new keyboard, mouse or controller input selects those controls",
    install,
};

// The window is sampled before the game's XInput poll. A fresh pad action in
// the same frame wins; a held input on either device cannot take focus back.
static KEYBOARD_MOUSE: AtomicBool = AtomicBool::new(false);

pub(crate) fn keyboard_mouse_activity() {
    KEYBOARD_MOUSE.store(true, Relaxed);
}

fn install(e: &mut Engine) {
    KEYBOARD_MOUSE.store(false, Relaxed);
    let (at, f) = engine::entry!(0x00a2_3010, poll_controls(Ptr));
    e.register(at, f);
    let (at, f) = engine::entry!(0x004b_71d0, platform_swap() -> bool);
    e.register(at, f);
}

fn platform_swap(e: &mut Engine) -> bool {
    !KEYBOARD_MOUSE.load(Relaxed) && engine::engine_typed::game_update::readers::platform_swap(e)
}

fn poll_controls(e: &mut Engine, this: Ptr) {
    engine::units::bsdevices::xcontrols::poll_with_pad_selection(e, this, |e, last, current| {
        if !KEYBOARD_MOUSE.load(Relaxed) {
            return true;
        }
        let read = |addr| {
            let mut bytes = [0; 16];
            e.mem.read(addr, &mut bytes);
            PadState::from_bytes(&bytes)
        };
        if !pad_action(read(last), read(current)) {
            return false;
        }
        KEYBOARD_MOUSE.store(false, Relaxed);
        true
    });
}

/// XInput's left/right stick dead zones and trigger threshold. Ignore packet
/// changes alone: stick drift can produce a new packet every poll.
fn pad_action(before: PadState, now: PadState) -> bool {
    let crossed = |old: i16, new: i16, dead: i16| {
        (old <= dead && new > dead) || (old >= -dead && new < -dead)
    };
    let trigger = |old, new| old <= 30 && new > 30;
    now.buttons & !before.buttons != 0
        || crossed(before.thumb_lx, now.thumb_lx, 7849)
        || crossed(before.thumb_ly, now.thumb_ly, 7849)
        || crossed(before.thumb_rx, now.thumb_rx, 8689)
        || crossed(before.thumb_ry, now.thumb_ry, 8689)
        || trigger(before.left_trigger, now.left_trigger)
        || trigger(before.right_trigger, now.right_trigger)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn analog_input_must_cross_a_dead_zone() {
        let idle = PadState::default();
        let drift = PadState {
            packet: 1,
            thumb_lx: 7849,
            thumb_ry: -8689,
            left_trigger: 30,
            ..idle
        };
        assert!(!pad_action(idle, drift));
        for active in [
            PadState {
                thumb_lx: 7850,
                ..drift
            },
            PadState {
                thumb_ry: -8690,
                ..drift
            },
            PadState {
                left_trigger: 31,
                ..drift
            },
        ] {
            assert!(pad_action(drift, active));
            assert!(!pad_action(active, active));
            assert!(!pad_action(active, idle));
        }
    }

    #[test]
    fn poll_and_menu_switch_together_without_losing_pad_history() {
        let mut e = Engine::new();
        e.map(0x011f_3000, 0x1000);
        e.map(0x011d_8000, 0x1000);
        e.mem.set_u8(0x011d_8a84, 1);
        e.mem.set_u8(0x011d_8c50, 0);
        let controls = e.mem.alloc(0x2000);
        e.mem.write(controls, &[0; 0x2000]);
        install(&mut e);
        let poll = |e: &mut Engine, buttons, selected| {
            let pad = PadState {
                buttons,
                ..Default::default()
            };
            e.register_double(0x009f_996e, move |e, args| {
                e.mem.write(args[1], &pad.to_bytes());
                Ret::default()
            });
            e.call(0x00a2_3010, &args![controls]);
            assert_eq!(e.mem.u8(0x011f_35c8) != 0, selected);
            assert_eq!(e.call(0x004b_71d0, &[]).bool(), selected);
        };
        poll(&mut e, 1, true);
        keyboard_mouse_activity();
        poll(&mut e, 1, false);
        poll(&mut e, 0, false);
        poll(&mut e, 1, true);
        poll(&mut e, 0, true);
        e.mem.set_u8(controls, 1);
        e.mem.set_u8(0x011d_8c50, 1);
        poll(&mut e, 2, false);
    }
}

//! Physical keyboard/mouse activity selects those controls until a new pad action.
//! A tap outside the virtual pad selects the pointer in menus only.
//! The game otherwise hides its cursor when a pad is present (`InterfaceManager::Idle`, `0070c4a0`).

use engine::prelude::*;
use engine_platform::d3d9real;

/// Let the original poll keep reading both devices, including the previous pad state.
/// Only change which controls the game uses, never the XInput connection or INI setting.
fn poll_controls(e: &mut Engine, this: Ptr) {
    engine::units::bsdevices::xcontrols::poll_with_pad_selection(e, this, pad_selected);
}

// Android already saw the edges in the window event queue, including their order
// relative to touch. Desktop instead compares the game's two XInput snapshots.
#[cfg(target_os = "android")]
fn pad_selected(_: &Engine, _: u32, _: u32) -> bool {
    !d3d9real::keyboard_mouse_active()
}

#[cfg(not(target_os = "android"))]
fn pad_selected(e: &Engine, last: u32, current: u32) -> bool {
    if !d3d9real::keyboard_mouse_active() {
        return true;
    }
    if !pad_action(e, last, current) {
        return false;
    }
    d3d9real::polled_pad_activity();
    true
}

#[cfg(not(target_os = "android"))]
fn pad_action(e: &Engine, last: u32, current: u32) -> bool {
    use engine_platform::xinput::PadState;
    let read = |addr| {
        let mut bytes = [0; 16];
        e.mem.read(addr, &mut bytes);
        PadState::from_bytes(&bytes)
    };
    read(current).action_started(read(last))
}

/// The manager's singleton (`MANAGER_SINGLETON`) and its `cMenuMode` word (`+0xc`): 1 in the game,
/// another value while a menu is open.
const MANAGER_SINGLETON: u32 = 0x011d_8a80;
const MENU_MODE: u32 = 0x0c;
/// `cMenuMode` in the game itself (no menu open).
const GAME_MODE: u32 = 1;
/// `bHas360Controller` (also the platform swap's switch) and the setting's bytes (`004b71d0`).
const PLATFORM_SWAP_ENABLED: u32 = 0x011d_8a84;
const PLATFORM_SWAP_SETTING: u32 = 0x011d_8c4c;

/// The pad query the menus read while it is true (`004b71d0`): the real answer unless a finger
/// has selected the pointer in an open menu.
fn pad_in_use_for_menus(e: &Engine, touch_pointer: bool) -> bool {
    if touch_pointer && menu_open(e) {
        return false;
    }
    // `004b71d0`'s own answer (`readers::platform_swap`), in place: the row replaces that entry,
    // so it cannot call it.
    e.mem.u8(PLATFORM_SWAP_ENABLED) != 0 && e.mem.u8(PLATFORM_SWAP_SETTING + 4) == 0
}

/// Whether the interface manager exists and is not in the game itself.
fn menu_open(e: &Engine) -> bool {
    let manager = e.mem.u32(MANAGER_SINGLETON);
    manager != 0 && e.mem.u32(manager.wrapping_add(MENU_MODE)) != GAME_MODE
}

/// The touch layout follows the guest even when automatic input switching is disabled.
/// Before the manager exists, keep direct taps available for startup screens.
#[cfg(target_os = "android")]
pub(crate) fn sample_touch(e: &mut Engine) {
    let in_game =
        e.mem.is_mapped(MANAGER_SINGLETON) && e.mem.u32(MANAGER_SINGLETON) != 0 && !menu_open(e);
    d3d9_wgpu::touch_pad::set_menu(!in_game);
    e.touch_look = engine_platform::xinput::android::touch_camera_turn(!in_game);
}

/// [`pad_in_use_for_menus`] with the window layer's menu input mode.
fn platform_swap_with_touch(e: &mut Engine) -> bool {
    !d3d9real::keyboard_mouse_active() && pad_in_use_for_menus(e, d3d9real::touch_pointer_active())
}

pub const FIX: crate::fixes::Fix = crate::fixes::Fix {
    name: "automatic input switching",
    env: "NV_TOUCH_POINTER",
    addresses: &[0x004b_71d0, 0x00a2_3010],
    summary: "keyboard and mouse switch with controller input; touch selects the menu pointer",
    install,
};

fn install(e: &mut Engine) {
    let (at, f) = engine::entry!(0x00a2_3010, poll_controls(Ptr));
    e.register(at, f);
    let (at, f) = engine::entry!(0x004b_71d0, platform_swap_with_touch() -> bool);
    e.register(at, f);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(not(target_os = "android"))]
    #[test]
    fn poll_distinguishes_new_pad_input_from_noise_holds_and_release() {
        use engine_platform::xinput::PadState;
        let mut e = Engine::new();
        e.map(0x011f_3000, 0x1000);
        let mut pad = PadState {
            packet: 1,
            thumb_lx: 400,
            ..Default::default()
        };
        let controls = e.mem.alloc(0x2000);
        e.mem.write(controls, &[0; 0x2000]);
        let mut poll = |pad: PadState| {
            e.register_double(0x009f_996e, move |e, args| {
                e.mem.write(args[1], &pad.to_bytes());
                Ret::default()
            });
            // Start each poll in mouse mode, even after a button was pressed.
            engine::units::bsdevices::xcontrols::poll_with_pad_selection(
                &mut e,
                Ptr::new(controls),
                pad_action,
            );
            e.mem.u8(0x011f_35c8) != 0
        };
        assert!(!poll(pad));
        pad.buttons = 1;
        assert!(poll(pad));
        assert!(!poll(pad));
        pad.buttons = 0;
        assert!(!poll(pad));
    }

    /// The pointer changes the menu's mode without disabling the pad during gameplay.
    #[test]
    fn a_touch_selected_pointer_is_not_a_pad_in_a_menu() {
        let mut e = Engine::new();
        e.map(
            MANAGER_SINGLETON,
            PLATFORM_SWAP_SETTING + 8 - MANAGER_SINGLETON,
        );
        e.mem.set_u8(PLATFORM_SWAP_ENABLED, 1);
        e.mem.set_u8(PLATFORM_SWAP_SETTING + 4, 0);
        let manager = e.mem.alloc(0x40);
        e.mem.set_u32(MANAGER_SINGLETON, manager);
        e.mem.set_u32(manager + MENU_MODE, GAME_MODE);
        assert!(pad_in_use_for_menus(&e, false), "the game's own");
        assert!(pad_in_use_for_menus(&e, true), "a finger in the game");
        e.mem.set_u32(manager + MENU_MODE, 2);
        assert!(pad_in_use_for_menus(&e, false), "a menu, no finger");
        assert!(!pad_in_use_for_menus(&e, true), "a finger in a menu");
        e.mem.set_u32(MANAGER_SINGLETON, 0);
        assert!(pad_in_use_for_menus(&e, true), "no manager yet");
    }
}

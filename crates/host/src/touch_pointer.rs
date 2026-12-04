//! In menus, a touch outside the virtual pad selects the pointer until the player uses a pad.
//! The game otherwise hides its cursor when a pad is present (`InterfaceManager::Idle`, `0070c4a0`).

use engine::prelude::*;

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

/// [`pad_in_use_for_menus`] with the window layer's menu input mode.
fn platform_swap_with_touch(e: &mut Engine) -> bool {
    pad_in_use_for_menus(e, engine_platform::d3d9real::touch_pointer_active())
}

pub const FIX: crate::fixes::Fix = crate::fixes::Fix {
    name: "touch pointer in the menus",
    env: "NV_TOUCH_POINTER",
    addresses: &[0x004b_71d0],
    summary: "touch selects the menu pointer until the player uses a controller",
    install,
};

fn install(e: &mut Engine) {
    let (at, f) = engine::entry!(0x004b_71d0, platform_swap_with_touch() -> bool);
    e.register(at, f);
}

#[cfg(test)]
mod tests {
    use super::*;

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

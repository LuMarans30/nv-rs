//! On ultrawide displays, scale the 16:9 `pause_background` mesh after `StartMenu::Create`.
//! The blur already covers the scene; only the dark/CRT layer needs scaling. The menu layout
//! is unchanged.

use crate::fixes::Fix;
use engine::prelude::*;
use engine::units::fallout_interface::startmenu::start_menu_create_covering;

/// `StartMenu::Create` (`007cb7d0`): reads `start_menu.xml` and builds the menu's tiles.
const START_MENU_CREATE: u32 = 0x007c_b7d0;

/// The row in [`crate::fixes::FIXES`].
pub const FIX: Fix = Fix {
    name: "the pause backdrop covers the screen",
    env: "NV_PAUSE_BACKDROP_COVERS_SCREEN",
    addresses: &[START_MENU_CREATE],
    summary: "the pause menu's darkened backdrop is the 16:9-authored mesh \
              Interface\\PauseScreen\\PauseScreen01.NIF, so on a display wider than 16:9 it stops \
              short of the edges; scale its node without moving the menu",
    install,
};

fn install(e: &mut Engine) {
    let (at, f) = engine::entry!(0x007c_b7d0, start_menu_create_covering(u8, u8) -> bool);
    e.register(at, f);
}

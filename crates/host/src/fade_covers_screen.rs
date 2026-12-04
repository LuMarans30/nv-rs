//! Scale the load fade by screen height to fill the fader camera's 960-unit frustum.
//! The original scales by width, leaving a gap on ultrawide displays.

use crate::fixes::Fix;
use engine::prelude::*;
use engine::units::fallout_interface::fadermanager::fader_manager_add_root_covering;

/// `FaderManager::AddRoot` (`007006c0`): makes the root the fader quads hang from, scaled for the
/// screen.
const FADER_ADD_ROOT: u32 = 0x0070_06c0;

/// The row in [`crate::fixes::FIXES`].
pub const FIX: Fix = Fix {
    name: "the load's fade covers the screen",
    env: "NV_FADE_COVERS_SCREEN",
    addresses: &[FADER_ADD_ROOT],
    summary: "the fader's root is scaled to the screen's own height instead of the original's \
              1280-wide reference, so a cell load fades the whole screen on a display wider than \
              16:9 (the original leaves a border: 87% of it at 2620x1280)",
    install,
};

fn install(e: &mut Engine) {
    let (at, f) = engine::entry!(
        0x0070_06c0,
        fader_manager_add_root_covering(
            Ptr<engine::units::fallout_interface::fadermanager::FaderManager>,
            Ptr,
            f32,
            bool,
        )
    );
    e.register(at, f);
}

//! NativeActivity entry. Winit owns the activity's native thread; the host runs the guest on a
//! separate thread. Finish configuring the environment before starting either the renderer or
//! the guest. Without an installation, use the stand-alone first-light window instead.

use std::path::{Path, PathBuf};

use host::fixes::Choice;
use winit::platform::android::activity::AndroidApp;

use crate::{first_light, logcat, profile};

/// Invoked by android-activity with its own opaque `AndroidApp`.
#[allow(improper_ctypes_definitions)]
#[no_mangle]
pub extern "C" fn android_main(app: AndroidApp) {
    logcat::redirect_stdout_to_launch_log();
    logcat::stage("android_main");
    let files = app.internal_data_path();
    logcat::info(&format!(
        "nv-rs: android_main, SDK {}, inner data {}",
        AndroidApp::sdk_version(),
        files
            .as_deref()
            .map_or_else(|| "(none)".into(), |p| p.display().to_string())
    ));
    engine_platform::d3d9real::set_android_app(app.clone());
    let Some(files) = files else {
        logcat::warn("nv-rs: no app files directory; showing first light");
        return first_light::run(app);
    };
    logcat::stage("opening the player data folder");
    // Play prepared this overlay under the session lock. Both virtual Documents paths are
    // routed to the user's same SAF folder; the mod profile has its own generated plugins.txt.
    let profile = engine_platform::machine_table::profile();
    let modded = profile == "mods";
    let documents = files
        .join(".local/share/nv-rs")
        .join(profile)
        .join("Documents/My Games/FalloutNV");
    if let Err(e) = engine_platform::profile_io::install(&app, documents.clone()) {
        logcat::warn(&format!(
            "nv-rs: could not open the selected player data folder: {e}"
        ));
        host::end_process(1);
    }
    logcat::stage("opening the game files folder");
    // The installation and (when the mod profile is on) the enabled mods, read in place from the
    // selected SAF trees: the launcher's packed index and the trees' Java handles.
    if let Err(e) = engine_platform::game_io::install(&app, files.join("game"), modded) {
        logcat::warn(&format!(
            "nv-rs: could not open the selected game folder: {e}"
        ));
        host::end_process(1);
    }
    configure_environment(&files, &documents);

    // One virtual root for both profiles: `game_io` already holds the mod overlay in priority
    // order when `modded`, so the paths below are the same either way.
    let folder = files.join("game");
    let data = folder.join("Data");
    if !engine_platform::game_io::is_file(&data.join("FalloutNV.esm"))
        || !engine_platform::game_io::is_file(&host::game_exe(&data))
    {
        logcat::warn(&format!(
            "nv-rs: no game yet: put FalloutNV.exe and Data/ in {}",
            folder.display()
        ));
        logcat::stage("no game installation: first light");
        return first_light::run(app);
    }
    logcat::stage("starting the game thread");
    // Nothing here may touch SAF: `NativeActivity.onStart` blocks the Java UI thread until this
    // thread reaches the window layer, and a slow walk is what Android calls unresponsive. The
    // launcher indexed both trees; the INI is prepared on the game's own thread, below.
    host::run_on_main_thread(Box::new(move || run_game(data, documents, folder)));
}

fn configure_environment(files: &Path, documents: &Path) {
    std::env::set_var("HOME", files);
    std::env::set_var("NV_SAVE_OUT", documents.join("Saves"));
    std::env::set_var("NV_PREFS_OUT", documents.join("FalloutPrefs.ini"));
    std::env::set_var("NV_D3D9", "wgpu");
    std::env::set_var("NV_SOUND", "out");
    if std::env::var_os("NV_WGPU_CACHE").is_none() {
        std::env::set_var("NV_WGPU_CACHE", files.join(".local/share/nv-rs/wgpu-cache"));
    }

    // Same launch-for-play signal as Play.exe. No settings.ini is required: Choice::read
    // resolves the player's Fallout.ini and applies the shared INI/environment precedence.
    std::env::set_var("NV_SETTINGS", files.join("settings.ini"));
}

/// Let the guest consume deactivation and open its pause menu before parking its main loop.
/// Suspended frames are paced by the renderer (250 ms); parking immediately resumes unpaused.
const FRAMES_BEFORE_PARK: u32 = 6;

fn run_game(data: PathBuf, documents: PathBuf, folder: PathBuf) -> ! {
    logcat::stage("preparing the game's settings");
    let ini = documents.join("Fallout.ini");
    if let Err(e) = profile::prepare(&ini, &folder.join("Fallout_default.ini")) {
        logcat::warn(&format!("nv-rs: could not prepare Fallout.ini: {e}"));
    }
    let (console_allowed, [mode, depth, convergence]) = profile::launch_settings(&ini);
    d3d9_wgpu::stereo::configure(mode, depth, convergence);
    logcat::stage("checking the game installation");
    let game = host::check_installation(&data).and_then(|lines| {
        for line in lines {
            logcat::info(&format!("nv-rs: {line}"));
        }
        host::Host::start_with(&data, &Choice::read()?)
    });
    let mut game = game.unwrap_or_else(|e| {
        logcat::warn(&format!("nv-rs: the game did not start: {e}"));
        host::end_process(host::error_status(&e))
    });
    logcat::info(&format!("nv-rs: {}", game.describe()));
    logcat::stage("game loop running");
    game.at_main_end = Some(Box::new(|_: &host::Host, end| {
        host::run_exit_hooks();
        logcat::info(&format!("nv-rs: the game's main ended ({})", end.status()));
        host::end_process(end.status());
    }));
    game.end_if_main_ended();
    engine_platform::console_editor::set_gesture_enabled(console_allowed);
    let mut away = 0;
    loop {
        if d3d9_wgpu::is_suspended() {
            away += 1;
            if away > FRAMES_BEFORE_PARK {
                logcat::info("nv-rs: suspended: the game's loop is parked");
                d3d9_wgpu::wait_while_suspended();
                logcat::info("nv-rs: resumed: the game's loop goes on");
                away = 0;
            }
        } else {
            away = 0;
        }
        game.set_keys_down(&[]);
        game.mouse([0; 3], [false; 8]);
        if !game.main_frame() {
            break;
        }
        if game.repeatable_end() {
            host::end_process(0);
        }
    }
    logcat::warn("nv-rs: the game's frames ended without main ending");
    host::end_process(3)
}

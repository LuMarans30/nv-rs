//! Local mod archives and the enabled plugin list. Callers hold ProfileSession for
//! publication and launch preparation, never while the player answers installer questions.
use fomod::layout::{layout, Layout, Listing};
use mod_install::{installs, overlay};
use std::{fs, io, path::Path};

mod wizard;

// Keep the exact engine-provided exceptions in sync with Android's DllWarnings.
// A third-party plugin can also start with nvse_, so never allow a whole prefix.
fn unsupported_dll(path: &str) -> Option<&str> {
    let name = path
        .rsplit(['/', '\\'])
        .next()?
        .trim_end_matches([' ', '.']);
    if !name.rsplit_once('.')?.1.eq_ignore_ascii_case("dll") {
        return None;
    }
    match name.to_ascii_lowercase().as_str() {
        "nvse_1_4.dll"
        | "nvse_1_4ng.dll"
        | "nvse_steam_loader.dll"
        | "jip_nvse.dll"
        | "ui_organizer.dll" => None,
        _ => Some(name),
    }
}

fn dll_error(name: &str) -> io::Error {
    let name: String = name
        .chars()
        .map(|c| if c.is_control() { '?' } else { c })
        .collect();
    io::Error::other(format!(
        "Cannot install this mod. Android does not support the Windows DLL {name}."
    ))
}

fn installable(dest: &str) -> bool {
    // Match PlayerDataTree.copyModDirectory at every depth, including .nv-rs-disabled.
    let mut parts = dest.split(['/', '\\']);
    let first = parts.next().unwrap_or_default();
    !first.starts_with('.')
        && !parts.any(|p| p.starts_with('.'))
        && !overlay::left_out(first, first != dest)
}

/// A plain archive returns a safe folder name. An empty answer hands the private stage to
/// the FOMOD wizard instead; no Data files have been extracted yet.
fn install(stage: &Path, filename: &str, room: u64) -> io::Result<String> {
    let archive = stage.join(".mod-import.tmp");
    let listing: Vec<_> = mod_archive::list(&archive)
        .map_err(|e| io::Error::other(e.player_text()))?
        .into_iter()
        .map(|entry| entry.path)
        .collect();
    // Reject the whole package, including optional and unselected installer branches,
    // before reading XML, scanning player files, extracting or prompting to overwrite.
    if let Some(name) = listing.iter().find_map(|path| unsupported_dll(path)) {
        return Err(dll_error(name));
    }
    let data = match layout(&listing).map_err(|e| io::Error::other(e.0))? {
        Layout::Plain { data, .. } => data,
        Layout::Unknown => {
            return Err(io::Error::other("No recognizable game Data files in this archive."));
        }
        Layout::Installer { config, info, prefix } => {
            wizard::prepare(stage, filename, &config, info.as_deref(), room, &listing, &prefix)?;
            return Ok(String::new());
        }
        Layout::Script { .. } => return Err(io::Error::other(
            "This mod uses script.cs. Android supports XML FOMOD installers, not downloaded scripts.",
        )),
    };
    let index = Listing::new(&listing).map_err(|e| io::Error::other(e.0))?;
    let wanted: Vec<_> = index
        .under(&data)
        .into_iter()
        .filter(|(dest, _)| installable(dest))
        .map(|(dest, source)| (source.to_owned(), dest))
        .collect();
    extract(stage, &wanted, room)?;
    Ok(installs::safe_name(stem(filename)))
}

fn stem(filename: &str) -> &str {
    Path::new(filename)
        .file_stem()
        .and_then(|n| n.to_str())
        .unwrap_or("Mod")
}

fn extract(stage: &Path, wanted: &[(String, String)], room: u64) -> io::Result<()> {
    if wanted.is_empty() {
        return Err(io::Error::other("This archive has no installable files."));
    }
    let staging = stage.join("extracted");
    fs::create_dir(&staging)?;
    let mut limits = mod_archive::Limits::default();
    limits.total = limits.total.min(room);
    let extracted = mod_archive::extract(&stage.join(".mod-import.tmp"), wanted, &staging, limits)
        .map_err(|e| io::Error::other(e.player_text()))?;
    if !extracted.missing.is_empty() || extracted.written.is_empty() {
        return Err(io::Error::other("The archive is missing game files."));
    }
    Ok(())
}

/// Android's modded `plugins.txt`, made from what the launcher read out of the selected SAF
/// trees: whether any mod is enabled at all, the official masters present in the installation's
/// and mods' Data folders, and each enabled mod's plugin header in priority order. No game file
/// is copied: the native game reads them in place (`engine_platform::game_io`).
fn prepare_overlay(
    files: &Path,
    has_enabled_mods: bool,
    official_masters: Vec<String>,
    plugins: Vec<(String, Vec<u8>)>,
    code_page_setting: Option<&str>,
) -> io::Result<String> {
    let profiles = files.join(".local/share/nv-rs");
    let relative = Path::new("AppData/Local/FalloutNV/plugins.txt");
    let base_plugins = profiles.join("game").join(relative);
    let mod_plugins = profiles.join("mods").join(relative);

    if !has_enabled_mods {
        // Clear the list after disabling or removing the last mod.
        if mod_plugins.try_exists()? {
            fs::remove_file(&mod_plugins)?;
        }
        return Ok("game".into());
    }

    let present: std::collections::BTreeSet<String> = official_masters
        .into_iter()
        .map(|name| name.to_ascii_lowercase())
        .collect();
    let bytes = overlay::android_plugins_txt(&present, &plugins, &base_plugins, code_page_setting)
        .map_err(|e| io::Error::other(e.step))?;
    if let Some(parent) = mod_plugins.parent() {
        fs::create_dir_all(parent)?;
    }
    let temporary = mod_plugins.with_file_name("plugins.txt.part");
    fs::write(&temporary, &bytes)?;
    fs::rename(&temporary, &mod_plugins)?;
    Ok("mods".into())
}

#[cfg(test)]
mod tests;

#[cfg(target_os = "android")]
mod bridge {
    use super::*;
    use jni::{
        errors::ThrowRuntimeExAndDefault,
        objects::{JByteArray, JClass, JObjectArray, JString},
        sys::jboolean,
        EnvUnowned,
    };

    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_ModStore_request<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        files: JString<'a>,
        action: JString<'a>,
        arg: JString<'a>,
        room: i64,
    ) -> JString<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let files = files.try_to_string(env)?;
            let files = Path::new(&files);
            let action = action.try_to_string(env)?;
            let arg = arg.try_to_string(env)?;
            let result = match action.as_str() {
                "install" => install(files, &arg, room.max(0) as u64),
                "base-plugins" => {
                    wizard::base_plugins(files, std::env::var("NV_CODE_PAGE").ok().as_deref())
                }
                "step" => wizard::step(files, &arg, room.max(0) as u64),
                "finish" => wizard::finish(files, room.max(0) as u64),
                _ => Err(io::Error::other("Unknown mod action.")),
            };
            match result {
                Ok(text) => env.new_string(text),
                Err(e) => {
                    env.throw_new(
                        jni::jni_str!("java/io/IOException"),
                        jni::strings::JNIString::from(e.to_string()),
                    )?;
                    Err(jni::errors::Error::JavaException)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }

    /// The launcher's enabled SAF mods, without copying a game or mod file: writes the modded
    /// `plugins.txt` and answers which profile the game process starts.
    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_ModStore_prepareOverlay<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        files: JString<'a>,
        has_enabled_mods: jboolean,
        official_masters: JObjectArray<'a, JString<'a>>,
        plugin_names: JObjectArray<'a, JString<'a>>,
        plugin_headers: JObjectArray<'a, JByteArray<'a>>,
    ) -> JString<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let files = files.try_to_string(env)?;
            let mut official = Vec::with_capacity(official_masters.len(env)? as usize);
            for i in 0..official_masters.len(env)? {
                let name = official_masters.get_element(env, i)?;
                official.push(name.try_to_string(env)?);
                let _ = env.delete_local_ref(name);
            }
            let count = plugin_names.len(env)?;
            let mut plugins = Vec::with_capacity(count as usize);
            for i in 0..count {
                let name = plugin_names.get_element(env, i)?;
                let header = plugin_headers.get_element(env, i)?;
                plugins.push((name.try_to_string(env)?, env.convert_byte_array(&header)?));
                let _ = env.delete_local_ref(name);
                let _ = env.delete_local_ref(header);
            }
            let result = prepare_overlay(
                Path::new(&files),
                has_enabled_mods,
                official,
                plugins,
                std::env::var("NV_CODE_PAGE").ok().as_deref(),
            );
            match result {
                Ok(text) => env.new_string(text),
                Err(e) => {
                    env.throw_new(
                        jni::jni_str!("java/io/IOException"),
                        jni::strings::JNIString::from(e.to_string()),
                    )?;
                    Err(jni::errors::Error::JavaException)
                }
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }
}

//! Local, plain Data archives and the plugin list of the enabled mods. Callers hold
//! ProfileSession for mutations and launch preparation.
use fomod::layout::{layout, Layout, Listing};
use mod_install::{installs, overlay};
use std::{fs, io, path::Path};

// Shared with Android's GameImport.java. A disabled folder is never passed to the overlay.
const DISABLED: &str = ".nv-rs-disabled";

/// Extract into a fresh private staging directory. Java owns cleanup and SAF publication.
fn extract(staging: &Path, archive: &Path, filename: &str, room: u64) -> io::Result<String> {
    let listing: Vec<_> = mod_archive::list(archive)
        .map_err(|e| io::Error::other(e.player_text()))?
        .into_iter()
        .map(|entry| entry.path)
        .collect();
    let data = match layout(&listing).map_err(|e| io::Error::other(e.0))? {
        Layout::Plain { data, .. } => data,
        Layout::Unknown => {
            return Err(io::Error::other(
                "No recognizable game Data files in this archive.",
            ))
        }
        _ => {
            return Err(io::Error::other(
                "This archive needs an installer. Choose a plain Data archive instead.",
            ))
        }
    };
    let index = Listing::new(&listing).map_err(|e| io::Error::other(e.0))?;
    let wanted: Vec<_> = index
        .under(&data)
        .into_iter()
        .filter(|(dest, _)| {
            let first = dest.split(['/', '\\']).next().unwrap_or(dest);
            !first.eq_ignore_ascii_case(DISABLED) && !overlay::left_out(first, first != dest)
        })
        .map(|(dest, source)| (source.to_owned(), dest))
        .collect();
    if wanted.is_empty() {
        return Err(io::Error::other("This archive has no installable files."));
    }
    let name = installs::safe_name(
        Path::new(filename)
            .file_stem()
            .and_then(|n| n.to_str())
            .unwrap_or("Mod"),
    );
    fs::create_dir(staging)?;
    let mut limits = mod_archive::Limits::default();
    limits.total = limits.total.min(room);
    let extracted = mod_archive::extract(archive, &wanted, staging, limits)
        .map_err(|e| io::Error::other(e.player_text()))?;
    if !extracted.missing.is_empty() || extracted.written.is_empty() {
        return Err(io::Error::other("The archive is missing game files."));
    }
    Ok(name)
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
                "install" => extract(
                    &files.join("extracted"),
                    &files.join(".mod-import.tmp"),
                    &arg,
                    room.max(0) as u64,
                ),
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

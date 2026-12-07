//! Local, plain Data archives and synced Player data mods. Callers hold ProfileSession for
//! mutations and launch preparation.
use fomod::layout::{layout, Layout, Listing};
use mod_install::{fsops, installs, overlay};
use std::{
    collections::HashMap,
    fs, io,
    io::Read,
    path::{Path, PathBuf},
};

// Shared with Android's GameImport.java. A disabled folder is never passed to the overlay.
const DISABLED: &str = ".nv-rs-disabled";
const FOLDER_MODS: &str = "folder mods";
const ORDER: &str = ".nv-rs-order";
const MAX_ORDER_BYTES: u64 = 2_000_000;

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

fn read_folder_order(root: &Path) -> io::Result<String> {
    let path = root.join(ORDER);
    match fs::symlink_metadata(&path) {
        Ok(meta) if meta.is_file() => {}
        Ok(_) => return Err(io::Error::other("Mod order is not a regular file.")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(String::new()),
        Err(e) => return Err(e),
    }
    let mut order = String::new();
    fs::File::open(path)?
        .take(MAX_ORDER_BYTES + 1)
        .read_to_string(&mut order)?;
    if order.len() as u64 > MAX_ORDER_BYTES {
        return Err(io::Error::other("Mod order file is too large."));
    }
    Ok(order)
}

fn enabled_folder_mods(root: &Path) -> io::Result<Vec<PathBuf>> {
    let entries = match fs::read_dir(root) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
    };
    let order = read_folder_order(root)?;
    let mut priority = HashMap::new();
    for (index, name) in order.lines().enumerate() {
        priority.entry(name).or_insert(index);
    }
    let mut folders = Vec::new();
    for entry in entries {
        let entry = entry?;
        let file_name = entry.file_name();
        let name = file_name.to_string_lossy();
        if !name.starts_with('.') && fsops::valid_part(&name) && entry.file_type()?.is_dir() {
            let folder = entry.path();
            if !folder.join(DISABLED).try_exists()? {
                // The manifest names are already reconciled to their exact spelling by Java.
                // Rank actual directories only; never use manifest lines to construct paths.
                let rank = priority.get(name.as_ref()).copied().unwrap_or(usize::MAX);
                folders.push((rank, name.to_lowercase(), folder));
            }
        }
    }
    folders.sort_unstable();
    Ok(folders.into_iter().map(|(_, _, folder)| folder).collect())
}

fn prepare(files: &Path, code_page_setting: Option<&str>) -> io::Result<String> {
    let game = files.join("game");
    let folder_mods = files.join(FOLDER_MODS);
    let enabled = enabled_folder_mods(&folder_mods)?;
    let target = files.join("modgame");
    if enabled.is_empty() {
        // Clear the overlay after disabling or removing the last mod.
        let state = overlay::state_path(&target);
        let guard =
            fsops::Guard::new(&target, &[game, folder_mods], &[]).map_err(io::Error::other)?;
        fsops::act(&guard, fsops::Op::RemoveTree(&target))?;
        if state.try_exists()? {
            fs::remove_file(state)?;
        }
        return Ok("game".into());
    }
    let profiles = files.join(".local/share/nv-rs");
    let plugins = Path::new("AppData/Local/FalloutNV/plugins.txt");
    overlay::build_for_android(
        &game,
        &enabled,
        &target,
        &profiles.join("game").join(plugins),
        &profiles.join("mods").join(plugins),
        code_page_setting,
    )
    .map_err(|e| io::Error::other(e.step))?;
    Ok("mods".into())
}

#[cfg(test)]
mod tests;

#[cfg(target_os = "android")]
mod bridge {
    use super::*;
    use jni::{
        errors::ThrowRuntimeExAndDefault,
        objects::{JClass, JString},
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
                "prepare" => prepare(files, std::env::var("NV_CODE_PAGE").ok().as_deref()),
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
}

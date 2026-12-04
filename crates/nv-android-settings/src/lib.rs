//! Player settings are the profile's actual Fallout.ini, never a preference-store mirror.
#![cfg(any(target_os = "android", test))]

use game_profile::{game_ini, settings::ini_value};
use std::{collections::BTreeMap, fs, io, io::Write, path::Path};

const DISPLAY: &str = "nv-rs Display";
const FPS: &str = "bShowFrameRate";
const LIMIT: &str = "iFrameLimit";
#[cfg(test)]
const PROFILE: &str = ".local/share/nv-rs/game/Documents/My Games/FalloutNV/Fallout.ini";

fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg)
}

/// The old file is migration input only. Convert known values, never set the process environment.
fn migrate(text: &mut String, legacy: &str) -> String {
    let mut vars = BTreeMap::new();
    let mut skipped = Vec::new();
    for (i, line) in legacy.lines().map(str::trim).enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some((name, value)) = line.split_once('=') {
            vars.insert(name.trim(), value.trim());
        } else {
            skipped.push(format!("line {}", i + 1));
        }
    }
    let mut kept = Vec::new();
    let mut imported = 0;
    for (section, key, var, _) in game_ini::rows() {
        let Some(raw) = vars.remove(var) else {
            continue;
        };
        if ini_value(text, section, key).is_some() {
            kept.push(key);
            continue;
        }
        let value = match (key, raw) {
            ("sPreset", "fixes" | "vanilla") | ("sDrawItems", "check") => raw,
            ("bSteppedThreads", "real") => "0",
            ("bSteppedThreads", "stepped") => "1",
            ("sRenderer", "wgpu") => "vulkan",
            ("iFrameLimit" | "iMenuFrameLimit", _) if raw.parse::<u32>().is_ok() => raw,
            ("fAmbientOcclusionStrength", _) if raw.parse::<f32>().is_ok_and(f32::is_finite) => raw,
            (k, "0" | "1") if k.starts_with('b') || k == "sDrawItems" => raw,
            _ => {
                skipped.push(var.into());
                continue;
            }
        };
        *text = game_ini::set_key(text, section, key, value);
        imported += 1;
    }
    skipped.extend(vars.into_keys().map(String::from));
    let mut report = format!("Legacy settings: imported {imported}. Original file retained.");
    if !kept.is_empty() {
        report.push_str(&format!(" Kept INI values: {}.", kept.join(", ")));
    }
    if !skipped.is_empty() {
        report.push_str(&format!(" Not imported: {}.", skipped.join(", ")));
    }
    report
}

enum Ini<'a> {
    Read,
    Write(&'a [u8]),
}

/// Edits and legacy migration require the launcher's exclusive profile lock.
fn settings_with(
    files: &Path,
    fps: Option<bool>,
    limit: Option<u32>,
    may_migrate: bool,
    mut access: impl FnMut(Ini<'_>) -> io::Result<Option<Vec<u8>>>,
) -> io::Result<(bool, u32, String)> {
    if !may_migrate && (fps.is_some() || limit.is_some()) {
        return Err(invalid("The active game owns the profile"));
    }
    let (bytes, existing) = match access(Ini::Read)? {
        Some(b) => (b, true),
        None => {
            // Never install a settings-only INI in place of the game's full defaults.
            (fs::read(files.join("game/Fallout_default.ini")).map_err(|e| io::Error::new(e.kind(), format!("Install the game files (including Fallout_default.ini) to configure this profile: {e}")))?, false)
        }
    };
    let body = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(&bytes);
    if body.contains(&0) || body.starts_with(b"\xff\xfe") || body.starts_with(b"\xfe\xff") {
        return Err(invalid(
            "Fallout.ini must be 8-bit or UTF-8; file left unchanged",
        ));
    }
    // The edits insert ASCII only; retain both legacy bytes and any UTF-8 BOM.
    let mut text: String = body.iter().copied().map(char::from).collect();
    let marker = files.join(".nv-rs-env-import-v1");
    let mut pending = false;
    let report = match fs::read_to_string(&marker) {
        Ok(report) => report,
        Err(e) if e.kind() == io::ErrorKind::NotFound && !may_migrate => String::new(),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            match fs::read_to_string(files.join("nv-rs.env")) {
                Ok(old) => {
                    pending = true;
                    migrate(&mut text, &old)
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => String::new(),
                Err(e) => return Err(e),
            }
        }
        Err(e) => return Err(e),
    };
    if let Some(on) = fps {
        text = game_ini::set_key(&text, DISPLAY, FPS, if on { "1" } else { "0" });
    }
    if let Some(n) = limit {
        text = game_ini::set_key(&text, DISPLAY, LIMIT, &n.to_string());
    }
    let mut edited = bytes[..bytes.len() - body.len()].to_vec();
    edited.extend(text.chars().map(|c| c as u8));
    if edited != bytes || (!existing && (pending || fps.is_some() || limit.is_some())) {
        access(Ini::Write(&edited))?;
    }
    // Record completion only after a successful profile write. The original is never removed.
    if pending {
        replace(&marker, report.as_bytes())?;
    }
    let fps = ini_value(&text, DISPLAY, FPS) == Some("1");
    let limit = ini_value(&text, DISPLAY, LIMIT)
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    Ok((fps, limit, report))
}

fn replace(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let tmp = path.with_extension("launcher.tmp");
    let mut file = fs::File::create(&tmp)?;
    let written = file.write_all(bytes).and_then(|()| file.sync_all());
    drop(file);
    let result = written.and_then(|()| fs::rename(&tmp, path));
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}

#[cfg(test)]
fn settings(
    files: &Path,
    fps: Option<bool>,
    limit: Option<u32>,
    may_migrate: bool,
) -> io::Result<(bool, u32, String)> {
    let ini = files.join(PROFILE);
    settings_with(files, fps, limit, may_migrate, |op| match op {
        Ini::Read => match fs::read(&ini) {
            Ok(bytes) => Ok(Some(bytes)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        },
        Ini::Write(bytes) => {
            fs::create_dir_all(ini.parent().unwrap())?;
            replace(&ini, bytes)?;
            Ok(None)
        }
    })
}

#[cfg(target_os = "android")]
mod bridge {
    use super::*;
    use jni::{
        errors::ThrowRuntimeExAndDefault,
        jni_sig, jni_str,
        objects::{JByteArray, JClass, JObject, JString, JValue},
        refs::Reference,
        EnvUnowned,
    };

    /// First two lines are the effective values; the remainder is human-readable migration info.
    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_Profile_update<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        path: JString<'a>,
        tree: JObject<'a>,
        fps: i32,
        limit: i64,
        may_migrate: jni::sys::jboolean,
    ) -> JString<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let path = path.try_to_string(env)?;
            let result = match (fps, limit) {
                (-1..=1, -1..=4294967295) => settings_with(
                    Path::new(&path),
                    (fps >= 0).then_some(fps == 1),
                    u32::try_from(limit).ok(),
                    may_migrate,
                    |op| {
                        let perform = || -> jni::errors::Result<Option<Vec<u8>>> {
                            match op {
                                Ini::Read if tree.is_null() => Ok(None),
                                Ini::Read => {
                                    let bytes = env
                                        .call_method(
                                            &tree,
                                            jni_str!("readIni"),
                                            jni_sig!("()[B"),
                                            &[],
                                        )?
                                        .l()?;
                                    if bytes.is_null() {
                                        return Ok(None);
                                    }
                                    let bytes = JByteArray::cast_local(env, bytes)?;
                                    Ok(Some(env.convert_byte_array(&bytes)?))
                                }
                                Ini::Write(bytes) => {
                                    let ini = env.new_string("Fallout.ini")?;
                                    let bytes = env.byte_array_from_slice(bytes)?;
                                    env.call_method(
                                        &tree,
                                        jni_str!("writeFile"),
                                        jni_sig!("(Ljava/lang/String;[B)V"),
                                        &[JValue::Object(&ini), JValue::Object(&bytes)],
                                    )?
                                    .v()?;
                                    Ok(None)
                                }
                            }
                        };
                        let mut perform = perform;
                        perform().map_err(|e| io::Error::other(e.to_string()))
                    },
                ),
                _ => Err(invalid("Invalid frame rate setting")),
            };
            match result {
                Ok((fps, limit, report)) => {
                    env.new_string(format!("{}\n{limit}\n{report}", u8::from(fps)))
                }
                Err(_) if env.exception_check() => Err(jni::errors::Error::JavaException),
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

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn migration_preserves_existing_keys_and_excludes_diagnostics() {
        let mut ini = "[nv-rs Display]\r\nbShowFrameRate=0\r\niMenuFrameLimit=\r\n".to_owned();
        let report = migrate(
            &mut ini,
            "NV_SHOW_FPS=1\nNV_THREADS=stepped\nNV_FRAME_LIMIT=60\nNV_FRAME_LIMIT=30\n\
             NV_MENU_FRAME_LIMIT=60\nNV_PROFILE=1\nNV_AO=no",
        );
        assert_eq!(ini_value(&ini, DISPLAY, "iMenuFrameLimit"), Some(""));
        assert_eq!(ini_value(&ini, DISPLAY, FPS), Some("0"));
        assert_eq!(ini_value(&ini, DISPLAY, LIMIT), Some("30"));
        assert_eq!(
            ini_value(&ini, "nv-rs Threads", "bSteppedThreads"),
            Some("1")
        );
        assert!(report.contains("NV_PROFILE") && report.contains("NV_AO"));
    }
    #[test]
    fn settings_preserve_a_bom_and_edit_the_first_section_in_place() {
        let files = std::env::temp_dir().join(format!("nv-launcher-bom-{}", std::process::id()));
        let ini = files.join(PROFILE);
        fs::create_dir_all(ini.parent().unwrap()).unwrap();
        fs::write(
            &ini,
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=1\r\n; 日本語\r\n",
        )
        .unwrap();
        let (fps, _, _) = settings(&files, None, None, true).unwrap();
        settings(&files, Some(false), None, true).unwrap();
        let saved = fs::read_to_string(&ini).unwrap();
        fs::remove_dir_all(files).unwrap();
        assert!(fps);
        assert_eq!(
            saved,
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=0\r\n; 日本語\r\n"
        );
    }

    #[test]
    fn save_round_trip_and_one_time_import() {
        let files =
            std::env::temp_dir().join(format!("nv-launcher-settings-{}", std::process::id()));
        fs::create_dir_all(files.join("game")).unwrap();
        assert!(settings(&files, Some(true), None, true).is_err());
        let template = b"[General]\r\nname=Jos\xe9\r\n";
        fs::write(files.join("game/Fallout_default.ini"), template).unwrap();
        fs::write(files.join("nv-rs.env"), "NV_SHOW_FPS=1").unwrap();
        assert!(!settings(&files, None, None, false).unwrap().0);
        assert!(!files.join(PROFILE).exists());
        assert!(settings(&files, None, None, true).unwrap().0);
        fs::write(files.join("nv-rs.env"), "NV_FRAME_LIMIT=42").unwrap();
        assert_eq!(settings(&files, None, None, true).unwrap().1, 0);
        settings(&files, Some(false), Some(60), true).unwrap();
        let (fps, limit, _) = settings(&files, None, None, true).unwrap();
        assert!(!fps);
        assert_eq!(limit, 60);
        assert!(fs::read(files.join(PROFILE)).unwrap().starts_with(template));
        assert_eq!(
            fs::read(files.join("game/Fallout_default.ini")).unwrap(),
            template
        );
        fs::remove_dir_all(files).unwrap();
    }
}

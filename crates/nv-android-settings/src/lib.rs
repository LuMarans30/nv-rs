//! Player settings are the profile's actual Fallout.ini, never a preference-store mirror.
#![cfg(any(target_os = "android", test))]

mod mods;

use game_profile::{game_ini, settings::ini_value};
use std::{fs, io, path::Path};

const DISPLAY: &str = "nv-rs Display";
const FPS: &str = "bShowFrameRate";
const LIMIT: &str = "iFrameLimit";

fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg)
}

enum Ini<'a> {
    Read,
    Write(&'a [u8]),
}

/// The Java caller holds the exclusive profile lock for edits. Reads never write.
fn settings_with(
    files: &Path,
    fps: Option<bool>,
    limit: Option<u32>,
    mut access: impl FnMut(Ini<'_>) -> io::Result<Option<Vec<u8>>>,
) -> io::Result<(bool, u32)> {
    let (bytes, existing) = match access(Ini::Read)? {
        Some(b) => (b, true),
        None => (
            // Never install a settings-only INI in place of the game's full defaults.
            fs::read(files.join("game/Fallout_default.ini")).map_err(|e| {
                io::Error::new(e.kind(), format!("Import the game files (including Fallout_default.ini) to configure this profile: {e}"))
            })?,
            false,
        ),
    };
    let body = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(&bytes);
    if body.contains(&0) || body.starts_with(b"\xff\xfe") || body.starts_with(b"\xfe\xff") {
        return Err(invalid(
            "Fallout.ini must be 8-bit or UTF-8; file left unchanged",
        ));
    }
    // The edits insert ASCII only; retain the original encoding and any UTF-8 BOM.
    let mut text: String = body.iter().copied().map(char::from).collect();
    if let Some(on) = fps {
        text = game_ini::set_key(&text, DISPLAY, FPS, if on { "1" } else { "0" });
    }
    if let Some(n) = limit {
        text = game_ini::set_key(&text, DISPLAY, LIMIT, &n.to_string());
    }
    if fps.is_some() || limit.is_some() {
        let mut edited = bytes[..bytes.len() - body.len()].to_vec();
        edited.extend(text.chars().map(|c| c as u8));
        if !existing || edited != bytes {
            access(Ini::Write(&edited))?;
        }
    }
    let fps = ini_value(&text, DISPLAY, FPS) == Some("1");
    let limit = ini_value(&text, DISPLAY, LIMIT)
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    Ok((fps, limit))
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

    /// Returns the effective FPS display flag and frame limit, one value per line.
    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_Profile_update<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        path: JString<'a>,
        tree: JObject<'a>,
        fps: i32,
        limit: i64,
    ) -> JString<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let path = path.try_to_string(env)?;
            let result = match (fps, limit) {
                (-1..=1, -1..=4294967295) => settings_with(
                    Path::new(&path),
                    (fps >= 0).then_some(fps == 1),
                    u32::try_from(limit).ok(),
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
                Ok((fps, limit)) => env.new_string(format!("{}\n{limit}", u8::from(fps))),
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

    fn access(profile: &mut Option<Vec<u8>>, op: Ini<'_>) -> io::Result<Option<Vec<u8>>> {
        match op {
            Ini::Read => Ok(profile.clone()),
            Ini::Write(bytes) => {
                *profile = Some(bytes.to_vec());
                Ok(None)
            }
        }
    }

    #[test]
    fn settings_preserve_a_bom_and_edit_the_first_section_in_place() {
        let mut profile = Some(
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=1\r\n; 日本語\r\n"
                .as_bytes()
                .to_vec(),
        );
        let settings = settings_with(Path::new(""), Some(false), None, |op| {
            access(&mut profile, op)
        })
        .unwrap();
        assert_eq!(settings, (false, 0));
        assert_eq!(
            profile.unwrap(),
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=0\r\n; 日本語\r\n".as_bytes()
        );
    }

    #[test]
    fn reads_do_not_write_and_first_edit_uses_game_defaults() {
        let files =
            std::env::temp_dir().join(format!("nv-launcher-settings-{}", std::process::id()));
        fs::create_dir_all(files.join("game")).unwrap();
        let mut profile = None;
        assert!(settings_with(&files, Some(true), None, |op| access(&mut profile, op)).is_err());
        let template = b"[General]\r\nname=Jos\xe9\r\n";
        fs::write(files.join("game/Fallout_default.ini"), template).unwrap();
        let result = settings_with(&files, None, None, |op| access(&mut profile, op)).unwrap();
        assert_eq!(result, (false, 0));
        assert!(profile.is_none());
        settings_with(&files, Some(false), Some(60), |op| access(&mut profile, op)).unwrap();
        let result = settings_with(&files, None, None, |op| access(&mut profile, op)).unwrap();
        assert_eq!(result, (false, 60));
        assert!(profile.unwrap().starts_with(template));
        assert_eq!(
            fs::read(files.join("game/Fallout_default.ini")).unwrap(),
            template
        );
        fs::remove_dir_all(files).unwrap();
    }
}

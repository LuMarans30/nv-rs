//! Player settings are the profile's actual Fallout.ini, never a preference-store mirror.
#![cfg(any(target_os = "android", test))]

mod mods;

use game_profile::{game_ini, settings::ini_value};
use std::io;

const DISPLAY: &str = "nv-rs Display";
const FPS: &str = "bShowFrameRate";
const LIMIT: &str = "iFrameLimit";

fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg)
}

enum Ini<'a> {
    Read,
    Write(&'a [u8]),
    /// The game's `Fallout_default.ini`, asked only when the profile has no INI yet: on Android
    /// the launcher reads it out of the selected SAF folder, never a copy.
    Default,
}

/// The Java caller holds the exclusive profile lock for edits. Reads never write.
fn settings_with(
    fps: Option<bool>,
    limit: Option<u32>,
    mut access: impl FnMut(Ini<'_>) -> io::Result<Option<Vec<u8>>>,
) -> io::Result<(bool, u32)> {
    let (bytes, existing) = match access(Ini::Read)? {
        Some(b) => (b, true),
        None => (
            // Never install a settings-only INI in place of the game's full defaults.
            access(Ini::Default)?.ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::NotFound,
                    "Select the game folder (including Fallout_default.ini) to configure this profile",
                )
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
        _path: JString<'a>,
        tree: JObject<'a>,
        game: JObject<'a>,
        fps: i32,
        limit: i64,
    ) -> JString<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let result = match (fps, limit) {
                (-1..=1, -1..=4294967295) => settings_with(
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
                                Ini::Default => {
                                    if game.is_null() {
                                        return Ok(None);
                                    }
                                    let bytes = env
                                        .call_method(
                                            &game,
                                            jni_str!("readDefaultIni"),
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

    fn access(
        profile: &mut Option<Vec<u8>>,
        default: &Option<Vec<u8>>,
        op: Ini<'_>,
    ) -> io::Result<Option<Vec<u8>>> {
        match op {
            Ini::Read => Ok(profile.clone()),
            Ini::Write(bytes) => {
                *profile = Some(bytes.to_vec());
                Ok(None)
            }
            Ini::Default => Ok(default.clone()),
        }
    }

    #[test]
    fn settings_preserve_a_bom_and_edit_the_first_section_in_place() {
        let mut profile = Some(
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=1\r\n; 日本語\r\n"
                .as_bytes()
                .to_vec(),
        );
        let default = None;
        let settings =
            settings_with(Some(false), None, |op| access(&mut profile, &default, op)).unwrap();
        assert_eq!(settings, (false, 0));
        assert_eq!(
            profile.unwrap(),
            "\u{feff}[nv-rs Display]\r\nbShowFrameRate=0\r\n; 日本語\r\n".as_bytes()
        );
    }

    #[test]
    fn reads_do_not_write_and_first_edit_uses_the_game_defaults() {
        // The launcher supplies these bytes from the selected SAF folder, never a copy.
        let mut default_ini: Option<Vec<u8>> = None;
        let mut profile = None;
        let run = |profile: &mut Option<Vec<u8>>, default_ini: &Option<Vec<u8>>, fps, limit| {
            settings_with(fps, limit, |op| access(profile, default_ini, op))
        };
        assert!(run(&mut profile, &default_ini, Some(true), None).is_err());
        let template = b"[General]\r\nname=Jos\xe9\r\n".to_vec();
        default_ini = Some(template.clone());
        let result = run(&mut profile, &default_ini, None, None).unwrap();
        assert_eq!(result, (false, 0));
        assert!(profile.is_none());
        run(&mut profile, &default_ini, Some(false), Some(60)).unwrap();
        let result = run(&mut profile, &default_ini, None, None).unwrap();
        assert_eq!(result, (false, 60));
        assert!(profile.unwrap().starts_with(&template));
        assert_eq!(default_ini.unwrap(), template);
    }
}

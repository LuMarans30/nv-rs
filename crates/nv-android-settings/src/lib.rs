//! Player settings are the profile's actual INIs, never a preference-store mirror.
#![cfg(any(target_os = "android", test))]

mod mods;
// The pad's geometry and artwork are pure Rust. Don't link wgpu or start the engine
// in the launcher; the runtime input/visibility exports aren't needed here.
#[path = "../../d3d9-wgpu/src/touch_pad.rs"]
#[allow(dead_code, unused_imports)]
mod touch_pad;

use game_profile::{game_ini, settings::ini_value, stereo};
use std::io;

fn invalid(msg: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg)
}

// Order matches Profile.java. -1 in a request leaves a key alone, including
// hand-written values outside the launcher's choices. Strength is in percent.
const DISPLAY: [&str; 10] = [
    "bShowFrameRate",
    "iFrameLimit",
    "bAmbientOcclusion",
    "fAmbientOcclusionStrength",
    "bSunShadows",
    "bSunLightFromSky",
    "bSunShadowsCharacters",
    stereo::MODE.name,
    stereo::DEPTH.name,
    stereo::CONVERGENCE.name,
];
const PREFS: [&str; 3] = ["iSize W", "iSize H", "iMaxAnisotropy"];
const COUNT: usize = DISPLAY.len() + PREFS.len();

fn edit(bytes: &[u8], prefs: bool, fields: &mut [i64; COUNT]) -> io::Result<Option<Vec<u8>>> {
    let body = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(bytes);
    if body.contains(&0) || body.starts_with(b"\xff\xfe") || body.starts_with(b"\xfe\xff") {
        return Err(invalid(
            "Display INIs must be 8-bit or UTF-8; files left unchanged",
        ));
    }
    let (section, keys, values) = if prefs {
        ("Display", &PREFS[..], &mut fields[DISPLAY.len()..])
    } else {
        ("nv-rs Display", &DISPLAY[..], &mut fields[..DISPLAY.len()])
    };
    // The edits insert ASCII only; retain the original encoding and any UTF-8 BOM.
    let mut text: String = body.iter().copied().map(char::from).collect();
    let mut changed = false;
    for (&key, value) in keys.iter().zip(values) {
        let stereo = stereo::FIELDS.into_iter().find(|f| f.name == key);
        if *value != -1 {
            let formatted = match key {
                _ if stereo.is_some_and(|field| field.accepts(*value)) => value.to_string(),
                "iSize W" | "iSize H" if (1..=16384).contains(value) => value.to_string(),
                "iMaxAnisotropy" if matches!(*value, 0 | 2 | 4 | 8 | 15) => value.to_string(),
                "iFrameLimit" if u32::try_from(*value).is_ok() => value.to_string(),
                "fAmbientOcclusionStrength" if (10..=100).contains(value) => {
                    format!("{:.2}", *value as f32 / 100.)
                }
                _ if key.starts_with('b') && matches!(*value, 0 | 1) => value.to_string(),
                _ => return Err(invalid("Invalid display setting")),
            };
            text = game_ini::set_key(&text, section, key, &formatted);
            changed = true;
        }
        let raw = ini_value(&text, section, key).unwrap_or_default();
        if let Some(field) = stereo {
            *value = field.parse(raw).into();
            continue;
        }
        *value = match key {
            "fAmbientOcclusionStrength" => (raw
                .parse::<f32>()
                .ok()
                .filter(|v| v.is_finite())
                .unwrap_or(0.7)
                .clamp(0.1, 1.)
                * 100.)
                .round() as i64,
            "iMaxAnisotropy" => raw.parse::<u32>().map(i64::from).unwrap_or(-1),
            "bSunLightFromSky" | "bSunShadowsCharacters" => i64::from(raw != "0"),
            _ if key.starts_with('b') => i64::from(raw == "1"),
            _ => raw.parse::<u32>().unwrap_or(0).into(),
        };
    }
    if !changed {
        return Ok(None);
    }
    let mut edited = bytes[..bytes.len() - body.len()].to_vec();
    edited.extend(text.chars().map(|c| c as u8));
    Ok(Some(edited))
}

#[cfg(target_os = "android")]
mod bridge {
    use super::*;
    use jni::{
        errors::ThrowRuntimeExAndDefault,
        objects::{JByteArray, JClass, JFloatArray, JLongArray, JString},
        EnvUnowned,
    };

    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_Profile_update<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        input: JByteArray<'a>,
        prefs: bool,
        values: JLongArray<'a>,
    ) -> JByteArray<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            let mut fields = [-1; COUNT];
            values.get_region(env, 0, &mut fields)?;
            let bytes = env.convert_byte_array(&input)?;
            let result = match edit(&bytes, prefs, &mut fields) {
                Ok(Some(out)) => env.byte_array_from_slice(&out)?,
                Ok(None) => JByteArray::default(),
                Err(e) => {
                    env.throw_new(
                        jni::jni_str!("java/io/IOException"),
                        jni::strings::JNIString::from(e.to_string()),
                    )?;
                    return Err(jni::errors::Error::JavaException);
                }
            };
            values.set_region(env, 0, &fields)?;
            Ok(result)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }

    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_TouchLayoutActivity_atlas<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        info: jni::objects::JIntArray<'a>,
    ) -> JByteArray<'a> {
        env.with_env(|env| -> jni::errors::Result<_> {
            use touch_pad::artwork;
            let (w, h, rgba) = artwork::image();
            info.set_region(
                env,
                0,
                &[
                    w as i32,
                    h as i32,
                    artwork::TILE as i32,
                    artwork::MAX_QUADS as i32,
                ],
            )?;
            let alpha: Vec<_> = rgba.chunks_exact(4).map(|p| p[3]).collect();
            env.byte_array_from_slice(&alpha)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }

    #[no_mangle]
    pub extern "system" fn Java_org_nvrs_android_TouchLayoutActivity_preview<'a>(
        mut env: EnvUnowned<'a>,
        _: JClass<'a>,
        text: JString<'a>,
        w: f32,
        h: f32,
        out: JFloatArray<'a>,
        draws: JFloatArray<'a>,
    ) -> i32 {
        env.with_env(|env| -> jni::errors::Result<_> {
            use touch_pad::{artwork, geometry};
            let layout = geometry::Layout::parse(&text.try_to_string(env)?);
            let mut data = [0.; geometry::GROUPS * 6 + 4];
            for (slot, g) in data.chunks_exact_mut(6).zip(layout.groups(w, h)) {
                slot.copy_from_slice(&[g.x, g.y, g.half_width, g.half_height, g.corner, g.unit]);
            }
            data[geometry::GROUPS * 6..].copy_from_slice(&geometry::console_zone(w, h));
            out.set_region(env, 0, &data)?;
            // Include the menu stick, with gameplay opacity for visibility against the editor.
            let mut tiles = [0.; artwork::MAX_QUADS * 9];
            let mut n = 0;
            artwork::layers(
                &touch_pad::buttons(&layout, w, h),
                (w, h),
                true,
                0.85,
                touch_pad::Feedback::default(),
                |[u, v], x, y, radius, [r, g, b, a]| {
                    tiles[n..n + 9]
                        .copy_from_slice(&[u as f32, v as f32, x, y, radius, r, g, b, a]);
                    n += 9;
                },
            );
            draws.set_region(env, 0, &tiles[..n])?;
            Ok(n as i32)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn edits_preserve_bom_first_section_and_unrelated_values() {
        let ini = b"\xef\xbb\xbf[nv-rs Display]\r\nbShowFrameRate=1\r\n; Jos\xe9\r\nfAmbientOcclusionStrength=0.735\r\n[nv-rs Display]\r\nbShowFrameRate=1\r\n";
        let mut values = [-1; COUNT];
        assert_eq!(edit(ini, false, &mut values).unwrap(), None);
        assert_eq!(values, [1, 0, 0, 74, 0, 1, 1, 0, 100, 220, -1, -1, -1]);
        let mut changes = [-1; COUNT];
        changes[0] = 0;
        let mut expected = ini.to_vec();
        expected[ini.iter().position(|b| *b == b'1').unwrap()] = b'0';
        assert_eq!(edit(ini, false, &mut changes).unwrap(), Some(expected));
    }

    #[test]
    fn settings_round_trip_and_stay_in_the_right_file() {
        let mut fields = [1, 60, 1, 35, 1, 0, 0, 2, 65, 310, 1920, 1080, 8];
        let original = fields;
        let ini = edit(b"[General]\r\nname=Jos\xe9\r\n", false, &mut fields)
            .unwrap()
            .unwrap();
        let prefs = edit(b"[Display]\niMultiSample=0\n", true, &mut fields)
            .unwrap()
            .unwrap();
        assert!(!String::from_utf8_lossy(&ini).contains("iSize"));
        assert!(String::from_utf8_lossy(&ini).contains("name=Jos\u{fffd}"));
        let text = std::str::from_utf8(&prefs).unwrap();
        assert!(text.contains("iMultiSample=0") && !text.contains("nv-rs Display"));
        let mut read = [-1; COUNT];
        assert_eq!(edit(&ini, false, &mut read).unwrap(), None);
        assert_eq!(edit(&prefs, true, &mut read).unwrap(), None);
        assert_eq!(read, original);
        assert_eq!(stereo::read(&String::from_utf8_lossy(&ini)), [2, 65, 310]);
        let invalid = "[nv-rs Display]\niStereoMode=4\niStereoDepth=-1\niStereoConvergence=0";
        assert_eq!(stereo::read(invalid), [0, 100, 220]);
    }

    #[test]
    fn graphics_reset_uses_display_defaults_and_high_filter_without_replacing_other_keys() {
        let mut defaults = [-1; COUNT];
        assert_eq!(edit(b"", false, &mut defaults).unwrap(), None);
        assert_eq!(defaults, [0, 0, 0, 70, 0, 1, 1, 0, 100, 220, -1, -1, -1]);
        let ini = edit(
            b"[nv-rs Display]\niMenuFrameLimit=45\n",
            false,
            &mut defaults,
        )
        .unwrap()
        .unwrap();
        assert!(std::str::from_utf8(&ini)
            .unwrap()
            .contains("iMenuFrameLimit=45\n"));
        let high = b"[Display]\niSize W=1280\niSize H=720\niMaxAnisotropy=8\niMultiSample=4\n";
        assert_eq!(edit(high, true, &mut defaults).unwrap(), None);
        defaults[DISPLAY.len()..DISPLAY.len() + 2].copy_from_slice(&[2772, 1280]);
        let prefs = edit(
            b"[Display]\niMultiSample=0\niMaxAnisotropy=2\n",
            true,
            &mut defaults,
        )
        .unwrap()
        .unwrap();
        let text = std::str::from_utf8(&prefs).unwrap();
        for (key, value) in [
            ("iSize W", "2772"),
            ("iSize H", "1280"),
            ("iMaxAnisotropy", "8"),
            ("iMultiSample", "0"),
        ] {
            assert_eq!(ini_value(text, "Display", key), Some(value));
        }
    }

    #[test]
    fn invalid_edits_and_wide_text_are_rejected() {
        assert!(edit(b"\xff\xfe[\0", false, &mut [-1; COUNT]).is_err());
        for (index, bad) in [
            (0, 2),
            (1, 4294967296),
            (3, 101),
            (7, 4),
            (8, 151),
            (9, 49),
            (10, 0),
            (12, 9),
        ] {
            let mut changes = [-1; COUNT];
            changes[index] = bad;
            assert!(edit(b"", index >= DISPLAY.len(), &mut changes).is_err());
        }
    }
}

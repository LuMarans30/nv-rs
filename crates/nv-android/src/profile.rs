//! Prepare the player's Fallout.ini without decoding or rewriting unrelated Windows-1252 bytes.

use std::{fs, io, path::Path};

/// Use the same section/key editor as the launcher. Map one byte to one character (as the
/// host's first profile does): the editor only introduces ASCII, so this is reversible even
/// for a localized Windows INI. A UTF-8 BOM is not part of the first section name.
fn background_mouse(bytes: &[u8]) -> Vec<u8> {
    let body = bytes.strip_prefix(b"\xef\xbb\xbf").unwrap_or(bytes);
    let text: String = body.iter().copied().map(char::from).collect();
    let edited = game_profile::game_ini::set_key(&text, "Controls", "bBackground Mouse", "1");
    let mut out = bytes[..bytes.len() - body.len()].to_vec();
    out.extend(edited.chars().map(|c| c as u8));
    out
}

/// Prepare the INI before the shared play-settings reader runs. Only use the installation
/// template for a missing profile, and never edit it in place.
pub(super) fn prepare(ini: &Path, template: &Path) -> io::Result<()> {
    #[cfg(target_os = "android")]
    let source = engine_platform::profile_io::read(ini);
    #[cfg(not(target_os = "android"))]
    let source = fs::read(ini);
    let (bytes, existing) = match source {
        Ok(bytes) => (bytes, true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            // Android: the template is in the selected game folder, not in a copy.
            #[cfg(target_os = "android")]
            let template_bytes = match engine_platform::game_io::read(template) {
                Some(result) => result?,
                None => fs::read(template)?,
            };
            #[cfg(not(target_os = "android"))]
            let template_bytes = fs::read(template)?;
            (template_bytes, false)
        }
        Err(e) => return Err(e),
    };
    if bytes.starts_with(b"\xff\xfe") || bytes.starts_with(b"\xfe\xff") {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "cannot patch a UTF-16 Fallout.ini",
        ));
    }
    let edited = background_mouse(&bytes);
    if !existing || bytes != edited {
        #[cfg(target_os = "android")]
        if let Some(result) = engine_platform::profile_io::write(ini, &edited) {
            return result;
        }
        if let Some(dir) = ini.parent() {
            fs::create_dir_all(dir)?;
        }
        // A killed app must not leave the player's only INI partially written.
        let temp = ini.with_extension("ini.nv-rs.tmp");
        fs::write(&temp, &edited)?;
        fs::rename(temp, ini)?;
    }
    Ok(())
}

/// The console gesture respects an explicit vanilla console opt-out. Never edit the key.
#[cfg(target_os = "android")]
pub(super) fn console_allowed(ini: &Path) -> bool {
    engine_platform::profile_io::read(ini)
        .ok()
        .and_then(|bytes| {
            let text = String::from_utf8_lossy(&bytes);
            host::game_ini::value(
                text.trim_start_matches('\u{feff}'),
                "Interface",
                "bAllowConsole",
            )
        })
        .and_then(|value| value.parse::<i32>().ok())
        != Some(0)
}

#[cfg(test)]
mod tests {
    use super::{background_mouse as patched, *};

    #[test]
    fn edits_only_the_effective_key_preserving_encoding_and_ending() {
        let input = b"\xef\xbb\xbf[General]\r\nbBackground Mouse=0\r\nname=Jos\xe9\r\n[controls]\r\n  bbackground MOUSE =0";
        let mut expected = input.to_vec();
        *expected.last_mut().unwrap() = b'1';
        assert_eq!(patched(input), expected);
        assert_eq!(patched(&expected), expected);
    }

    #[test]
    fn inserts_under_first_controls_even_when_a_later_section_has_the_key() {
        assert_eq!(
            patched(b"[Controls]\r\n[Other]\r\nbBackground Mouse=0\r\n[Controls]"),
            b"[Controls]\r\nbBackground Mouse=1\r\n[Other]\r\nbBackground Mouse=0\r\n[Controls]"
        );
        assert_eq!(
            patched(b"[Controls]"),
            b"[Controls]\r\nbBackground Mouse=1\r\n"
        );
        assert_eq!(
            patched(b"[General]\nx=1"),
            b"[General]\nx=1\n[Controls]\nbBackground Mouse=1\n"
        );
        assert_eq!(patched(b""), b"[Controls]\r\nbBackground Mouse=1\r\n");
    }

    #[test]
    fn first_start_installs_even_an_already_correct_template() {
        let dir = std::env::temp_dir().join(format!("nv-android-profile-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let ini = dir.join("profile/Fallout.ini");
        let template = dir.join("Fallout_default.ini");
        let ready = b"[Controls]\nbBackground Mouse=1\n";
        fs::write(&template, ready).unwrap();
        prepare(&ini, &template).unwrap();
        assert_eq!(fs::read(&ini).unwrap(), ready);
        fs::remove_file(&template).unwrap();
        // If startup attempts to rewrite an unchanged profile, opening the temp will fail.
        fs::create_dir(ini.with_extension("ini.nv-rs.tmp")).unwrap();
        prepare(&ini, &template).unwrap();
        fs::write(&ini, b"\xff\xfe[\0").unwrap();
        assert!(prepare(&ini, &template).is_err());
        assert_eq!(fs::read(&ini).unwrap(), b"\xff\xfe[\0");
        fs::remove_dir_all(dir).unwrap();
    }
}

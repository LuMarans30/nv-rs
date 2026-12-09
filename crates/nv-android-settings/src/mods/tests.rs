use super::*;
use std::io::Write;
use std::path::PathBuf;

fn archive(path: &Path, entries: &[(&str, &[u8])]) {
    let mut zip = zip::ZipWriter::new(fs::File::create(path).unwrap());
    for (name, body) in entries {
        zip.start_file(
            *name,
            zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Stored),
        )
        .unwrap();
        zip.write_all(body).unwrap();
    }
    zip.finish().unwrap();
}

fn workspace(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("nv-android-{name}-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    dir
}

fn plugins_path(dir: &Path) -> PathBuf {
    dir.join(".local/share/nv-rs/mods/AppData/Local/FalloutNV/plugins.txt")
}

fn base_path(dir: &Path) -> PathBuf {
    dir.join(".local/share/nv-rs/game/AppData/Local/FalloutNV/plugins.txt")
}

#[test]
fn extracts_plain_archives_for_saf_publication() {
    let dir = std::env::temp_dir().join(format!("nv-android-archive-{}", std::process::id()));
    fs::create_dir_all(&dir).unwrap();
    let zip = dir.join("archive");
    let staging = dir.join("extracted");
    archive(
        &zip,
        &[
            ("Pack/Data/textures/t.dds", b"DDS"),
            ("Pack/Data/One.esp", b"ESP"),
        ],
    );
    assert_eq!(
        extract(&staging, &zip, "Test archive.zip", 100).unwrap(),
        "Test archive"
    );
    assert_eq!(fs::read(staging.join("textures/t.dds")).unwrap(), b"DDS");
    assert_eq!(fs::read(staging.join("One.esp")).unwrap(), b"ESP");
    assert!(!staging.join("nv-rs install.txt").exists());
    assert!(extract(&staging, &zip, "Must not replace.zip", 100).is_err());
    fs::remove_dir_all(&staging).unwrap();
    assert!(extract(&staging, &zip, "Too large.zip", 1).is_err());
    assert!(!staging.join("One.esp").exists());
    fs::remove_dir_all(&staging).unwrap();
    archive(&zip, &[("fomod/ModuleConfig.xml", b""), ("One.esp", b"")]);
    assert!(extract(&staging, &zip, "Needs choices.zip", 100).is_err());
    assert!(!staging.exists());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn no_enabled_mods_removes_the_stale_modded_list() {
    let dir = workspace("no-mods");
    let plugins = plugins_path(&dir);
    fs::create_dir_all(plugins.parent().unwrap()).unwrap();
    fs::write(&plugins, b"Old.esp\r\n").unwrap();

    assert_eq!(
        prepare_overlay(&dir, false, Vec::new(), Vec::new(), None).unwrap(),
        "game"
    );
    assert!(!plugins.exists());
    // Nothing was copied into the app's storage for the game or the mods.
    assert!(!dir.join("game").exists());
    assert!(!dir.join("folder mods").exists());
    assert!(!dir.join("modgame").exists());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn asset_only_mods_still_start_the_mod_profile() {
    // A texture or mesh mod has no plugin at all: the profile must still be "mods", or the game
    // would start with none of its files in the overlay.
    let dir = workspace("asset-only");
    assert_eq!(
        prepare_overlay(&dir, true, Vec::new(), Vec::new(), None).unwrap(),
        "mods"
    );
    assert_eq!(fs::read(plugins_path(&dir)).unwrap(), b"");
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn modded_launch_keeps_the_base_profiles_enabled_plugins() {
    let dir = workspace("base-plugins");
    let base_list = base_path(&dir);
    let modded_list = plugins_path(&dir);
    fs::create_dir_all(base_list.parent().unwrap()).unwrap();
    let plugin = |name: &str| {
        (
            name.to_string(),
            b"TES4\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0".to_vec(),
        )
    };
    let plugins = vec![plugin("Test.esp"), plugin("Café.esp")];
    let official = vec!["deadmoney.esm".to_string()];

    for original in [
        b"# Caf\xe9\nfalloutnv.ESM\r\nCaf\xe9.esp".as_slice(),
        b"# Caf\xe9\nfalloutnv.ESM\r\nCAF\xc9.ESP".as_slice(),
    ] {
        fs::write(&base_list, original).unwrap();
        assert_eq!(
            prepare_overlay(&dir, true, official.clone(), plugins.clone(), None).unwrap(),
            "mods"
        );
        // The base list is kept verbatim; only the names it lacks are appended.
        assert_eq!(fs::read(&base_list).unwrap(), original);
        assert_eq!(
            fs::read(&modded_list).unwrap(),
            [original, b"\r\nDeadMoney.esm\r\nTest.esp\r\n"].concat()
        );
    }

    // A name case-folded the same way is not added twice; a new name is.
    fs::write(&base_list, b"Test.esp\n").unwrap();
    assert_eq!(
        prepare_overlay(&dir, true, official, plugins, None).unwrap(),
        "mods"
    );
    assert_eq!(fs::read(&base_list).unwrap(), b"Test.esp\n");
    assert_eq!(
        fs::read(&modded_list).unwrap(),
        b"Test.esp\nDeadMoney.esm\r\nCaf\xe9.esp\r\n"
    );
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn generated_plugins_use_the_selected_code_page_without_a_base_list() {
    let dir = workspace("plugin-code-page");
    let modded = plugins_path(&dir);
    let plugin = vec![(
        "Ж.esp".to_string(),
        b"TES4\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0".to_vec(),
    )];

    let error = prepare_overlay(&dir, true, Vec::new(), plugin.clone(), None)
        .unwrap_err()
        .to_string();
    assert!(error.contains("Ж.esp") && error.contains("1252"), "{error}");
    assert!(!modded.exists());
    assert_eq!(
        prepare_overlay(&dir, true, Vec::new(), plugin, Some("1251")).unwrap(),
        "mods"
    );
    assert_eq!(fs::read(&modded).unwrap(), b"\xc6.esp\r\n");
    fs::remove_dir_all(dir).unwrap();
}

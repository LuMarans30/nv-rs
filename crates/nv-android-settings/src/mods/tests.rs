use super::*;
use std::io::Write;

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
fn synced_folders_respect_order_and_flags_without_changing_the_synced_game() {
    let dir = std::env::temp_dir().join(format!("nv-android-synced-mods-{}", std::process::id()));
    let data = dir.join("game/Data");
    fs::create_dir_all(&data).unwrap();
    fs::write(data.join("FalloutNV.esm"), b"base").unwrap();
    fs::write(dir.join("game/.game-source"), b"Synced game").unwrap();
    assert_eq!(prepare(&dir, None).unwrap(), "game");

    let early = dir.join(FOLDER_MODS).join("Earlier");
    let late = dir.join(FOLDER_MODS).join("later");
    for (folder, data) in [(&early, b"early"), (&late, b"later")] {
        fs::create_dir_all(folder).unwrap();
        fs::write(folder.join("Test.esp"), data).unwrap();
    }
    fs::write(early.join("One.esp"), b"another plugin").unwrap();
    let plugin = dir.join("modgame/Data/Test.esp");
    let plugins = dir.join(".local/share/nv-rs/mods/AppData/Local/FalloutNV/plugins.txt");
    let prepare_mods = || assert_eq!(prepare(&dir, None).unwrap(), "mods");
    prepare_mods();
    assert_eq!(fs::read(&plugin).unwrap(), b"later");
    assert!(fs::read_to_string(&plugins).unwrap().contains("One.esp"));
    assert_eq!(
        fs::read(dir.join("modgame/.game-source")).unwrap(),
        b"Synced game"
    );
    #[cfg(unix)]
    assert!(fs::symlink_metadata(&plugin).unwrap().is_symlink());

    let order = dir.join(FOLDER_MODS).join(ORDER);
    // Ignore stale/duplicate lines (including paths): only real folder names can be ranked.
    fs::write(&order, b"../game\r\nlater\r\nEarlier\r\nlater\r\n").unwrap();
    prepare_mods();
    assert_eq!(fs::read(&plugin).unwrap(), b"early");
    fs::write(early.join(DISABLED), []).unwrap();
    prepare_mods();
    assert_eq!(fs::read(&plugin).unwrap(), b"later");
    assert!(!fs::read_to_string(&plugins).unwrap().contains("One.esp"));
    fs::remove_file(early.join(DISABLED)).unwrap();

    // Folders not yet in the manifest come after listed folders.
    fs::write(&order, b"Earlier").unwrap();
    prepare_mods();
    assert_eq!(fs::read(&plugin).unwrap(), b"later");
    fs::write(late.join(DISABLED), []).unwrap();
    prepare_mods();
    assert_eq!(fs::read(&plugin).unwrap(), b"early");
    fs::remove_dir_all(dir.join(FOLDER_MODS)).unwrap();
    assert_eq!(prepare(&dir, None).unwrap(), "game");
    assert!(!plugin.exists());
    assert_eq!(fs::read(data.join("FalloutNV.esm")).unwrap(), b"base");
    assert!(!data.join("Test.esp").exists());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn modded_launch_keeps_the_base_profiles_enabled_plugins() {
    let dir = std::env::temp_dir().join(format!("nv-android-base-plugins-{}", std::process::id()));
    let data = dir.join("game/Data");
    fs::create_dir_all(&data).unwrap();
    for plugin in ["FalloutNV.esm", "Café.esp", "Unlisted.esp"] {
        fs::write(data.join(plugin), b"base").unwrap();
    }
    let layer = dir.join(FOLDER_MODS).join("Example");
    fs::create_dir_all(&layer).unwrap();
    fs::write(layer.join("Test.esp"), b"mod").unwrap();
    fs::write(layer.join("Café.esp"), b"mod").unwrap();
    let profiles = dir.join(".local/share/nv-rs");
    let relative = Path::new("AppData/Local/FalloutNV/plugins.txt");
    let base_list = profiles.join("game").join(relative);
    let modded_list = profiles.join("mods").join(relative);
    fs::create_dir_all(base_list.parent().unwrap()).unwrap();
    for original in [
        b"# Caf\xe9\nfalloutnv.ESM\r\nCaf\xe9.esp".as_slice(),
        b"# Caf\xe9\nfalloutnv.ESM\r\nCAF\xc9.ESP".as_slice(),
    ] {
        fs::write(&base_list, original).unwrap();
        assert_eq!(prepare(&dir, None).unwrap(), "mods");
        assert_eq!(fs::read(&base_list).unwrap(), original);
        assert_eq!(
            fs::read(&modded_list).unwrap(),
            [original, b"\r\nTest.esp\r\n"].concat()
        );
    }
    assert!(dir.join("modgame/Data/Unlisted.esp").is_file());

    fs::write(&base_list, b"Unlisted.esp\n").unwrap();
    assert_eq!(prepare(&dir, None).unwrap(), "mods");
    assert_eq!(fs::read(&base_list).unwrap(), b"Unlisted.esp\n");
    assert_eq!(
        fs::read(&modded_list).unwrap(),
        b"Unlisted.esp\nCaf\xe9.esp\r\nTest.esp\r\n"
    );
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn generated_plugins_use_the_selected_code_page_without_a_base_list() {
    let dir = std::env::temp_dir().join(format!(
        "nv-android-plugin-code-page-{}",
        std::process::id()
    ));
    let data = dir.join("game/Data");
    fs::create_dir_all(&data).unwrap();
    fs::write(data.join("FalloutNV.esm"), b"base").unwrap();
    let layer = dir.join(FOLDER_MODS).join("Example");
    fs::create_dir_all(&layer).unwrap();
    fs::write(layer.join("Ж.esp"), b"mod").unwrap();
    let modded = dir.join(".local/share/nv-rs/mods/AppData/Local/FalloutNV/plugins.txt");

    let error = prepare(&dir, None).unwrap_err().to_string();
    assert!(error.contains("Ж.esp") && error.contains("1252"), "{error}");
    assert!(!modded.exists());
    assert_eq!(prepare(&dir, Some("1251")).unwrap(), "mods");
    assert_eq!(fs::read(&modded).unwrap(), b"\xc6.esp\r\n");
    fs::remove_dir_all(dir).unwrap();
}

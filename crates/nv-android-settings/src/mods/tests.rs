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
    let zip = dir.join(".mod-import.tmp");
    let staging = dir.join("extracted");
    archive(
        &zip,
        &[
            ("Pack/Data/textures/t.dds", b"DDS"),
            ("Pack/Data/One.esp", b"ESP"),
        ],
    );
    assert_eq!(
        install(&dir, "Test archive.zip", 100).unwrap(),
        "Test archive"
    );
    assert_eq!(fs::read(staging.join("textures/t.dds")).unwrap(), b"DDS");
    assert_eq!(fs::read(staging.join("One.esp")).unwrap(), b"ESP");
    assert!(!staging.join("nv-rs install.txt").exists());
    assert!(install(&dir, "Must not replace.zip", 100).is_err());
    fs::remove_dir_all(&staging).unwrap();
    assert!(install(&dir, "Too large.zip", 1).is_err());
    assert!(!staging.join("One.esp").exists());
    fs::remove_dir_all(&staging).unwrap();
    archive(&zip, &[("fomod/ModuleConfig.xml", b""), ("One.esp", b"")]);
    assert!(install(&dir, "Malformed.zip", 100).is_err());
    archive(&zip, &[("fomod/script.cs", b""), ("One.esp", b"")]);
    assert!(install(&dir, "Script.zip", 100)
        .unwrap_err()
        .to_string()
        .contains("script.cs"));
    assert!(!staging.exists());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn dll_only_archive_explains_why_it_cannot_be_installed() {
    let dir = workspace("dll-only");
    let zip = dir.join(".mod-import.tmp");
    archive(&zip, &[("Plugin.DLL", b"dll")]);
    let error = install(&dir, "Plugin.zip", 100).unwrap_err().to_string();
    assert!(error.contains("Windows DLL Plugin.DLL"));
    assert!(!dir.join("extracted").exists());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn rejects_unsupported_dlls_before_extraction_or_wizard() {
    let dir = workspace("unsupported");
    let zip = dir.join(".mod-import.tmp");
    let xml = br#"<config><installSteps><installStep name="Options"><optionalFileGroups>
        <group name="Extra" type="SelectAny"><plugins><plugin name="Optional">
        <files><file source="./bin//plugin.bin" destination="NVSE\Plugins\Renamed.DLL"/></files>
        </plugin></plugins></group></optionalFileGroups></installStep></installSteps></config>"#;
    archive(
        &zip,
        &[
            ("Data/Mod.esp", b"ok"),
            ("Data/NVSE/Plugins/nvse_ThirdParty.DlL", b"dll"),
        ],
    );
    assert!(install(&dir, "Plain.zip", 8192)
        .unwrap_err()
        .to_string()
        .contains("nvse_ThirdParty.DlL"));
    archive(
        &zip,
        &[
            ("Pack/fomod/ModuleConfig.xml", xml),
            ("Pack/Unused/MCM.dll", b"dll"),
        ],
    );
    assert!(install(&dir, "Wizard.zip", 8192)
        .unwrap_err()
        .to_string()
        .contains("MCM.dll"));
    archive(
        &zip,
        &[
            ("Pack/fomod/ModuleConfig.xml", xml),
            ("Pack/Bin/Plugin.bin", b"dll"),
        ],
    );
    assert!(install(&dir, "Wizard.zip", 8192)
        .unwrap_err()
        .to_string()
        .contains("Renamed.DLL"));
    for path in ["config.xml", "needed", "extracted", "previews"] {
        assert!(!dir.join(path).exists());
    }
    let condition = br#"<config><moduleDependencies><fileDependency file="NVSE/Plugins/MCM.dll" state="Missing"/></moduleDependencies></config>"#;
    archive(
        &zip,
        &[
            ("fomod/ModuleConfig.xml", condition),
            ("MCM.dll.bak", b"backup"),
        ],
    );
    assert_eq!(install(&dir, "No plugin.zip", 8192).unwrap(), "");
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn dll_policy_matches_android_engine_exceptions() {
    for name in [
        "nvse_1_4.dll",
        "nvse_1_4ng.dll",
        "NVSE_STEAM_LOADER.DLL",
        "JIP_NVSE.dll",
        "ui_organizer.dll",
    ] {
        assert!(unsupported_dll(&format!("Pack\\NVSE\\{name}")).is_none());
    }
    for path in [
        "MCM.dll. ",
        "NVTF.dll",
        "JohnnyGuitarNVSE.dll",
        "nvse_test.DLL",
    ] {
        assert!(unsupported_dll(path).is_some());
    }
}

#[test]
fn wizard_replays_visible_steps_and_only_extracts_reviewed_files() {
    let dir = workspace("wizard");
    let xml = br#"<config><moduleName>Test</moduleName><installSteps order="Explicit">
      <installStep name="Colour"><optionalFileGroups><group name="Pick" type="SelectExactlyOne"><plugins order="Explicit">
        <plugin name="Red"><description>Red &amp; &quot;gold&quot;</description><image path="./art//red.png"/>
          <files><file source="red.esp"/></files><conditionFlags><flag name="red">yes</flag></conditionFlags>
          <typeDescriptor><type name="Recommended"/></typeDescriptor></plugin>
        <plugin name="Blue"><files><file source="blue.esp" destination="Chosen.esp"/></files></plugin>
      </plugins></group></optionalFileGroups></installStep>
      <installStep name="Shade"><visible><flagDependency flag="red" value="yes"/></visible>
        <optionalFileGroups><group name="Extra" type="SelectAny"><plugins>
          <plugin name="Dark"><files><file source="dark.esp"/><file source="bin/jip_nvse.dll" destination="NVSE/Plugins/JIP_NVSE.DLL"/></files></plugin>
        </plugins></group></optionalFileGroups></installStep>
    </installSteps></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[
            ("Pack/fomod/ModuleConfig.xml", xml),
            ("Pack/red.esp", b"Red"),
            ("Pack/dark.esp", b"Dark"),
            ("Pack/bin/jip_nvse.dll", b"DLL"),
            ("Pack/blue.esp", b"Blue"),
            ("Pack/art/red.png", b"image"),
        ],
    );
    assert_eq!(install(&dir, "Wizard.zip", 8192).unwrap(), "");
    fs::write(dir.join("active"), "").unwrap();
    let first = wizard::step(&dir, "", 100).unwrap();
    assert!(
        first.contains(r#"Red & \"gold\""#) && first.contains(r#""selected":true"#),
        "{first}"
    );
    assert!(first.contains(r#""image":5"#));
    assert_eq!(fs::read(dir.join("previews/5")).unwrap(), b"image");
    for invalid in ["1:1", "0:00", "0:11", "0:1", "0:10\n1:x", "0:01\n1:1"] {
        assert!(wizard::step(&dir, invalid, 100).is_err(), "{invalid}");
    }
    assert!(wizard::step(&dir, "0:10", 100).unwrap().contains("Shade"));
    assert!(wizard::finish(&dir, 100).is_err());
    let dark = wizard::step(&dir, "0:10\n1:1", 100).unwrap();
    assert!(dark.contains(r#""files":3"#));
    assert!(
        dark.contains(r#""summary":"Pick: Red\u000aExtra: Dark""#),
        "{dark}"
    );
    // Even reclaiming the five-byte preview cannot fit all three files.
    assert!(wizard::step(&dir, "0:10\n1:1", 1).is_err());
    // Back to the first step, change the answer: the second step disappears.
    assert!(wizard::step(&dir, "0:01", 1).is_err());
    let blue = wizard::step(&dir, "0:01", 100).unwrap();
    assert!(blue.contains(r#""files":1"#));
    assert!(blue.contains(r#""summary":"Pick: Blue""#));
    let extracted = dir.join("extracted");
    assert!(!extracted.exists());
    assert_eq!(wizard::finish(&dir, 100).unwrap(), "Test");
    assert_eq!(fs::read(extracted.join("Chosen.esp")).unwrap(), b"Blue");
    assert_eq!(fs::read_dir(extracted).unwrap().count(), 1);
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn wizard_displays_text_and_prioritizes_unique_visible_images() {
    let dir = workspace("wizard-art");
    let xml = br#"<config><moduleName>Rock &amp;amp; Roll</moduleName><installSteps order="Explicit">
      <installStep name="Hidden"><visible><flagDependency flag="x" value="yes"/></visible>
        <optionalFileGroups><group name="Skip" type="SelectAny"><plugins>
        <plugin name="Hidden"><image path="hidden.png"/></plugin></plugins></group></optionalFileGroups></installStep>
      <installStep name="Visible"><optionalFileGroups order="Explicit"><group name="A" type="SelectAny"><plugins order="Explicit">
        <plugin name="Big"><image path="large.png"/></plugin>
        <plugin name="High&amp;nbsp;Quality"><description>First<br/>Second &amp;lt;3<![CDATA[<BR />A &quot;quote&quot;]]></description><image path="small.png"/></plugin>
        <plugin name="Again"><image path="SMALL.PNG"/></plugin>
      </plugins></group><group name="B" type="SelectAny"><plugins><plugin name="Other"/></plugins></group>
      </optionalFileGroups></installStep></installSteps><requiredInstallFiles><file source="x.esp"/></requiredInstallFiles></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[
            ("fomod/ModuleConfig.xml", xml),
            ("hidden.png", b"1234"),
            ("large.png", b"12345"),
            ("small.png", b"1234"),
            ("x.esp", b"x"),
        ],
    );
    install(&dir, "Test.zip", 8192).unwrap();
    fs::write(dir.join("active"), "").unwrap();
    let page = wizard::step(&dir, "", 4).unwrap();
    assert!(
        page.contains("Rock & Roll") && page.contains("High Quality"),
        "{page}"
    );
    assert!(
        page.contains(r#"First\u000aSecond <3\u000aA \"quote\""#),
        "{page}"
    );
    assert_eq!(page.matches(r#""image":3"#).count(), 2);
    assert_eq!(fs::read_dir(dir.join("previews")).unwrap().count(), 1);
    assert_eq!(fs::read_to_string(dir.join("name")).unwrap(), "Rock & Roll");
    let input = dir.join(".mod-import.tmp");
    let parked = dir.join("parked");
    fs::rename(&input, &parked).unwrap();
    assert_eq!(wizard::step(&dir, "", 0).unwrap(), page);
    fs::rename(&parked, &input).unwrap();
    let review = wizard::step(&dir, "1:0101", 0).unwrap();
    assert!(!dir.join("previews/3").exists());
    assert!(!dir.join("preview-index").exists());
    assert!(
        review.contains(r#"A: High Quality\u000aB: Other"#),
        "{review}"
    );
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn wizard_reuses_preview_space_when_navigating_back_and_forward() {
    let dir = workspace("wizard-preview-cache");
    let xml = br#"<config><installSteps order="Explicit">
      <installStep name="One"><optionalFileGroups><group name="A" type="SelectAny"><plugins>
        <plugin name="A"><image path="a.png"/></plugin></plugins></group></optionalFileGroups></installStep>
      <installStep name="Two"><optionalFileGroups><group name="B" type="SelectAny"><plugins>
        <plugin name="B"><image path="b.png"/></plugin></plugins></group></optionalFileGroups></installStep>
    </installSteps></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[
            ("fomod/ModuleConfig.xml", xml),
            ("a.png", b"aaaa"),
            ("b.png", b"bbbb"),
        ],
    );
    install(&dir, "Test.zip", 8192).unwrap();
    fs::write(dir.join("active"), "").unwrap();
    let first = wizard::step(&dir, "", 4).unwrap();
    assert!(first.contains(r#""image":1"#));
    assert_eq!(wizard::step(&dir, "", 0).unwrap(), first);
    assert!(wizard::step(&dir, "0:0", 0)
        .unwrap()
        .contains(r#""image":2"#));
    assert!(!dir.join("previews/1").exists());
    assert_eq!(wizard::step(&dir, "", 0).unwrap(), first);
    assert!(!dir.join("previews/2").exists());
    fs::remove_file(dir.join("previews/1")).unwrap();
    let empty = wizard::step(&dir, "", 0).unwrap();
    assert!(!empty.contains(r#""image":1"#));
    assert_eq!(
        fs::read_to_string(dir.join("preview-index")).unwrap(),
        "- \n? \n"
    );
    assert!(wizard::step(&dir, "0:0", 4)
        .unwrap()
        .contains(r#""image":2"#));
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn hidden_destinations_cannot_replace_a_mod_with_an_empty_folder() {
    let dir = workspace("hidden-dest");
    let xml =
        br#"<config><requiredInstallFiles><file source="asset.bin" destination=".hidden/test.esp"/>
        <file source="asset.bin" destination="textures/.hidden"/></requiredInstallFiles></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[("fomod/ModuleConfig.xml", xml), ("asset.bin", b"data")],
    );
    install(&dir, "Test.zip", 8192).unwrap();
    fs::write(dir.join("active"), "").unwrap();
    assert!(wizard::step(&dir, "", 100)
        .unwrap_err()
        .to_string()
        .contains("no game files"));
    assert!(!dir.join("reviewed").exists());
    assert!(wizard::finish(&dir, 100).is_err());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn installer_distinguishes_inactive_plugins_from_missing_files() {
    let dir = workspace("inactive");
    let base = base_path(&dir);
    fs::create_dir_all(base.parent().unwrap()).unwrap();
    fs::write(base, b"caf\xe9.esp\r\n").unwrap();
    assert_eq!(
        wizard::base_plugins(&dir, Some("1252")).unwrap(),
        "café.esp\r\n"
    );
    let xml = br#"<config><moduleDependencies><fileDependency file="Off.esp" state="Inactive"/></moduleDependencies>
        <requiredInstallFiles><file source="pack.esp"/></requiredInstallFiles></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[("fomod/ModuleConfig.xml", xml), ("pack.esp", b"data")],
    );
    install(&dir, "Test.zip", 8192).unwrap();
    fs::write(dir.join("active"), "").unwrap();
    assert!(wizard::step(&dir, "", 100).is_err());
    fs::write(dir.join("inactive"), "off.esp").unwrap();
    assert!(wizard::step(&dir, "", 100).is_ok());
    fs::remove_dir_all(dir).unwrap();
}

#[test]
fn installer_without_questions_checks_dependencies_before_review() {
    let dir = workspace("fomod-defaults");
    let xml = br#"<config><moduleDependencies><fileDependency file="DeadMoney.esm" state="Active"/></moduleDependencies>
        <requiredInstallFiles><file source="pack.esp"/><file source="absent.esp"/>
          <file source="pack.esp" destination="../outside.esp"/></requiredInstallFiles></config>"#;
    archive(
        &dir.join(".mod-import.tmp"),
        &[("fomod/ModuleConfig.xml", xml), ("pack.esp", b"Test")],
    );
    assert_eq!(install(&dir, "Pack.fomod", 8192).unwrap(), "");
    assert_eq!(
        fs::read_to_string(dir.join("needed")).unwrap(),
        "deadmoney.esm"
    );
    fs::write(dir.join("active"), "").unwrap();
    assert!(wizard::step(&dir, "", 100)
        .unwrap_err()
        .to_string()
        .contains("DeadMoney.esm"));
    fs::write(dir.join("active"), "DeadMoney.esm\n").unwrap();
    let review = wizard::step(&dir, "", 100).unwrap();
    assert!(review.contains(r#""missing":1,"refused":1"#), "{review}");
    assert_eq!(wizard::finish(&dir, 100).unwrap(), "Pack");
    assert!(!dir.join("outside.esp").exists());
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

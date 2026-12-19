//! A wizard owns a private, uniquely named directory, not a live JNI handle. Replay the
//! answers against the same XML and file facts on Back, after recreation, and before extraction.
use super::*;
use fomod::config::{parse_config, parse_info, Condition, Config, FileState, TypeDescriptor};
use fomod::install::{Facts, Session, StepView};
use fomod::layout::{fold, join};
use std::collections::BTreeSet;

mod previews;

// Ask SAF only about paths used by conditions, including optional and conditional installs.
fn dependencies(config: &Config) -> BTreeSet<String> {
    fn collect(condition: &Condition, out: &mut BTreeSet<String>) {
        match condition {
            Condition::All(parts) | Condition::Any(parts) => {
                for part in parts {
                    collect(part, out);
                }
            }
            Condition::File { file, .. } => {
                let path = fold(file);
                if !path.is_empty() && !path.contains(['\n', '\r', '\0']) {
                    out.insert(path);
                }
            }
            _ => {}
        }
    }
    let mut out = BTreeSet::new();
    if let Some(c) = &config.dependencies {
        collect(c, &mut out);
    }
    for (c, _) in &config.conditional {
        collect(c, &mut out);
    }
    for step in &config.steps {
        if let Some(c) = &step.visible {
            collect(c, &mut out);
        }
        for plugin in step.groups.iter().flat_map(|g| &g.plugins) {
            if let TypeDescriptor::Depends { patterns, .. } = &plugin.kind {
                for (c, _) in patterns {
                    collect(c, &mut out);
                }
            }
        }
    }
    out
}

pub(super) fn prepare(
    stage: &Path,
    filename: &str,
    xml: &str,
    info: Option<&str>,
    room: u64,
    listing: &[String],
    prefix: &str,
) -> io::Result<()> {
    let archive = stage.join(".mod-import.tmp");
    let bytes = mod_archive::read(&archive, xml)
        .map_err(|e| io::Error::other(e.player_text()))?
        .ok_or_else(|| io::Error::other("Missing FOMOD ModuleConfig.xml."))?;
    let config = parse_config(&bytes).map_err(|e| io::Error::other(e.0))?;
    // A package can ship a .bin and rename it to a DLL. Inspect actual copy
    // sources, not fileDependency tests or references to files absent from the mod.
    let files = config
        .required
        .iter()
        .chain(config.conditional.iter().flat_map(|(_, files)| files))
        .chain(
            config
                .steps
                .iter()
                .flat_map(|s| &s.groups)
                .flat_map(|g| &g.plugins)
                .flat_map(|p| &p.files),
        );
    let mut renames = files
        .filter(|item| !item.folder)
        .filter_map(|item| {
            let name = unsupported_dll(item.destination.as_deref()?)?;
            Some((&item.source, name))
        })
        .peekable();
    if renames.peek().is_some() {
        let index = Listing::new(listing).map_err(|e| io::Error::other(e.0))?;
        for (source, name) in renames {
            if index.file(&join(prefix, source)).is_some() {
                return Err(dll_error(name));
            }
        }
    }
    let info = info
        .and_then(|path| mod_archive::read(&archive, path).ok().flatten())
        .map(|bytes| parse_info(&bytes))
        .unwrap_or_default();
    let name = [info.name.as_str(), &config.name, stem(filename)]
        .into_iter()
        .find(|name| !name.trim().is_empty())
        .unwrap_or("Mod");
    let needed = dependencies(&config)
        .into_iter()
        .collect::<Vec<_>>()
        .join("\n");
    let overhead = (bytes.len() + 2 * needed.len()) as u64;
    if overhead > room {
        return Err(io::Error::other(
            "Not enough internal storage for the installer.",
        ));
    }
    fs::write(stage.join("config.xml"), bytes)?;
    let title: String = display(name).chars().take(256).collect();
    fs::write(stage.join("name"), installs::safe_name(&title))?;
    fs::write(stage.join("title"), title)?;
    fs::write(stage.join("needed"), needed)?;

    Ok(())
}

/// The base profile uses the game's Windows code page, not UTF-8. Managed plugins
/// and official masters are added separately by Android's overlay at Play time.
pub(super) fn base_plugins(files: &Path, setting: Option<&str>) -> io::Result<String> {
    let path = files.join(".local/share/nv-rs/game/AppData/Local/FalloutNV/plugins.txt");
    let bytes = match fs::read(path) {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(String::new()),
        Err(e) => return Err(e),
    };
    let number = game_code_page::chosen(setting).map_err(io::Error::other)?;
    let page = game_code_page::page(number).expect("a provided code page");
    Ok(String::from_utf16_lossy(&page.to_wide(&bytes)))
}

fn facts(stage: &Path) -> io::Result<Facts> {
    let mut facts = Facts {
        game_version: Some("1.4.0.525".into()),
        extenders: vec![("nvse".into(), "6.4.9".into())],
        ..Facts::default()
    };
    for file in fs::read_to_string(stage.join("active"))?
        .lines()
        .chain(["nvse/plugins/jip_nvse.dll", "nvse/plugins/ui_organizer.dll"])
    {
        facts.plugins.push((file.into(), FileState::Active));
    }
    let inactive = stage.join("inactive");
    if inactive.try_exists()? {
        for file in fs::read_to_string(inactive)?.lines() {
            facts.plugins.push((file.into(), FileState::Inactive));
        }
    }
    Ok(facts)
}

/// One line per *visible* step: index:bits, one bit per option in view order. Neither
/// filesystem paths nor the plan are supplied by the UI. Never default an unanswered step.
fn parse_answers(answers: &str) -> io::Result<Vec<(usize, Vec<bool>)>> {
    let mut parsed = Vec::new();
    let invalid =
        || io::Error::other("Installer choices changed. Please start the installer again.");
    for line in answers.lines() {
        let (index, bits) = line.split_once(':').ok_or_else(invalid)?;
        let bits = bits
            .bytes()
            .map(|b| match b {
                b'1' => Ok(true),
                b'0' => Ok(false),
                _ => Err(invalid()),
            })
            .collect::<io::Result<Vec<_>>>()?;
        parsed.push((index.parse().map_err(|_| invalid())?, bits));
    }
    Ok(parsed)
}

// The settings bridge has no JSON dependency. Only text from the archive needs quoting.
fn quoted(text: &str) -> String {
    use std::fmt::Write;
    let mut out = String::from("\"");
    for c in text.chars() {
        match c {
            '"' | '\\' => {
                out.push('\\');
                out.push(c);
            }
            '\0'..='\u{1f}' => write!(out, "\\u{:04x}", c as u32).unwrap(),
            _ => out.push(c),
        }
    }
    out.push('"');
    out
}

// XML has already been decoded once. Some editors store escaped HTML or CDATA.
// Recognize only presentation markup, preserving literal comparisons and unknown tags.
fn display(text: &str) -> String {
    let text = fomod::xml::unescape(text)
        .replace("&nbsp;", " ")
        .replace('\u{a0}', " ")
        .replace("\r\n", "\n")
        .replace('\r', "\n");
    let mut plain = String::new();
    for (i, part) in text.split('<').enumerate() {
        if i != 0 {
            if let Some((tag, tail)) = part.split_once('>') {
                match tag
                    .trim()
                    .trim_end_matches('/')
                    .trim()
                    .to_ascii_lowercase()
                    .as_str()
                {
                    "br" | "p" | "/p" => {
                        plain.push('\n');
                        plain.push_str(tail);
                        continue;
                    }
                    "b" | "/b" | "i" | "/i" | "u" | "/u" | "strong" | "/strong" | "em" | "/em" => {
                        plain.push_str(tail);
                        continue;
                    }
                    _ => {}
                }
            }
            plain.push('<');
        }
        plain.push_str(part);
    }
    let mut out = String::new();
    let mut blank = false;
    for line in plain.lines().map(str::trim) {
        if line.is_empty() {
            blank = true;
            continue;
        }
        if !out.is_empty() {
            out.push_str(if blank { "\n\n" } else { "\n" });
        }
        out.push_str(line);
        blank = false;
    }
    out
}

fn summary(config: &Config, answers: &[(usize, Vec<bool>)]) -> String {
    let mut rows = Vec::new();
    for (i, bits) in answers {
        let step = &config.steps[*i];
        let mut bits = bits.iter();
        for (g, group) in step.groups.iter().enumerate() {
            if rows.len() == 100 {
                rows.push("… More groups not shown".into());
                return rows.join("\n");
            }
            let selected: Vec<_> = group
                .plugins
                .iter()
                .zip(bits.by_ref())
                .filter(|(_, chosen)| **chosen)
                .map(|(p, _)| display(&p.name))
                .collect();
            let title = if group.name.is_empty() {
                format!("Group {}", g + 1)
            } else {
                display(&group.name)
            };
            rows.push(format!(
                "{}: {}",
                title,
                if selected.is_empty() {
                    "None".into()
                } else {
                    selected.join(", ")
                }
            ));
        }
    }
    rows.join("\n")
}

fn page(
    stage: &Path,
    name: &str,
    config: &Config,
    view: StepView,
    room: u64,
) -> io::Result<String> {
    // Android creates a control and possibly a description and preview for each option.
    // Don't inflate the parser's entire 20,000-option allowance in a single ScrollView.
    let controls: usize = view.groups.iter().map(|g| 1 + g.options.len()).sum();
    if controls > 1024 {
        return Err(io::Error::other("Too many options on one installer page."));
    }
    let images = if view
        .groups
        .iter()
        .flat_map(|g| &g.options)
        .any(|p| p.image.is_some())
    {
        previews::load(stage, config, view.index, room).unwrap_or_default()
    } else {
        Default::default()
    };
    let mut groups = Vec::new();
    for group in view.groups {
        let options: Vec<_> = group
            .options
            .iter()
            .map(|p| {
                format!(
                    r#"{{"name":{},"description":{},"kind":"{:?}","selected":{},"image":{}}}"#,
                    quoted(&display(&p.name)),
                    quoted(&display(&p.description)),
                    p.kind,
                    p.selected,
                    p.image
                        .as_ref()
                        .and_then(|s| images.get(s))
                        .map_or(-1, |&id| id as i64)
                )
            })
            .collect();
        groups.push(format!(
            r#"{{"name":{},"kind":"{:?}","options":[{}]}}"#,
            quoted(&display(&group.name)),
            group.kind,
            options.join(",")
        ));
    }
    let json = format!(
        r#"{{"name":{},"index":{},"title":{},"groups":[{}]}}"#,
        quoted(name),
        view.index,
        quoted(&display(&view.name)),
        groups.join(",")
    );
    if json.len() > 2 << 20 {
        return Err(io::Error::other(
            "This installer page is too large to display.",
        ));
    }
    Ok(json)
}

pub(super) fn step(stage: &Path, answers: &str, room: u64) -> io::Result<String> {
    run(stage, answers, room, false)
}

pub(super) fn finish(stage: &Path, room: u64) -> io::Result<String> {
    run(
        stage,
        &fs::read_to_string(stage.join("reviewed"))?,
        room,
        true,
    )
}

fn run(stage: &Path, answers: &str, room: u64, finish: bool) -> io::Result<String> {
    let name = fs::read_to_string(stage.join("title"))?;
    let config =
        parse_config(&fs::read(stage.join("config.xml"))?).map_err(|e| io::Error::other(e.0))?;
    let parsed = parse_answers(answers)?;
    let (session, next) = Session::replay_visible(&config, &facts(stage)?, &parsed)
        .map_err(|e| io::Error::other(e.0))?;
    if let Some(index) = next {
        if finish {
            return Err(io::Error::other("Finish the installer choices first."));
        }
        return page(stage, &name, &config, session.view(index), room);
    }
    let entries = mod_archive::list(&stage.join(".mod-import.tmp"))
        .map_err(|e| io::Error::other(e.player_text()))?;
    let listing: Vec<_> = entries.iter().map(|e| e.path.clone()).collect();
    let Layout::Installer { prefix, .. } = layout(&listing).map_err(|e| io::Error::other(e.0))?
    else {
        return Err(io::Error::other("The installer archive changed."));
    };
    let plan = session
        .plan(&listing, &prefix)
        .map_err(|e| io::Error::other(e.to_string()))?;
    let wanted: Vec<_> = plan
        .copies
        .into_iter()
        .filter(|c| installable(&c.destination))
        .map(|c| (c.source, c.destination))
        .collect();
    // Recheck resolved destinations both at review and before final extraction.
    if let Some(name) = wanted.iter().find_map(|(_, dest)| unsupported_dll(dest)) {
        return Err(dll_error(name));
    }
    if wanted.is_empty() {
        return Err(io::Error::other("These choices install no game files."));
    }
    if finish {
        extract(stage, &wanted, room)?;
        return fs::read_to_string(stage.join("name"));
    }
    let (files, bytes) = mod_archive::wanted_size(&entries, &wanted);
    // Keep previews for Back unless their space is needed for installation.
    let mut available = room;
    if bytes > available && stage.join("previews").is_dir() {
        for entry in fs::read_dir(stage.join("previews"))? {
            let entry = entry?;
            let size = entry.metadata()?.len();
            fs::remove_file(entry.path())?;
            available = available.saturating_add(size);
        }
        let _ = fs::remove_file(stage.join("preview-index"));
    }
    if bytes > available {
        return Err(io::Error::other(
            "Not enough internal storage to unpack these files.",
        ));
    }
    fs::write(stage.join("reviewed"), answers)?;
    Ok(format!(
        r#"{{"name":{},"summary":{},"files":{},"bytes":{},"missing":{},"refused":{},"warnings":{}}}"#,
        quoted(&name),
        quoted(&summary(&config, &parsed)),
        files,
        bytes,
        plan.missing.len(),
        plan.refused.len(),
        quoted(&config.warnings.join("\n"))
    ))
}

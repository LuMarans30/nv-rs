use super::*;
use std::collections::BTreeMap;

const MAX_IMAGES: usize = 64;
const MAX_FILE: u64 = 8 << 20;
const MAX_TOTAL: u64 = 32 << 20;

fn paths(config: &Config, step: usize) -> impl Iterator<Item = &String> {
    config.steps[step]
        .groups
        .iter()
        .flat_map(|g| &g.plugins)
        .filter_map(|p| p.image.as_ref())
}

// One line of numeric IDs per step, in image order. A miss falls back to the
// archive index; Back and prefetched pages need not re-list a large archive.
fn cached_page(dir: &Path, config: &Config, step: usize) -> Option<BTreeMap<String, usize>> {
    let index = fs::read_to_string(dir.with_file_name("preview-index")).ok()?;
    let mut ids = index
        .strip_suffix('\n')?
        .split('\n')
        .nth(step)?
        .split_whitespace();
    let mut images = BTreeMap::new();
    for path in paths(config, step) {
        let token = ids.next()?;
        if token == "-" {
            continue;
        }
        let id = token.parse::<usize>().ok()?;
        if !dir.join(id.to_string()).is_file() {
            return None;
        }
        images.insert(path.clone(), id);
    }
    Some(images)
}

/// Numeric archive indices are stable for the private stage. Never use an XML path
/// as an output name. Prioritize this visible step; fill spare capacity in the same
/// extraction pass so a solid 7z usually only needs decoding once for artwork.
pub(super) fn load(
    stage: &Path,
    config: &Config,
    step: usize,
    room: u64,
) -> Option<BTreeMap<String, usize>> {
    let dir = stage.join("previews");
    if let Some(images) = cached_page(&dir, config, step) {
        return Some(images);
    }
    let archive = stage.join(".mod-import.tmp");
    let entries = mod_archive::list(&archive).ok()?;
    let listing: Vec<_> = entries.iter().map(|e| e.path.clone()).collect();
    let Layout::Installer { prefix, .. } = layout(&listing).ok()? else {
        return None;
    };
    let index = Listing::new(&listing).ok()?;
    let ids: BTreeMap<_, _> = listing
        .iter()
        .enumerate()
        .rev()
        .map(|(i, s)| (s.as_str(), i))
        .collect();
    fs::create_dir_all(&dir).ok()?;
    let mut cached = BTreeMap::new();
    for file in fs::read_dir(&dir).ok()?.flatten() {
        let id = file.file_name().to_str()?.parse::<usize>().ok()?;
        cached.insert(id, file.metadata().ok()?.len());
    }
    let mut budget = MAX_TOTAL.min(room.saturating_add(cached.values().sum::<u64>()));
    let mut chosen = BTreeSet::new();
    let mut images = BTreeMap::new();
    for i in std::iter::once(step).chain((0..config.steps.len()).filter(|&i| i != step)) {
        if i != step && chosen.len() == MAX_IMAGES {
            break;
        }
        for path in paths(config, i) {
            let Some(source) = index.file(&join(&prefix, path)) else {
                continue;
            };
            let id = ids[source];
            let size = entries[id].size;
            if !chosen.contains(&id) {
                if chosen.len() == MAX_IMAGES || size == 0 || size > MAX_FILE || size > budget {
                    continue;
                }
                chosen.insert(id);
                budget -= size;
            }
            images.insert(path.clone(), id);
        }
        if i == step && chosen.is_empty() {
            break;
        }
    }
    for (&id, &size) in &cached {
        if !chosen.contains(&id) || size != entries[id].size {
            fs::remove_file(dir.join(id.to_string())).ok()?;
        }
    }
    let wanted: Vec<_> = chosen
        .iter()
        .filter(|&&id| cached.get(&id) != Some(&entries[id].size))
        .map(|&id| (listing[id].clone(), id.to_string()))
        .collect();
    if !wanted.is_empty() {
        let limits = mod_archive::Limits {
            file: MAX_FILE,
            total: MAX_TOTAL,
            ..Default::default()
        };
        let _ = mod_archive::extract(&archive, &wanted, &dir, limits);
    }
    images.retain(|_, id| {
        dir.join(id.to_string())
            .metadata()
            .is_ok_and(|m| m.len() == entries[*id].size)
    });
    let mut manifest = String::new();
    for i in 0..config.steps.len() {
        for path in paths(config, i) {
            match images.get(path) {
                Some(id) => manifest.push_str(&id.to_string()),
                // A skipped prefetch must get another chance with first priority.
                None => manifest.push(if i == step { '-' } else { '?' }),
            }
            manifest.push(' ');
        }
        manifest.push('\n');
    }
    let _ = fs::write(stage.join("preview-index"), manifest);
    Some(images)
}

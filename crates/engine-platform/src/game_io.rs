//! The Android game and mod files, read in place from the user's SAF folders.
//!
//! The launcher used to copy the installation and every enabled mod into the app's private
//! storage and build a symlink overlay there. Instead, each SAF tree is walked once at start
//! (`GameDocumentTree.snapshot`, `PlayerDataTree.snapshotEnabledMods`) and packed across JNI as
//! one binary payload: the base game first, then the enabled mods in priority order, so a later
//! mod's file replaces an earlier one's and the folders merge as they did in the copied overlay.
//!
//! Lookups, listings and metadata then run in memory with no JNI call at all; only opening a
//! file crosses into Java once (`openDocumentFd`), which detaches a native descriptor that the
//! rest of the platform reads with `pread` (`files::read_at`) through the handle's kept file.
//!
//! Paths use the same virtual root as the old copies: `<files>/game` for the installation and,
//! when the mod profile is active, the same root for the merged mod overlay. [`routed`] and
//! [`resolve_path`] answer for a path under that root; everything else returns `None`.

// The index is built and read only on Android; the host build keeps it for these tests.
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use crate::profile_io::Document;
use std::{
    collections::HashMap,
    fs::File,
    io,
    path::{Component, Path, PathBuf},
};

#[cfg(target_os = "android")]
pub use android::{
    describe, exists, exists_text, install, is_dir, is_file, open, read, resolve_path,
    resolve_text, routed, routed_text, stored_name,
};

#[cfg(not(target_os = "android"))]
mod native_only {
    use super::*;

    pub fn describe(_: &Path, _: bool) -> Option<io::Result<Vec<Document>>> {
        None
    }
    pub fn open(_: &Path) -> Option<io::Result<File>> {
        None
    }
    pub fn read(_: &Path) -> Option<io::Result<Vec<u8>>> {
        None
    }
    pub fn is_file(_: &Path) -> bool {
        false
    }
    pub fn is_dir(_: &Path) -> bool {
        false
    }
    pub fn exists(_: &Path) -> bool {
        false
    }
    pub fn routed(_: &Path) -> bool {
        false
    }
    pub fn stored_name(_: &Path) -> Option<String> {
        None
    }
    pub fn resolve_path(_: &Path) -> Option<PathBuf> {
        None
    }
    pub fn routed_text(_: &str) -> bool {
        false
    }
    pub fn exists_text(_: &str) -> bool {
        false
    }
    pub fn resolve_text(_: &str) -> Option<PathBuf> {
        None
    }
}

#[cfg(not(target_os = "android"))]
pub use native_only::{
    describe, exists, exists_text, is_dir, is_file, open, read, resolve_path, resolve_text, routed,
    routed_text, stored_name,
};

/// Which SAF tree a node's file was indexed from; it decides which Java object opens it.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum TreeKind {
    Game,
    PlayerMods,
}

struct Node {
    /// The spelling the first layer that saw the name used (Windows keeps one casing per folder).
    name: String,
    directory: bool,
    size: u64,
    modified_ms: u64,
    source: TreeKind,
    doc_id: String,
    children: Vec<usize>,
    by_key: HashMap<Vec<u16>, usize>,
}

struct SnapshotEntry {
    directory: bool,
    size: u64,
    modified_ms: u64,
    rel_path: String,
    doc_id: String,
}

/// The merged, immutable index of the installation and (when modded) the enabled mods.
struct GameIndex {
    root: PathBuf,
    nodes: Vec<Node>,
}

impl GameIndex {
    fn new(root: PathBuf) -> Self {
        let name = root
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "game".into());
        Self {
            root,
            nodes: vec![Node {
                name,
                directory: true,
                size: 0,
                modified_ms: 0,
                source: TreeKind::Game,
                doc_id: String::new(),
                children: Vec::new(),
                by_key: HashMap::new(),
            }],
        }
    }

    fn key_of(name: &str) -> Vec<u16> {
        let units: Vec<u16> = name.encode_utf16().collect();
        crate::files::ntfs_key(&units)
    }

    /// Adds one tree's entries above what is already indexed: later layers win on a file, folders
    /// merge, and the first spelling of a name is kept.
    fn overlay(&mut self, entries: Vec<SnapshotEntry>, source: TreeKind) {
        for entry in entries {
            let parts: Vec<&str> = entry
                .rel_path
                .split('/')
                .filter(|part| !part.is_empty())
                .collect();
            let Some((leaf, folders)) = parts.split_last() else {
                continue;
            };
            // Java checks every name; the index itself never follows a relative part.
            if *leaf == "." || *leaf == ".." || folders.iter().any(|p| *p == "." || *p == "..") {
                continue;
            }
            let leaf = leaf.to_string();
            let mut parent = 0usize;
            for folder in folders {
                parent = self.ensure_dir(parent, folder, source);
            }
            self.insert_leaf(parent, &leaf, entry, source);
        }
    }

    fn ensure_dir(&mut self, parent: usize, name: &str, source: TreeKind) -> usize {
        let key = Self::key_of(name);
        if let Some(&id) = self.nodes[parent].by_key.get(&key) {
            let node = &mut self.nodes[id];
            if !node.directory {
                // A layer's file became another layer's folder: nothing of the file may stay.
                node.directory = true;
                node.size = 0;
                node.modified_ms = 0;
                node.doc_id.clear();
                node.children.clear();
                node.by_key.clear();
            }
            return id;
        }
        let id = self.nodes.len();
        self.nodes.push(Node {
            name: name.to_owned(),
            directory: true,
            size: 0,
            modified_ms: 0,
            source,
            doc_id: String::new(),
            children: Vec::new(),
            by_key: HashMap::new(),
        });
        self.nodes[parent].by_key.insert(key, id);
        self.nodes[parent].children.push(id);
        id
    }

    fn insert_leaf(&mut self, parent: usize, name: &str, entry: SnapshotEntry, source: TreeKind) {
        let key = Self::key_of(name);
        if let Some(&id) = self.nodes[parent].by_key.get(&key) {
            let node = &mut self.nodes[id];
            if entry.directory {
                if !node.directory {
                    node.children.clear();
                    node.by_key.clear();
                }
                node.directory = true;
                node.size = 0;
                node.doc_id.clear();
            } else {
                node.directory = false;
                node.size = entry.size;
                node.doc_id = entry.doc_id;
                node.children.clear();
                node.by_key.clear();
            }
            node.modified_ms = entry.modified_ms;
            node.source = source;
            return;
        }
        let id = self.nodes.len();
        self.nodes.push(Node {
            name: name.to_owned(),
            directory: entry.directory,
            size: entry.size,
            modified_ms: entry.modified_ms,
            source,
            doc_id: entry.doc_id,
            children: Vec::new(),
            by_key: HashMap::new(),
        });
        self.nodes[parent].by_key.insert(key, id);
        self.nodes[parent].children.push(id);
    }

    /// `FindFirstFileA` lists a folder in NTFS's order, whichever layer supplied the names.
    fn finalize_order(&mut self) {
        for index in 0..self.nodes.len() {
            if self.nodes[index].children.len() > 1 {
                // Keys are cached per child, so the spike stays the size of one directory.
                let mut children = std::mem::take(&mut self.nodes[index].children);
                children.sort_by_cached_key(|&id| Self::key_of(&self.nodes[id].name));
                self.nodes[index].children = children;
            }
        }
    }

    /// The parts of `path` below the virtual root, or `None` when the path is not under it.
    fn relative_parts(&self, path: &Path) -> Option<Vec<String>> {
        let path = normalize_lexical(path);
        let mut components = path.components();
        for root_part in self.root.components() {
            let next = components.next()?;
            if !next
                .as_os_str()
                .as_encoded_bytes()
                .eq_ignore_ascii_case(root_part.as_os_str().as_encoded_bytes())
            {
                return None;
            }
        }
        let mut parts = Vec::new();
        for component in components {
            match component {
                Component::Normal(part) => parts.push(part.to_str()?.to_owned()),
                _ => return None,
            }
        }
        Some(parts)
    }

    fn find<S: AsRef<str>>(&self, parts: &[S]) -> Option<usize> {
        let mut current = 0usize;
        for part in parts {
            let node = &self.nodes[current];
            if !node.directory {
                return None;
            }
            current = *node.by_key.get(&Self::key_of(part.as_ref()))?;
        }
        Some(current)
    }

    /// The virtual path with every part in the spelling the index stored, so that the caller and
    /// the index agree on a name's case without touching the file system.
    fn canonical_path<S: AsRef<str>>(&self, parts: &[S]) -> PathBuf {
        let mut path = self.root.clone();
        let mut current = 0usize;
        for (index, part) in parts.iter().enumerate() {
            let next = if self.nodes[current].directory {
                self.nodes[current]
                    .by_key
                    .get(&Self::key_of(part.as_ref()))
                    .copied()
            } else {
                None
            };
            match next {
                Some(id) => {
                    path.push(&self.nodes[id].name);
                    current = id;
                }
                None => {
                    // A name the index does not hold keeps the caller's spelling below here.
                    for rest in &parts[index..] {
                        path.push(rest.as_ref());
                    }
                    break;
                }
            }
        }
        path
    }

    fn document(&self, id: usize) -> Document {
        let node = &self.nodes[id];
        Document {
            name: node.name.clone(),
            directory: node.directory,
            size: node.size,
            modified_ms: node.modified_ms,
        }
    }
}

fn normalize_lexical(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for component in path.components() {
        match component {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

/// The game's path over this system's files, read exactly as `host_paths` reads it: `Z:` taken
/// off (in any spelling, `\\?\Z:\x` too) and `\` as `/`; `None` for a path this system does not
/// have (another drive, `\\server\share`, a stream), so `game_io` routes exactly the paths
/// `host_path` maps and no others.
fn host_text(text: &str) -> Option<PathBuf> {
    crate::host_paths::unix_text(text).ok().map(PathBuf::from)
}

fn decode_snapshot(bytes: &[u8]) -> io::Result<Vec<SnapshotEntry>> {
    let invalid = || io::Error::new(io::ErrorKind::InvalidData, "Truncated game snapshot");
    let mut at = 0usize;
    // A length comes from the payload, so `at + len` is checked: a 32-bit build would panic on
    // overflow instead of answering the truncated-payload error.
    let take = |at: usize, len: usize| -> io::Result<&[u8]> {
        let end = at.checked_add(len).ok_or_else(invalid)?;
        bytes.get(at..end).ok_or_else(invalid)
    };
    let read_u32 = |at: &mut usize| -> io::Result<u32> {
        let slice = take(*at, 4)?;
        *at += 4;
        Ok(u32::from_be_bytes(slice.try_into().expect("four bytes")))
    };
    let read_i64 = |at: &mut usize| -> io::Result<i64> {
        let slice = take(*at, 8)?;
        *at += 8;
        Ok(i64::from_be_bytes(slice.try_into().expect("eight bytes")))
    };
    let read_text = |at: &mut usize| -> io::Result<String> {
        let len = read_u32(at)? as usize;
        let slice = take(*at, len)?;
        *at += len;
        std::str::from_utf8(slice)
            .map(str::to_owned)
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "Invalid UTF-8 in snapshot"))
    };

    let count = read_u32(&mut at)? as usize;
    let mut entries = Vec::with_capacity(count.min(65_536));
    for _ in 0..count {
        let flag = *bytes.get(at).ok_or_else(invalid)?;
        at += 1;
        let size = read_i64(&mut at)?.max(0) as u64;
        let modified_ms = read_i64(&mut at)?.max(0) as u64;
        let rel_path = read_text(&mut at)?;
        let doc_id = read_text(&mut at)?;
        entries.push(SnapshotEntry {
            directory: flag != 0,
            size,
            modified_ms,
            rel_path,
            doc_id,
        });
    }
    if at != bytes.len() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Trailing bytes in game snapshot",
        ));
    }
    Ok(entries)
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        jni_sig, jni_str,
        objects::{JObject, JValue},
        refs::{Global, Reference},
        JavaVM,
    };
    use std::{io::Read, os::fd::FromRawFd, sync::OnceLock};
    use winit::platform::android::activity::AndroidApp;

    struct Backend {
        vm: JavaVM,
        game_tree: Global<JObject<'static>>,
        player_tree: Option<Global<JObject<'static>>>,
        index: GameIndex,
    }

    static BACKEND: OnceLock<Backend> = OnceLock::new();

    fn err(e: jni::errors::Error) -> io::Error {
        io::Error::other(e.to_string())
    }

    fn missing() -> io::Error {
        io::ErrorKind::NotFound.into()
    }

    /// Whether a pending Java exception was described and cleared; the caller turns it into an
    /// error of its own.
    fn clear_exception(env: &mut jni::Env) {
        if env.exception_check() {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }

    /// Loads the index the launcher wrote and keeps the Java trees' handles for opening files.
    ///
    /// <p>The tree walks happen in `PlayOperation`: a SAF walk here would block
    /// `NativeActivity.onStart` on the Java UI thread, which is what Android's unresponsive-window
    /// watchdog kills.
    pub fn install(app: &AndroidApp, root: PathBuf, modded: bool) -> io::Result<()> {
        let vfs = root
            .parent()
            .map(|files| files.join(".game-vfs"))
            .ok_or_else(|| io::Error::other("the app's files folder is unknown"))?;
        let read = |name: &str| {
            std::fs::read(vfs.join(name)).map_err(|e| {
                io::Error::new(
                    e.kind(),
                    format!("the game files were not indexed ({name}: {e}); tap Play again"),
                )
            })
        };
        let game_bytes = read("base.snapshot")?;
        let mod_bytes = if modded {
            Some(read("mods.snapshot")?)
        } else {
            None
        };

        // SAFETY: android-activity owns both references and keeps them for the activity lifetime.
        let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
        let opened = vm.attach_current_thread(|env| -> jni::errors::Result<_> {
            let activity = unsafe { JObject::from_raw(env, app.activity_as_ptr().cast()) };
            let game = env
                .call_method(
                    &activity,
                    jni_str!("gameFiles"),
                    jni_sig!("()Lorg/nvrs/android/GameDocumentTree;"),
                    &[],
                )?
                .l()?;
            if game.is_null() {
                return Err(jni::errors::Error::NullPtr("gameFiles"));
            }
            let game_global = env.new_global_ref(game)?;
            let player_global = if modded {
                let player = env
                    .call_method(
                        &activity,
                        jni_str!("playerData"),
                        jni_sig!("()Lorg/nvrs/android/PlayerDataTree;"),
                        &[],
                    )?
                    .l()?;
                if player.is_null() {
                    return Err(jni::errors::Error::NullPtr("playerData"));
                }
                Some(env.new_global_ref(player)?)
            } else {
                None
            };
            Ok((game_global, player_global))
        });
        let (game_tree, player_tree) = match opened {
            Ok(opened) => opened,
            Err(e) => {
                // Print the Java side's own message (the launch log keeps stderr) and leave the
                // thread without a pending exception.
                if let Err(describe) = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
                    clear_exception(env);
                    Ok(())
                }) {
                    eprintln!("nv-rs: could not describe the game folder error: {describe}");
                }
                return Err(err(e));
            }
        };

        let mut index = GameIndex::new(root);
        index.overlay(decode_snapshot(&game_bytes)?, TreeKind::Game);
        if let Some(bytes) = mod_bytes {
            index.overlay(decode_snapshot(&bytes)?, TreeKind::PlayerMods);
        }
        index.finalize_order();
        BACKEND
            .set(Backend {
                vm,
                game_tree,
                player_tree,
                index,
            })
            .map_err(|_| io::Error::other("The game files are already open"))
    }

    pub fn routed(path: &Path) -> bool {
        BACKEND
            .get()
            .is_some_and(|backend| backend.index.relative_parts(path).is_some())
    }

    pub fn routed_text(text: &str) -> bool {
        host_text(text).is_some_and(|path| routed(&path))
    }

    pub fn exists_text(text: &str) -> bool {
        host_text(text).is_some_and(|path| exists(&path))
    }

    pub fn resolve_text(text: &str) -> Option<PathBuf> {
        resolve_path(&host_text(text)?)
    }

    /// The same path in the index's spelling; a name the index does not hold is kept as given.
    pub fn resolve_path(path: &Path) -> Option<PathBuf> {
        let backend = BACKEND.get()?;
        let parts = backend.index.relative_parts(path)?;
        Some(backend.index.canonical_path(&parts))
    }

    pub fn stored_name(path: &Path) -> Option<String> {
        let backend = BACKEND.get()?;
        let parts = backend.index.relative_parts(path)?;
        let id = backend.index.find(&parts)?;
        Some(backend.index.nodes[id].name.clone())
    }

    pub fn describe(path: &Path, list: bool) -> Option<io::Result<Vec<Document>>> {
        let backend = BACKEND.get()?;
        let parts = backend.index.relative_parts(path)?;
        let Some(id) = backend.index.find(&parts) else {
            return Some(Err(missing()));
        };
        let node = &backend.index.nodes[id];
        if !list {
            return Some(Ok(vec![backend.index.document(id)]));
        }
        if !node.directory {
            return Some(Err(missing()));
        }
        Some(Ok(node
            .children
            .iter()
            .map(|&child| backend.index.document(child))
            .collect()))
    }

    pub fn is_file(path: &Path) -> bool {
        describe(path, false)
            .is_some_and(|found| found.is_ok_and(|docs| docs.first().is_some_and(|d| !d.directory)))
    }

    pub fn is_dir(path: &Path) -> bool {
        describe(path, false)
            .is_some_and(|found| found.is_ok_and(|docs| docs.first().is_some_and(|d| d.directory)))
    }

    pub fn exists(path: &Path) -> bool {
        describe(path, false).is_some_and(|found| found.is_ok_and(|docs| !docs.is_empty()))
    }

    pub fn open(path: &Path) -> Option<io::Result<File>> {
        let backend = BACKEND.get()?;
        let parts = backend.index.relative_parts(path)?;
        let Some(id) = backend.index.find(&parts) else {
            return Some(Err(missing()));
        };
        let node = &backend.index.nodes[id];
        if node.directory {
            return Some(Err(io::Error::from(io::ErrorKind::IsADirectory)));
        }
        let tree: &JObject = match node.source {
            TreeKind::Game => &backend.game_tree,
            TreeKind::PlayerMods => match backend.player_tree.as_ref() {
                Some(tree) => tree,
                None => return Some(Err(missing())),
            },
        };
        let doc_id = &node.doc_id;
        let result = backend
            .vm
            .attach_current_thread(|env| -> jni::errors::Result<i32> {
                let doc_id = env.new_string(doc_id)?;
                let fd = env.call_method(
                    tree,
                    jni_str!("openDocumentFd"),
                    jni_sig!("(Ljava/lang/String;)I"),
                    &[JValue::Object(&doc_id)],
                );
                if fd.is_err() {
                    clear_exception(env);
                }
                fd?.i()
            });
        Some(result.map_err(err).and_then(|fd| {
            if fd < 0 {
                return Err(missing());
            }
            // SAFETY: Java detached a valid, owned descriptor and handed it to this call.
            Ok(unsafe { File::from_raw_fd(fd) })
        }))
    }

    pub fn read(path: &Path) -> Option<io::Result<Vec<u8>>> {
        let file = open(path)?;
        Some((|| {
            let mut bytes = Vec::new();
            file?.read_to_end(&mut bytes)?;
            Ok(bytes)
        })())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn entry(directory: bool, size: u64, rel_path: &str, doc_id: &str) -> SnapshotEntry {
        SnapshotEntry {
            directory,
            size,
            modified_ms: 0,
            rel_path: rel_path.into(),
            doc_id: doc_id.into(),
        }
    }

    fn snapshot(rows: &[(&str, bool, u64, &str)]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&(rows.len() as u32).to_be_bytes());
        for (path, directory, size, id) in rows {
            out.push(u8::from(*directory));
            out.extend_from_slice(&(*size as i64).to_be_bytes());
            out.extend_from_slice(&0i64.to_be_bytes());
            out.extend_from_slice(&(path.len() as u32).to_be_bytes());
            out.extend_from_slice(path.as_bytes());
            out.extend_from_slice(&(id.len() as u32).to_be_bytes());
            out.extend_from_slice(id.as_bytes());
        }
        out
    }

    #[test]
    fn decode_reads_every_field() {
        let bytes = snapshot(&[
            ("FalloutNV.exe", false, 100, "exe"),
            ("Data", true, 0, "data"),
        ]);
        let entries = decode_snapshot(&bytes).unwrap();
        assert_eq!(entries.len(), 2);
        assert!(!entries[0].directory);
        assert_eq!(entries[0].size, 100);
        assert_eq!(entries[0].rel_path, "FalloutNV.exe");
        assert_eq!(entries[0].doc_id, "exe");
        assert!(entries[1].directory);
    }

    #[test]
    fn decode_refuses_truncated_payloads() {
        let bytes = snapshot(&[("Data/FalloutNV.esm", false, 7, "esm")]);
        for cut in [0, 3, 12, bytes.len() - 1] {
            assert!(decode_snapshot(&bytes[..cut]).is_err(), "cut {cut}");
        }
    }

    /// The launcher's golden payload, kept as hex text (`crates/engine-platform/tests/fixtures/
    /// snapshot-v1.hex`, `xxd -p` of the bytes: the repository holds no binary files).
    /// `android/tests/SnapshotTest.java` asserts its encoder writes these bytes.
    fn fixture_bytes() -> Vec<u8> {
        let hex = include_str!("../tests/fixtures/snapshot-v1.hex");
        let digits: Vec<u8> = hex.bytes().filter(u8::is_ascii_hexdigit).collect();
        digits
            .chunks(2)
            .map(|d| u8::from_str_radix(std::str::from_utf8(d).unwrap(), 16).unwrap())
            .collect()
    }

    #[test]
    fn the_launchers_fixture_decodes() {
        // `android/tests/SnapshotTest.java` encodes these rows with `SnapshotCodec.encode`: one
        // checked-in text file ties the launcher's writer to this decoder, so a change to either
        // that the other does not follow fails here (and in that test).
        let entries = decode_snapshot(&fixture_bytes()).unwrap();
        assert_eq!(entries.len(), 5);
        assert!(!entries[0].directory);
        assert_eq!(entries[0].rel_path, "FalloutNV.exe");
        assert_eq!(entries[0].size, 1_234_567);
        assert_eq!(entries[0].modified_ms, 1_700_000_000_123);
        assert_eq!(entries[0].doc_id, "primary:nv/FalloutNV.exe");
        assert!(entries[1].directory);
        assert_eq!(entries[1].rel_path, "Data");
        assert_eq!(entries[3].rel_path, "Data/Caf\u{e9}.esp");
        assert_eq!(entries[3].size, 7);
        assert_eq!(entries[3].modified_ms, 0);
        assert_eq!(entries[4].rel_path, "Data/Textures");
    }

    #[test]
    fn only_the_host_drive_maps_to_this_system() {
        // The game's own paths start on `Z:`; another drive is a drive this system does not
        // have, as `host_paths` answers, so it is never routed into the game's tree.
        assert_eq!(
            host_text(r"Z:\data\FalloutNV.esm"),
            Some(r"/data/FalloutNV.esm".into())
        );
        assert_eq!(
            host_text(r"z:/data/FalloutNV.esm"),
            Some(r"/data/FalloutNV.esm".into())
        );
        assert_eq!(
            host_text(r"\\?\Z:\data\FalloutNV.esm"),
            Some(r"/data/FalloutNV.esm".into())
        );
        assert_eq!(host_text(r"C:\data\FalloutNV.esm"), None);
        assert_eq!(host_text(r"\\server\share\x.dds"), None);
        // A path with no drive (the host's own spelling) is read from its `/` on.
        assert_eq!(
            host_text("/data/FalloutNV.esm"),
            Some(r"/data/FalloutNV.esm".into())
        );
    }

    #[test]
    fn later_mods_override_files_and_keep_the_first_casing() {
        let root = PathBuf::from("/data/user/0/org.nvrs.android/files/game");
        let mut index = GameIndex::new(root.clone());
        index.overlay(
            vec![
                entry(false, 100, "FalloutNV.exe", "g_exe"),
                entry(true, 0, "Data", "g_data"),
                entry(true, 0, "Data/Textures", "g_tex"),
                entry(false, 10, "Data/Textures/Wall.dds", "g_wall"),
                entry(false, 20, "Data/FalloutNV.esm", "g_esm"),
            ],
            TreeKind::Game,
        );
        index.overlay(
            vec![
                entry(true, 0, "Data/textures", "m_tex"),
                entry(false, 55, "Data/textures/wall.dds", "m_wall"),
                entry(false, 77, "Data/NewMod.esp", "m_esp"),
            ],
            TreeKind::PlayerMods,
        );
        index.finalize_order();

        let parts = index
            .relative_parts(Path::new(
                "/data/user/0/org.nvrs.android/files/game/DATA/TEXTURES/../textures/WALL.DDS",
            ))
            .unwrap();
        let id = index.find(&parts).unwrap();
        let node = &index.nodes[id];
        assert_eq!(node.name, "Wall.dds");
        assert_eq!(node.size, 55);
        assert_eq!(node.doc_id, "m_wall");
        assert_eq!(node.source, TreeKind::PlayerMods);
        assert_eq!(
            index.canonical_path(&parts),
            root.join("Data/Textures/Wall.dds")
        );

        // The mod's folder and the game's folder merged into one listing, in NTFS order.
        let data = index.find(&["data"]).unwrap();
        let names: Vec<&str> = index.nodes[data]
            .children
            .iter()
            .map(|&child| index.nodes[child].name.as_str())
            .collect();
        assert_eq!(names, ["FalloutNV.esm", "NewMod.esp", "Textures"]);
        let textures = index.find(&["Data", "Textures"]).unwrap();
        assert_eq!(
            index.nodes[textures]
                .children
                .iter()
                .map(|&child| index.nodes[child].name.as_str())
                .collect::<Vec<_>>(),
            ["Wall.dds"]
        );

        // A missing name keeps its spelling and is not found.
        assert!(index.find(&["Data", "missing.esp"]).is_none());
        assert_eq!(
            index.canonical_path(&["Data", "Missing.ESP"]),
            root.join("Data/Missing.ESP")
        );
    }

    #[test]
    fn a_later_folder_replaces_an_earlier_file_of_the_same_name() {
        let mut index = GameIndex::new(PathBuf::from("/game"));
        index.overlay(vec![entry(false, 1, "Data/Thing", "a")], TreeKind::Game);
        index.overlay(
            vec![
                entry(true, 0, "Data/Thing", "b"),
                entry(false, 2, "Data/Thing/Inside.bin", "c"),
            ],
            TreeKind::PlayerMods,
        );
        index.finalize_order();
        let thing = index.find(&["Data", "Thing"]).unwrap();
        assert!(index.nodes[thing].directory);
        assert_eq!(index.nodes[thing].source, TreeKind::PlayerMods);
        // Nothing of the replaced file may outlive it: its document and its size were the file's.
        assert!(index.nodes[thing].doc_id.is_empty());
        assert_eq!(index.nodes[thing].size, 0);
        assert_eq!(index.nodes[thing].modified_ms, 0);
        let inside = index.find(&["Data", "Thing", "Inside.bin"]).unwrap();
        assert_eq!(index.nodes[inside].size, 2);
    }

    #[test]
    fn paths_outside_the_root_are_not_routed() {
        let index = GameIndex::new(PathBuf::from("/data/files/game"));
        assert!(index
            .relative_parts(Path::new("/data/files/game"))
            .is_some());
        assert!(index
            .relative_parts(Path::new("/DATA/files/GAME/Data/FalloutNV.esm"))
            .is_some());
        assert!(index
            .relative_parts(Path::new("/data/files/game-old/Data"))
            .is_none());
        assert!(index.relative_parts(Path::new("/data/files")).is_none());
    }
}

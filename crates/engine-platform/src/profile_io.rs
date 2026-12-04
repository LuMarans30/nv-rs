//! The Android profile paths the guest sees are virtual: only this subtree is sent to
//! Android's document provider. Imported game assets and other hosts still use normal files.

use std::{fs::File, io, path::Path};

pub struct Document {
    pub name: String,
    pub directory: bool,
    pub size: u64,
    pub modified_ms: u64,
}

/// These methods return `None` for paths that don't belong to the Android profile. An error
/// from the provider must not fall through to the old private files.
#[cfg(target_os = "android")]
pub use android::{
    describe, install, make_dir, open_writable, remove, routed, with_startup_ini_snapshot, write,
};

#[cfg(not(target_os = "android"))]
mod native_only {
    use super::*;

    pub fn describe(_: &Path, _: bool) -> Option<io::Result<Vec<Document>>> {
        None
    }
    pub fn make_dir(_: &Path) -> Option<io::Result<()>> {
        None
    }
    pub fn open_writable(_: &Path) -> Option<io::Result<File>> {
        None
    }
    pub fn remove(_: &Path) -> Option<io::Result<bool>> {
        None
    }
    pub fn write(_: &Path, _: &[u8]) -> Option<io::Result<()>> {
        None
    }

    pub(super) fn routed_open(_: &Path, _: bool) -> Option<io::Result<File>> {
        None
    }
}

#[cfg(target_os = "android")]
use android::routed_open;
#[cfg(not(target_os = "android"))]
use native_only::routed_open;
#[cfg(not(target_os = "android"))]
pub use native_only::{describe, make_dir, open_writable, remove, write};

pub fn open(path: &Path) -> io::Result<File> {
    routed_open(path, false).unwrap_or_else(|| File::open(path))
}

pub fn read(path: &Path) -> io::Result<Vec<u8>> {
    use io::Read;
    #[cfg(target_os = "android")]
    if let Some(snapshot) = android::startup_ini(path) {
        return snapshot;
    }
    if let Some(file) = routed_open(path, false) {
        let mut bytes = Vec::new();
        file?.read_to_end(&mut bytes)?;
        Ok(bytes)
    } else {
        std::fs::read(path)
    }
}

pub fn is_file(path: &Path) -> bool {
    if let Some(doc) = describe(path, false) {
        return doc.is_ok_and(|d| d.first().is_some_and(|x| !x.directory));
    }
    path.is_file()
}

pub fn is_dir(path: &Path) -> bool {
    if let Some(doc) = describe(path, false) {
        return doc.is_ok_and(|d| d.first().is_some_and(|x| x.directory));
    }
    path.is_dir()
}

pub fn exists(path: &Path) -> bool {
    describe(path, false).map_or_else(
        || std::fs::metadata(path).is_ok(),
        |doc| doc.is_ok_and(|d| !d.is_empty()),
    )
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        jni_sig, jni_str,
        objects::{JObject, JObjectArray, JString, JValue},
        refs::{Global, Reference},
        Env, JavaVM,
    };
    use std::{
        io::Read,
        os::fd::FromRawFd,
        path::PathBuf,
        sync::{Mutex, OnceLock},
    };
    use winit::platform::android::activity::AndroidApp;

    struct Backend {
        vm: JavaVM,
        tree: Global<JObject<'static>>,
        profile: PathBuf,
    }

    static BACKEND: OnceLock<Backend> = OnceLock::new();
    const STARTUP_INIS: [&str; 2] = ["Fallout.ini", "FalloutPrefs.ini"];
    const MAX_SNAPSHOT_SIZE: u64 = 256 * 1024;
    type IniSnapshot = [Option<io::Result<Vec<u8>>>; STARTUP_INIS.len()];
    static STARTUP_INI: Mutex<IniSnapshot> = Mutex::new([None, None]);

    /// WinMain reads the same INIs once per setting. Snapshot just those two files after profile
    /// preparation, so this doesn't open a document-provider descriptor hundreds of times.
    pub fn with_startup_ini_snapshot<T>(start: impl FnOnce() -> T) -> T {
        let Some(backend) = BACKEND.get() else {
            return start();
        };
        let snapshot = STARTUP_INIS.map(|name| {
            match open(&backend.profile.join(name)) {
                Ok(file) => {
                    let mut bytes = Vec::new();
                    file.take(MAX_SNAPSHOT_SIZE + 1)
                        .read_to_end(&mut bytes)
                        .ok()?;
                    (bytes.len() as u64 <= MAX_SNAPSHOT_SIZE).then_some(Ok(bytes))
                }
                Err(e) if e.kind() == io::ErrorKind::NotFound => Some(Err(e)),
                // Leave oversized files and provider failures to the usual read/error path.
                Err(_) => None,
            }
        });
        struct EndSnapshot;
        impl Drop for EndSnapshot {
            fn drop(&mut self) {
                *STARTUP_INI.lock().unwrap() = [None, None];
            }
        }
        *STARTUP_INI.lock().unwrap() = snapshot;
        let _end = EndSnapshot;
        start()
    }

    fn ini_index(path: &Path) -> Option<usize> {
        let relative = relative(path, &BACKEND.get()?.profile)?.as_os_str();
        STARTUP_INIS
            .iter()
            .position(|name| relative.eq_ignore_ascii_case(name))
    }

    pub(super) fn startup_ini(path: &Path) -> Option<io::Result<Vec<u8>>> {
        let index = ini_index(path)?;
        STARTUP_INI.lock().unwrap()[index]
            .as_ref()
            .map(|snapshot| snapshot.as_ref().cloned().map_err(|e| e.kind().into()))
    }

    fn invalidate_ini(path: &Path) {
        if let Some(index) = ini_index(path) {
            STARTUP_INI.lock().unwrap()[index] = None;
        }
    }

    pub fn install(app: &AndroidApp, profile: PathBuf) -> io::Result<()> {
        // SAFETY: android-activity owns both references and keeps them for the activity lifetime.
        let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
        let tree = vm
            .attach_current_thread(|env| -> jni::errors::Result<_> {
                let activity = unsafe { JObject::from_raw(env, app.activity_as_ptr().cast()) };
                let tree = env
                    .call_method(
                        &activity,
                        jni_str!("playerData"),
                        jni_sig!("()Lorg/nvrs/android/PlayerDataTree;"),
                        &[],
                    )?
                    .l()?;
                env.new_global_ref(tree)
            })
            .map_err(err)?;
        BACKEND
            .set(Backend { vm, tree, profile })
            .map_err(|_| io::Error::other("Player data is already open"))
    }

    fn err(e: jni::errors::Error) -> io::Error {
        io::Error::other(e.to_string())
    }

    fn missing() -> io::Error {
        io::ErrorKind::NotFound.into()
    }

    fn relative<'a>(path: &'a Path, root: &Path) -> Option<&'a Path> {
        if let Ok(relative) = path.strip_prefix(root) {
            return Some(relative);
        }
        let mut components = path.components();
        for part in root.components() {
            if !components
                .next()?
                .as_os_str()
                .as_encoded_bytes()
                .eq_ignore_ascii_case(part.as_os_str().as_encoded_bytes())
            {
                return None;
            }
        }
        Some(components.as_path())
    }

    pub fn routed(path: &Path) -> bool {
        BACKEND
            .get()
            .is_some_and(|backend| relative(path, &backend.profile).is_some())
    }

    fn call<T>(
        path: &Path,
        f: impl FnOnce(&mut Env, &JObject, &JString) -> jni::errors::Result<T>,
    ) -> Option<io::Result<T>> {
        let backend = BACKEND.get()?;
        let Some(relative) = relative(path, &backend.profile)?.to_str() else {
            return Some(Err(io::Error::other("Invalid Android player file path")));
        };
        Some(
            backend
                .vm
                .attach_current_thread(|env| -> jni::errors::Result<_> {
                    let relative = env.new_string(relative)?;
                    let result = f(env, backend.tree.as_ref(), &relative);
                    if result.is_err() && env.exception_check() {
                        let _ = env.exception_describe();
                        let _ = env.exception_clear();
                    }
                    result
                })
                .map_err(err),
        )
    }

    pub(super) fn routed_open(path: &Path, writable: bool) -> Option<io::Result<File>> {
        call(path, |env, tree, rel| {
            env.call_method(
                tree,
                jni_str!("openFile"),
                jni_sig!("(Ljava/lang/String;Z)I"),
                &[JValue::Object(rel), JValue::Bool(writable)],
            )?
            .i()
        })
        .map(|result| {
            result.and_then(|fd| {
                if fd < 0 {
                    return Err(missing());
                }
                // SAFETY: Java detached a valid, owned descriptor and relinquished it to this call.
                Ok(unsafe { File::from_raw_fd(fd) })
            })
        })
    }

    pub fn open_writable(path: &Path) -> Option<io::Result<File>> {
        invalidate_ini(path);
        routed_open(path, true)
    }

    pub fn describe(path: &Path, list: bool) -> Option<io::Result<Vec<Document>>> {
        call(path, |env, tree, rel| {
            let array = env
                .call_method(
                    tree,
                    jni_str!("describe"),
                    jni_sig!("(Ljava/lang/String;Z)[Ljava/lang/String;"),
                    &[JValue::Object(rel), JValue::Bool(list)],
                )?
                .l()?;
            if array.is_null() {
                return Ok(None);
            }
            let array = JObjectArray::<JString>::cast_local(env, array)?;
            let mut rows = Vec::new();
            for i in 0..array.len(env)? {
                let row = array.get_element(env, i)?;
                rows.push(row.try_to_string(env)?);
                env.delete_local_ref(row);
            }
            Ok(Some(rows))
        })
        .map(|result| {
            result.and_then(|rows| {
                rows.ok_or_else(missing)?
                    .into_iter()
                    .map(|row| {
                        let mut fields = row.splitn(4, '\t');
                        let directory = fields.next() == Some("1");
                        let size = fields
                            .next()
                            .and_then(|x| x.parse().ok())
                            .unwrap_or_default();
                        let modified_ms = fields
                            .next()
                            .and_then(|x| x.parse().ok())
                            .unwrap_or_default();
                        let name = fields
                            .next()
                            .ok_or_else(|| io::Error::other("Invalid Android document metadata"))?
                            .into();
                        Ok(Document {
                            name,
                            directory,
                            size,
                            modified_ms,
                        })
                    })
                    .collect()
            })
        })
    }

    pub fn write(path: &Path, bytes: &[u8]) -> Option<io::Result<()>> {
        invalidate_ini(path);
        call(path, |env, tree, rel| {
            let data = env.byte_array_from_slice(bytes)?;
            env.call_method(
                tree,
                jni_str!("writeFile"),
                jni_sig!("(Ljava/lang/String;[B)V"),
                &[JValue::Object(rel), JValue::Object(&data)],
            )?
            .v()
        })
    }

    pub fn make_dir(path: &Path) -> Option<io::Result<()>> {
        call(path, |env, tree, rel| {
            env.call_method(
                tree,
                jni_str!("makeDirectory"),
                jni_sig!("(Ljava/lang/String;)V"),
                &[JValue::Object(rel)],
            )?
            .v()
        })
    }

    pub fn remove(path: &Path) -> Option<io::Result<bool>> {
        invalidate_ini(path);
        call(path, |env, tree, rel| {
            env.call_method(
                tree,
                jni_str!("removeFile"),
                jni_sig!("(Ljava/lang/String;)Z"),
                &[JValue::Object(rel)],
            )?
            .z()
        })
    }
}

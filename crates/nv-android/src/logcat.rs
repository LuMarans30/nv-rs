//! Android's log, written without a logging crate: `__android_log_write` is the one call every
//! Android program has (liblog, which `android-activity` and AAudio already put in the library's
//! NEEDED list), and a `log`/`android_logger` pair would be two new dependencies for one function.
//! Lines are tagged `nv-rs`, so `adb logcat -s nv-rs:V` shows the port's own and nothing else.

use std::ffi::CString;
use std::fs::File;
use std::io::{BufRead, BufReader, Write};
use std::os::fd::FromRawFd;
use std::os::raw::{c_char, c_int};
use std::sync::OnceLock;

/// `ANDROID_LOG_INFO`, `ANDROID_LOG_WARN` (`<android/log.h>`).
const INFO: c_int = 4;
const WARN: c_int = 5;
/// Linux's `O_CLOEXEC`: the pipe ends do not leak into a child.
const O_CLOEXEC: c_int = 0o2000000;
/// Native stdout/stderr copied into the launch log; past this only logcat keeps it, so the file
/// stays bounded even when the renderer or a driver writes without stopping.
const NATIVE_LOG_MAX: usize = 512 * 1024;

/// The launch log, when [`redirect_stdout_to_launch_log`] opened it: the port's own lines and
/// the native stdout/stderr reader both append here.
static LOG: OnceLock<File> = OnceLock::new();

extern "C" {
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    fn dup2(oldfd: c_int, newfd: c_int) -> c_int;
    fn pipe2(fds: *mut c_int, flags: c_int) -> c_int;
    fn close(fd: c_int) -> c_int;
}

/// Duplicates stdout and stderr into `NV_RS_LAUNCH_LOG` (the file `GameActivity` named in
/// `getFilesDir()`) and into logcat, so a native panic or a driver's own output is in the launch
/// log as well as under `adb logcat -s RustStdoutStderr`. Called at the top of `android_main`.
///
/// `android-activity` forwards stdout/stderr to logcat through its own pipe; replacing fds 1 and
/// 2 here would close that pipe. A pipe of our own keeps both destinations: a reader thread
/// copies each line to the file and to `RustStdoutStderr`.
pub fn redirect_stdout_to_launch_log() {
    let Some(path) = std::env::var_os("NV_RS_LAUNCH_LOG") else {
        return;
    };
    if LOG.get().is_some() {
        return;
    }
    let file = match std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(path)
    {
        Ok(file) => file,
        Err(e) => {
            warn(&format!("nv-rs: could not open the launch log: {e}"));
            return;
        }
    };
    let log = match file.try_clone() {
        Ok(log) => log,
        Err(e) => {
            warn(&format!("nv-rs: could not keep the launch log: {e}"));
            return;
        }
    };
    drop(file);
    if LOG.set(log).is_err() {
        return;
    }

    let mut fds = [0; 2];
    // SAFETY: pipe2 fills the two descriptors it is given.
    if unsafe { pipe2(fds.as_mut_ptr(), O_CLOEXEC) } != 0 {
        warn("nv-rs: could not make the launch log pipe");
        return;
    }
    let (read_fd, write_fd) = (fds[0], fds[1]);
    // SAFETY: dup2 with the pipe's valid write descriptor and the process's stdout/stderr.
    let out = unsafe { dup2(write_fd, 1) } == 1;
    let err = unsafe { dup2(write_fd, 2) } == 2;
    if write_fd > 2 {
        // SAFETY: fd 1 and 2 hold the pipe now.
        unsafe { close(write_fd) };
    }
    if !out || !err {
        if read_fd > 2 {
            // SAFETY: the reader is not used after the failure.
            unsafe { close(read_fd) };
        }
        warn("nv-rs: could not redirect stdout and stderr to the launch log");
        return;
    }

    let header = format!(
        "===== nv-rs native log (pid {}) =====\n",
        std::process::id()
    );
    append_file(&header);
    android_log(INFO, "RustStdoutStderr", header.trim_end());

    // SAFETY: read_fd is the pipe's read end and is owned here from now on.
    let reader = unsafe { File::from_raw_fd(read_fd) };
    let spawned = std::thread::Builder::new()
        .name("nv-rs launch log".into())
        .spawn(move || {
            let mut reader = BufReader::new(reader);
            let mut line = Vec::new();
            let mut written = 0usize;
            loop {
                line.clear();
                match reader.read_until(b'\n', &mut line) {
                    Ok(0) => break,
                    Ok(_) => {
                        if line.last() != Some(&b'\n') {
                            line.push(b'\n');
                        }
                        if written < NATIVE_LOG_MAX {
                            if written + line.len() > NATIVE_LOG_MAX {
                                append_file("[... native output truncated ...]\n");
                                written = NATIVE_LOG_MAX;
                            } else {
                                append_bytes(&line);
                                written += line.len();
                            }
                        }
                        let text = String::from_utf8_lossy(&line);
                        android_log(INFO, "RustStdoutStderr", text.trim_end());
                    }
                    Err(_) => break,
                }
            }
        });
    if let Err(e) = spawned {
        warn(&format!(
            "nv-rs: could not start the launch log reader: {e}"
        ));
    }
}

/// One line at info level.
pub fn info(line: &str) {
    write(INFO, line);
}

/// One line at warn level: something the run went on from.
pub fn warn(line: &str) {
    write(WARN, line);
}

/// A startup stage, so a launch that stopped early says where in the log.
pub fn stage(stage: &str) {
    write(INFO, &format!("stage: {stage}"));
}

fn write(prio: c_int, line: &str) {
    let text = line.replace('\0', "\\0");
    append_file(&format!("{text}\n"));
    android_log(prio, "nv-rs", &text);
}

/// Appends to the launch log when [`redirect_stdout_to_launch_log`] opened it.
fn append_file(text: &str) {
    append_bytes(text.as_bytes());
}

fn append_bytes(bytes: &[u8]) {
    if let Some(file) = LOG.get() {
        let _ = (&*file).write_all(bytes);
    }
}

fn android_log(prio: c_int, tag: &str, line: &str) {
    // A NUL in the line would cut it short; none of the port's own lines has one.
    let text = line.replace('\0', "\\0");
    let (Ok(text), Ok(tag)) = (CString::new(text), CString::new(tag)) else {
        return;
    };
    // SAFETY: both pointers are NUL-terminated and outlive the call; liblog only reads them.
    unsafe {
        __android_log_write(prio, tag.as_ptr(), text.as_ptr());
    }
}

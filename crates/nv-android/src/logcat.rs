//! Android's log, written without a logging crate: `__android_log_write` is the one call every
//! Android program has (liblog, which `android-activity` and AAudio already put in the library's
//! NEEDED list), and a `log`/`android_logger` pair would be two new dependencies for one function.
//! Lines are tagged `nv-rs`, so `adb logcat -s nv-rs:V` shows the port's own and nothing else.

use std::ffi::CString;
use std::os::raw::{c_char, c_int};

/// `ANDROID_LOG_INFO`, `ANDROID_LOG_WARN` (`<android/log.h>`).
const INFO: c_int = 4;
const WARN: c_int = 5;

extern "C" {
    fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

/// One line at info level.
pub fn info(line: &str) {
    write(INFO, line);
}

/// One line at warn level: something the run went on from.
pub fn warn(line: &str) {
    write(WARN, line);
}

fn write(prio: c_int, line: &str) {
    // A NUL in the line would cut it short; none of the port's own lines has one.
    let text = line.replace('\0', "\\0");
    let Ok(text) = CString::new(text) else {
        return;
    };
    let Ok(tag) = CString::new("nv-rs") else {
        return;
    };
    // SAFETY: both pointers are NUL-terminated and outlive the call; liblog only reads them.
    unsafe {
        __android_log_write(prio, tag.as_ptr(), text.as_ptr());
    }
}

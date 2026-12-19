//! The Android game library. Text helpers are also compiled for host tests.

#[cfg(target_os = "android")]
mod console_editor;
#[cfg(target_os = "android")]
mod entry;
#[cfg(target_os = "android")]
mod first_light;
#[cfg(target_os = "android")]
mod gyro;
#[cfg(target_os = "android")]
mod logcat;
#[cfg(any(target_os = "android", test))]
mod profile;
#[cfg(target_os = "android")]
mod text_editor;

#[cfg(target_os = "android")]
pub use entry::android_main;

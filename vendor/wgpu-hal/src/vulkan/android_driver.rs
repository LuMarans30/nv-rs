//! nv-rs: process-local Turnip loader for the Android :game process. Java has already checked
//! eligibility, selected a private package and written a trial marker before native startup.

use alloc::{ffi::CString, format, string::String};
use ash::vk;
use core::{
    ffi::{c_char, c_int, c_void},
    ptr,
    sync::atomic::{AtomicBool, Ordering},
};
use std::{
    env,
    os::unix::ffi::OsStrExt,
    sync::{Once, OnceLock},
};

use super::Instance;

static LOADER: OnceLock<Result<ash::Entry, String>> = OnceLock::new();
static TURNIP_SEEN: AtomicBool = AtomicBool::new(false);
static STOCK_ONLY: AtomicBool = AtomicBool::new(false);
static FIRST_PRESENT: Once = Once::new();

type OpenLibvulkan = unsafe extern "C" fn(
    c_int,
    c_int,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
    *const c_char,
    *mut *mut c_void,
) -> *mut c_void;

fn path_var(name: &str) -> Result<CString, String> {
    let value = env::var_os(name).ok_or_else(|| format!("missing {name}"))?;
    CString::new(value.as_bytes()).map_err(|_| format!("invalid {name}"))
}

fn load() -> Result<ash::Entry, String> {
    let directory = path_var("NV_ANDROID_DRIVER_DIR")?;
    let library = path_var("NV_ANDROID_DRIVER_LIBRARY")?;
    let hooks = path_var("NV_ANDROID_DRIVER_HOOKS")?;
    let temporary = path_var("NV_ANDROID_DRIVER_TEMP")?;
    let tool = unsafe { libloading::Library::new("libadrenotools.so") }
        .map_err(|e| format!("libadrenotools.so: {e}"))?;
    let open = unsafe { tool.get::<OpenLibvulkan>(b"adrenotools_open_libvulkan\0") }
        .map(|symbol| *symbol)
        .map_err(|e| format!("adrenotools_open_libvulkan: {e}"))?;
    // The hook can leave a namespace or references alive even on failure. Keep the loader and
    // tools mapped until process exit, including across cloned ash Entries and stock fallback.
    core::mem::forget(tool);
    let handle = unsafe {
        open(
            libc::RTLD_NOW,
            1,                  // ADRENOTOOLS_DRIVER_CUSTOM
            temporary.as_ptr(), // ignored on API 29+; needed for the API 28 copy path
            hooks.as_ptr(),
            directory.as_ptr(),
            library.as_ptr(),
            ptr::null(),
            ptr::null_mut(),
        )
    };
    if handle.is_null() {
        return Err("adrenotools could not open a hooked Vulkan loader".into());
    }
    let loader = unsafe { libloading::os::unix::Library::from_raw(handle) };
    let gipa = unsafe { loader.get::<vk::PFN_vkGetInstanceProcAddr>(b"vkGetInstanceProcAddr\0") }
        .map(|symbol| *symbol)
        .map_err(|e| format!("hooked vkGetInstanceProcAddr: {e}"));
    core::mem::forget(loader);
    let get_instance_proc_addr = gipa?;
    // The system loader supplies ash's global dispatch (not the imported HAL library).
    Ok(unsafe {
        ash::Entry::from_static_fn(ash::StaticFn {
            get_instance_proc_addr,
        })
    })
}

pub(super) fn try_instance(desc: &crate::InstanceDescriptor<'_>) -> Option<Instance> {
    if STOCK_ONLY.load(Ordering::Relaxed) || env::var_os("NV_ANDROID_DRIVER_DIR").is_none() {
        return None;
    }
    let result = (|| {
        let entry = LOADER.get_or_init(load).as_ref().map_err(Clone::clone)?;
        let instance = unsafe { Instance::init_with_entry(desc, None, entry.clone()) }
            .map_err(|e| format!("custom Vulkan instance: {e}"))?;
        if instance.shared.instance_api_version < vk::API_VERSION_1_1 {
            return Err("hooked Vulkan loader does not support Vulkan 1.1".into());
        }
        verify_turnip(instance.shared.raw_instance())?;
        Ok::<_, String>(instance)
    })();
    match result {
        Ok(instance) => {
            TURNIP_SEEN.store(true, Ordering::Relaxed);
            Some(instance)
        }
        Err(error) => {
            use_stock(&error);
            None
        }
    }
}

fn verify_turnip(instance: &ash::Instance) -> Result<(), String> {
    let devices = unsafe { instance.enumerate_physical_devices() }
        .map_err(|e| format!("custom Vulkan device enumeration: {e}"))?;
    for device in devices {
        let plain = unsafe { instance.get_physical_device_properties(device) };
        // Driver properties are core as of Vulkan 1.2. Current Turnip builds support this.
        if plain.api_version < vk::API_VERSION_1_2 {
            continue;
        }
        let mut driver = vk::PhysicalDeviceDriverProperties::default();
        let mut properties = vk::PhysicalDeviceProperties2::default().push_next(&mut driver);
        unsafe { instance.get_physical_device_properties2(device, &mut properties) };
        let name = driver
            .driver_name_as_c_str()
            .unwrap_or(c"?")
            .to_string_lossy();
        let info = driver
            .driver_info_as_c_str()
            .unwrap_or(c"?")
            .to_string_lossy();
        log(
            4,
            &format!(
                "Hooked Vulkan reported {name} {info} ({:?}, {:04x}:{:04x})",
                driver.driver_id, plain.vendor_id, plain.device_id
            ),
        );
        if driver.driver_id == vk::DriverId::MESA_TURNIP {
            return Ok(());
        }
    }
    Err("hooked Vulkan did not expose a Mesa Turnip adapter".into())
}

/// The renderer can retry startup once if the verified Turnip adapter cannot open a device or
/// surface. This only changes future instances; it never replaces the driver under a live one.
#[must_use]
pub fn retry_with_stock(reason: &str) -> bool {
    TURNIP_SEEN.load(Ordering::Relaxed) && use_stock(reason)
}

fn use_stock(reason: &str) -> bool {
    if STOCK_ONLY.swap(true, Ordering::Relaxed) {
        return false;
    }
    log(5, &format!("Using stock Vulkan: {reason}"));
    true
}

pub(super) fn frame_presented() {
    if !TURNIP_SEEN.load(Ordering::Relaxed) || STOCK_ONLY.load(Ordering::Relaxed) {
        return;
    }
    FIRST_PRESENT.call_once(|| {
        let Some(trial) = env::var_os("NV_ANDROID_DRIVER_TRIAL") else {
            return;
        };
        match std::fs::remove_file(trial) {
            Ok(()) => log(4, "Turnip presented its first frame"),
            Err(e) => log(5, &format!("Could not clear Turnip trial marker: {e}")),
        }
    });
}

#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
}

fn log(priority: c_int, message: &str) {
    if let Ok(text) = CString::new(message) {
        unsafe { __android_log_write(priority, c"nv-rs".as_ptr(), text.as_ptr()) };
    }
}

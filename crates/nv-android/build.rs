//! ELF segment alignment for the Android library.

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        // NDK r27 otherwise links with 4 KiB alignment. Android devices with 16 KiB
        // pages need 16 KiB-aligned LOAD segments, even when the APK extracts the library.
        println!("cargo:rustc-link-arg-cdylib=-Wl,-z,max-page-size=16384");
    }
}

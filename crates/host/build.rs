fn main() {
    println!("cargo:rerun-if-env-changed=NV_LIBDEFLATE_DIR");
    if std::env::var_os("CARGO_FEATURE_LIBDEFLATE_EXPERIMENT").is_none() {
        return;
    }
    let dir = std::env::var("NV_LIBDEFLATE_DIR").expect(
        "libdeflate-experiment needs NV_LIBDEFLATE_DIR pointing to a target-built libdeflate.a",
    );
    let archive = std::path::Path::new(&dir).join("libdeflate.a");
    assert!(archive.is_file(), "not found: {}", archive.display());
    println!("cargo:rerun-if-changed={}", archive.display());
    println!("cargo:rustc-link-search=native={dir}");
    println!("cargo:rustc-link-lib=static=deflate");
}

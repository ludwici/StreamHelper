fn main() {
    println!("cargo:rustc-link-search=native={}/../softcam/dist/lib/x64", env!("CARGO_MANIFEST_DIR"));
    tauri_build::build()
}

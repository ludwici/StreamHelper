fn main() {
    println!("cargo:rerun-if-changed=decoder.cpp");
    cc::Build::new().cpp(true).file("decoder.cpp").flag("/std:c++17").compile("decoder");
    for lib in ["mfplat","mfuuid","wmcodecdspuuid","ole32"] {
        println!("cargo:rustc-link-lib={lib}");
    }
    println!("cargo:rustc-link-search=native={}/../softcam/dist/lib/x64", env!("CARGO_MANIFEST_DIR"));
    tauri_build::build()
}

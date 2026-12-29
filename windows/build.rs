fn main() {
    println!("cargo:rerun-if-changed=decoder.cpp");
    println!("cargo:rerun-if-changed=frame_broker.cpp");
    println!("cargo:rerun-if-changed=vcam/frame_ipc.h");
    cc::Build::new().cpp(true).file("decoder.cpp").file("frame_broker.cpp").flag("/std:c++17").compile("decoder");
    for lib in ["mfplat","mfuuid","wmcodecdspuuid","ole32","advapi32"] {
        println!("cargo:rustc-link-lib={lib}");
    }
    tauri_build::build()
}

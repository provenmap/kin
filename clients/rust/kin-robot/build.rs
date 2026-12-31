//! Generates the RobotLink client from the proto in the repository. The proto is not copied into this crate, so the
//! crate builds only from a checkout of the Kin repository.

use std::path::PathBuf;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let manifest = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR")?);
    let include = manifest.join("../../../kin/robot-gateway/src/main/proto");
    let proto = include.join("kin/robot/v1/robot_link.proto");
    if !proto.exists() {
        return Err(format!(
            "{} not found: kin-robot builds from a checkout of the Kin repository",
            proto.display()
        )
        .into());
    }
    println!("cargo:rerun-if-changed={}", proto.display());
    // There may be no protoc on the machine; use the one the build dependency brings.
    std::env::set_var("PROTOC", protoc_bin_vendored::protoc_bin_path()?);
    tonic_prost_build::configure()
        .build_server(false)
        // The generated `connect(dst)` constructor would clash with the `Connect` rpc's method.
        .build_transport(false)
        .compile_protos(&[proto], &[include])?;
    Ok(())
}

//! Windows-only: embed the approved ∞ icon into the exe resources.
//! No-op on other platforms so Linux/macOS builds stay clean.

fn main() {
    println!("cargo:rerun-if-changed=../../assets/generated-v2/icon-framed.ico");
    if std::env::var("CARGO_CFG_WINDOWS").is_ok() {
        let mut res = winresource::WindowsResource::new();
        res.set_icon("../../assets/generated-v2/icon-framed.ico");
        res.set("ProductName", "∞");
        res.set(
            "FileDescription",
            "∞ — send and receive anything between any devices",
        );
        if let Err(e) = res.compile() {
            panic!("failed to embed Windows icon resource: {e}");
        }
    }
}

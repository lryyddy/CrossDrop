#[path = "src/art.rs"]
mod art;
fn main() {
    println!("cargo:rustc-link-arg=/DEBUG:NONE");
    println!("cargo:rerun-if-changed=src/art.rs");
    let mut header = vec![0, 0, 1, 0, 5, 0];
    let mut data = Vec::<u8>::new();
    for n in [16usize, 24, 32, 48, 128] {
        let bitmap = art::logo(n);
        let mut dib = vec![];
        for value in [40, n, 2 * n, 0x200001, 0, n * n * 4, 0, 0, 0, 0] {
            dib.extend((value as u32).to_le_bytes())
        }
        for row in bitmap.chunks(n * 4).rev() {
            for p in row.chunks(4) {
                dib.extend([p[2], p[1], p[0], p[3]])
            }
        }
        dib.resize(dib.len() + n.div_ceil(32) * 4 * n, 0);
        header.extend([n as u8, n as u8, 0, 0, 1, 0, 32, 0]);
        header.extend((dib.len() as u32).to_le_bytes());
        header.extend(((86 + data.len()) as u32).to_le_bytes());
        data.extend(dib);
    }
    header.extend(data);
    let icon = format!("{}/app.ico", std::env::var("OUT_DIR").unwrap());
    std::fs::write(&icon, header).unwrap();
    winresource::WindowsResource::new()
        .set_icon(&icon)
        .set("FileDescription", "极速互传")
        .set("ProductName", "极速互传")
        .set("ProductVersion", "1.0.2")
        .compile()
        .unwrap();
    slint_build::compile_with_config(
        "ui/main.slint",
        slint_build::CompilerConfiguration::new().with_style("fluent".into()),
    )
    .unwrap();
}

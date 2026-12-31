# tinyasr (vendored runtime)

Zero-dependency INT4 Zipformer2/Zapformer speech recognition runtime in pure Rust + C ABI.

- Upstream repository: https://github.com/dkaraush/tinyasr
- Upstream commit: `c2e03f26442ab2e4b9e14c3919a85eede2f86d84`
- License: Apache License 2.0 (see [LICENSE](LICENSE))
- Local fix: `src/kernels.rs` ARM64 `Path::Mmla` row/column panel offset computation (`row_off + j0 - c0`) preventing unsigned underflow when `2 * p0 == r0` and `c0 > 0` under debug overflow checks.

No prebuilt model binaries or `.wasm` artifacts are bundled in this directory.

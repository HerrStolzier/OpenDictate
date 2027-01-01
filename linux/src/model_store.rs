//! Explicit local model catalog, SHA-256-verified downloads and deletion.
//!
//! Models live under `$XDG_DATA_HOME/opendictate/models/` (`0700`). Dictation
//! never triggers a download; every download requires explicit user action
//! (`opendictate model download …` or confirmation during `opendictate setup`).

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufRead, IsTerminal, Read, Write};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::Duration;

use flate2::read::DeflateDecoder;
use flate2::Crc;
use serde::Deserialize;
use sha2::{Digest, Sha256};

use crate::i18n::t;
use crate::{ort_ffi, path_error, paths, settings, tr};

#[derive(Debug, Deserialize)]
pub struct Manifest {
    pub runtime: RuntimeManifest,
    pub speech: SpeechManifest,
    pub tinyasr: SpeechManifest,
    pub translation: TranslationManifest,
}

#[derive(Debug, Deserialize)]
pub struct RuntimeManifest {
    pub version: String,
    pub license: String,
    pub linux: BTreeMap<String, RuntimeArchive>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct RuntimeArchive {
    pub url: String,
    pub bytes: u64,
    pub sha256: String,
    pub zip_member: String,
}

#[derive(Debug, Deserialize)]
pub struct SpeechManifest {
    pub id: String,
    pub name: String,
    pub license: String,
    pub base_url: String,
    pub languages: Vec<String>,
    pub files: BTreeMap<String, FileSpec>,
}

#[derive(Debug, Deserialize)]
pub struct TranslationManifest {
    pub license: String,
    pub base_url: String,
    pub pairs: BTreeMap<String, BTreeMap<String, FileSpec>>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct FileSpec {
    pub bytes: u64,
    pub sha256: String,
}

pub fn manifest() -> &'static Manifest {
    static MANIFEST: OnceLock<Manifest> = OnceLock::new();
    MANIFEST.get_or_init(|| {
        serde_json::from_str(include_str!("../../fixtures/local-models/manifest.json"))
            .expect("checked-in local model manifest")
    })
}

pub fn arch_key() -> Option<&'static str> {
    if cfg!(target_arch = "x86_64") {
        Some("x86_64")
    } else if cfg!(target_arch = "aarch64") {
        Some("aarch64")
    } else {
        None
    }
}

pub fn runtime_archive() -> Option<&'static RuntimeArchive> {
    arch_key().and_then(|arch| manifest().runtime.linux.get(arch))
}

pub fn managed_runtime_path(models_root: &Path) -> PathBuf {
    let filename = runtime_archive()
        .and_then(|a| a.zip_member.rsplit('/').next())
        .unwrap_or("libonnxruntime.so");
    models_root.join("runtime").join(filename)
}

/// Resolves the ONNX Runtime shared library: managed download first, then
/// system installation (such as `/usr/lib/libonnxruntime.so` on Arch).
pub fn resolve_runtime_lib(models_root: &Path) -> Option<PathBuf> {
    let managed = managed_runtime_path(models_root);
    if is_regular_non_symlink(&managed) {
        return Some(managed);
    }
    ort_ffi::find_system_ort()
}

pub fn speech_dir(models_root: &Path) -> PathBuf {
    models_root.join("speech")
}

pub fn tinyasr_dir(models_root: &Path) -> PathBuf {
    models_root.join("tinyasr")
}

pub fn resolve_tinyasr_files_in_dir(dir: &Path) -> Option<(PathBuf, PathBuf)> {
    let asr_candidates = [
        "opendictate-tinyasr-dach-v2.tzf.gz",
        "opendictate-tinyasr-dach-v2-schweiz.tzf.gz",
        "opendictate-tinyasr-dach-en-v2.tzf.gz",
        "opendictate-dach-v2.tzf.gz",
        "opendictate-tinyasr-dach-v2.tzf",
        "opendictate-dach-v1-qat.tzf.gz",
        "opendictate-dach-v1.tzf.gz",
        "opendictate-dach-v1-qat.tzf",
        "opendictate-dach-v1.tzf",
        "model.tzf.gz",
        "model.tzf",
    ];
    let vad_candidates = ["silero_vad.onnx.gz", "silero_vad.onnx"];
    let asr = asr_candidates
        .iter()
        .map(|name| dir.join(name))
        .find(|p| is_regular_non_symlink(p))?;
    let vad = vad_candidates
        .iter()
        .map(|name| dir.join(name))
        .find(|p| is_regular_non_symlink(p))?;
    Some((asr, vad))
}

pub fn is_tinyasr_installed(models_root: &Path) -> bool {
    resolve_tinyasr_files_in_dir(&tinyasr_dir(models_root)).is_some()
}

pub fn tinyasr_total_bytes() -> u64 {
    manifest().tinyasr.files.values().map(|f| f.bytes).sum()
}

pub fn is_tinyasr_verified(models_root: &Path) -> bool {
    let dir = tinyasr_dir(models_root);
    manifest().tinyasr.files.iter().all(|(name, spec)| {
        let path = dir.join(name);
        has_exact_file(&path, spec.bytes) && file_matches_sha256(&path, &spec.sha256)
    })
}

pub fn pair_dir(models_root: &Path, pair: &str) -> PathBuf {
    models_root.join("translation").join(pair)
}

pub fn speech_total_bytes() -> u64 {
    manifest().speech.files.values().map(|f| f.bytes).sum()
}

pub fn pair_total_bytes(pair: &str) -> Option<u64> {
    manifest()
        .translation
        .pairs
        .get(pair)
        .map(|files| files.values().map(|f| f.bytes).sum())
}

pub fn is_speech_installed(models_root: &Path) -> bool {
    let dir = speech_dir(models_root);
    manifest()
        .speech
        .files
        .iter()
        .all(|(name, spec)| has_exact_file(&dir.join(name), spec.bytes))
}

pub fn is_speech_verified(models_root: &Path) -> bool {
    let dir = speech_dir(models_root);
    manifest().speech.files.iter().all(|(name, spec)| {
        let path = dir.join(name);
        has_exact_file(&path, spec.bytes) && file_matches_sha256(&path, &spec.sha256)
    })
}

pub fn is_pair_installed(models_root: &Path, pair: &str) -> bool {
    let Some(files) = manifest().translation.pairs.get(pair) else {
        return false;
    };
    let dir = pair_dir(models_root, pair);
    files
        .iter()
        .all(|(name, spec)| has_exact_file(&dir.join(name), spec.bytes))
}

pub fn is_pair_verified(models_root: &Path, pair: &str) -> bool {
    let Some(files) = manifest().translation.pairs.get(pair) else {
        return false;
    };
    let dir = pair_dir(models_root, pair);
    files.iter().all(|(name, spec)| {
        let path = dir.join(name);
        has_exact_file(&path, spec.bytes) && file_matches_sha256(&path, &spec.sha256)
    })
}

pub fn installed_pairs(models_root: &Path) -> Vec<String> {
    manifest()
        .translation
        .pairs
        .keys()
        .filter(|pair| is_pair_installed(models_root, pair))
        .cloned()
        .collect()
}

fn is_regular_non_symlink(path: &Path) -> bool {
    fs::symlink_metadata(path)
        .is_ok_and(|m| m.file_type().is_file() && !m.file_type().is_symlink() && m.len() > 0)
}

fn has_exact_file(path: &Path, expected_bytes: u64) -> bool {
    fs::symlink_metadata(path).is_ok_and(|m| {
        m.file_type().is_file() && !m.file_type().is_symlink() && m.len() == expected_bytes
    })
}

pub fn primary_lang(code: &str) -> String {
    code.split('-').next().unwrap_or(code).to_ascii_lowercase()
}

pub fn speech_supports_language(code: &str) -> bool {
    let lang = primary_lang(code);
    manifest().speech.languages.iter().any(|l| l == &lang)
}

/// Resolves the Firefox Translations model pair(s) needed for `source -> target`.
/// Direct pairs to or from English take one package; non-English pairs chain
/// `source-en` and `en-target` transparently.
pub fn plan_translation_pairs(source_code: &str, target_code: &str) -> Result<Vec<String>, String> {
    let src = primary_lang(source_code);
    let tgt = primary_lang(target_code);
    if src == tgt {
        return Ok(Vec::new());
    }
    let catalog = &manifest().translation.pairs;
    if src == "en" {
        let pair = format!("en-{tgt}");
        if catalog.contains_key(&pair) {
            return Ok(vec![pair]);
        }
    } else if tgt == "en" {
        let pair = format!("{src}-en");
        if catalog.contains_key(&pair) {
            return Ok(vec![pair]);
        }
    } else {
        let first = format!("{src}-en");
        let second = format!("en-{tgt}");
        if catalog.contains_key(&first) && catalog.contains_key(&second) {
            return Ok(vec![first, second]);
        }
    }
    Err(tr!(
        "Für die Sprachrichtung {src} → {tgt} gibt es noch kein lokales Übersetzungspaket.",
        "No local translation package is available for {src} → {tgt} yet."
    ))
}

pub fn format_mib(bytes: u64) -> String {
    let mib = bytes as f64 / (1024.0 * 1024.0);
    if mib >= 100.0 {
        format!("{:.0} MB", mib)
    } else {
        format!("{:.1} MB", mib)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub enum Package {
    Runtime,
    Speech,
    TinyAsr,
    Translation(String),
}

impl Package {
    pub fn bytes(&self) -> Result<u64, String> {
        match self {
            Self::Runtime => runtime_archive().map(|a| a.bytes).ok_or_else(|| {
                tr!(
                    "Für diese Prozessorarchitektur ist kein fertiges ONNX-Runtime-Paket hinterlegt; installiere `onnxruntime-cpu` über die Paketverwaltung.",
                    "No prebuilt ONNX Runtime archive is configured for this CPU architecture; install `onnxruntime-cpu` via your package manager."
                )
            }),
            Self::Speech => Ok(speech_total_bytes()),
            Self::TinyAsr => Ok(tinyasr_total_bytes()),
            Self::Translation(pair) => pair_total_bytes(pair).ok_or_else(|| {
                tr!(
                    "Unbekanntes Übersetzungspaket: {pair}.",
                    "Unknown translation package: {pair}."
                )
            }),
        }
    }

    pub fn label(&self) -> String {
        match self {
            Self::Runtime => format!(
                "ONNX Runtime {} ({})",
                manifest().runtime.version,
                manifest().runtime.license
            ),
            Self::Speech => format!("{} ({})", manifest().speech.name, manifest().speech.license),
            Self::TinyAsr => format!(
                "{} ({})",
                manifest().tinyasr.name,
                manifest().tinyasr.license
            ),
            Self::Translation(pair) => format!(
                "Firefox Translations {pair} ({})",
                manifest().translation.license
            ),
        }
    }

    pub fn is_verified(&self, models_root: &Path) -> bool {
        match self {
            Self::Runtime => resolve_runtime_lib(models_root).is_some(),
            Self::Speech => is_speech_verified(models_root),
            Self::TinyAsr => is_tinyasr_verified(models_root),
            Self::Translation(pair) => is_pair_verified(models_root, pair),
        }
    }
}

/// CLI entry point for `opendictate model …`.
pub fn run_cli(args: &[&str]) -> Result<(), String> {
    let models_root = paths::models_dir().map_err(path_error)?;
    match args {
        [] | ["status"] | ["list"] => show_status(&models_root),
        ["stop"] => {
            crate::local_daemon::stop_if_running();
            println!(
                "{}",
                t(
                    "Lokaler Hintergrund-Dienst gestoppt.",
                    "Local background worker stopped."
                )
            );
            Ok(())
        }
        ["remove", target] => remove_command(&models_root, target),
        ["import-tinyasr", source_dir] => {
            import_tinyasr_command(&models_root, Path::new(source_dir))
        }
        ["download", rest @ ..] if !rest.is_empty() => download_command(&models_root, rest),
        _ => Err(tr!(
            "Benutzung: `opendictate model status`, `opendictate model download <tinyasr|speech|SPRACHE|PAAR> [--yes]`, `opendictate model import-tinyasr <ORDNER>` oder `opendictate model remove <tinyasr|speech|PAAR|all>`.",
            "Usage: `opendictate model status`, `opendictate model download <tinyasr|speech|LANG|PAIR> [--yes]`, `opendictate model import-tinyasr <DIR>` or `opendictate model remove <tinyasr|speech|PAIR|all>`."
        )),
    }
}

fn show_status(models_root: &Path) -> Result<(), String> {
    let rt_status = if is_regular_non_symlink(&managed_runtime_path(models_root)) {
        t("geladen (lokal)", "installed (local)").to_string()
    } else if let Some(sys) = ort_ffi::find_system_ort() {
        tr!("System ({})", "system ({})", sys.display())
    } else {
        let sz = runtime_archive()
            .map(|a| format_mib(a.bytes))
            .unwrap_or_else(|| "–".to_string());
        tr!("fehlt ({sz})", "missing ({sz})")
    };
    println!(
        "{}",
        tr!(
            "Laufzeit (ONNX Runtime, {}): {rt_status}",
            "Runtime (ONNX Runtime, {}): {rt_status}",
            manifest().runtime.license
        )
    );

    let speech_state = if is_speech_installed(models_root) {
        t("geladen", "installed").to_string()
    } else {
        tr!(
            "fehlt ({})",
            "missing ({})",
            format_mib(speech_total_bytes())
        )
    };
    println!(
        "{}",
        tr!(
            "Spracherkennung (speech · {}, {}): {speech_state}",
            "Speech recognition (speech · {}, {}): {speech_state}",
            manifest().speech.name,
            manifest().speech.license
        )
    );
    let tiny_state = if is_tinyasr_installed(models_root) {
        t("geladen", "installed").to_string()
    } else {
        tr!(
            "fehlt ({})",
            "missing ({})",
            format_mib(tinyasr_total_bytes())
        )
    };
    println!(
        "{}",
        tr!(
            "Kompakte Spracherkennung (tinyasr · {}, {}): {tiny_state}",
            "Compact speech recognition (tinyasr · {}, {}): {tiny_state}",
            manifest().tinyasr.name,
            manifest().tinyasr.license
        )
    );

    let installed = installed_pairs(models_root);
    if installed.is_empty() {
        println!(
            "{}",
            t(
                "Übersetzungspakete (MPL-2.0): noch keins geladen",
                "Translation packages (MPL-2.0): none installed yet"
            )
        );
    } else {
        println!(
            "{}",
            tr!(
                "Übersetzungspakete geladen (MPL-2.0): {}",
                "Installed translation packages (MPL-2.0): {}",
                installed.join(", ")
            )
        );
    }
    let available: Vec<&str> = manifest()
        .translation
        .pairs
        .keys()
        .map(String::as_str)
        .collect();
    println!(
        "{}",
        tr!(
            "Verfügbare Sprachpaare (je ~34–56 MB): {}",
            "Available language pairs (~34–56 MB each): {}",
            available.join(", ")
        )
    );
    println!(
        "{}",
        tr!("Speicherort: {}", "Storage path: {}", models_root.display())
    );
    Ok(())
}

fn resolve_requested_packages(
    models_root: &Path,
    tokens: &[&str],
    default_source_lang: &str,
) -> Result<(Vec<Package>, Vec<String>), String> {
    let mut packages = Vec::new();
    let mut notes = Vec::new();
    let mut needs_runtime = false;

    for &raw in tokens {
        match raw {
            "speech" | "parakeet" => {
                packages.push(Package::Speech);
                needs_runtime = true;
            }
            "tinyasr" | "tinyasr-dach-v2" | "dach-fast" => {
                packages.push(Package::TinyAsr);
            }
            "runtime" => {
                packages.push(Package::Runtime);
            }
            other if manifest().translation.pairs.contains_key(other) => {
                packages.push(Package::Translation(other.to_string()));
                needs_runtime = true;
            }
            other if other.contains('-') => {
                let Some((src, tgt)) = other.split_once('-') else {
                    unreachable!();
                };
                let pairs = plan_translation_pairs(src, tgt)?;
                if pairs.len() == 2 {
                    notes.push(tr!(
                        "Hinweis: {src} → {tgt} nutzt zwei Sprachpakete über Englisch ({} + {}).",
                        "Note: {src} → {tgt} chains two packages via English ({} + {}).",
                        pairs[0],
                        pairs[1]
                    ));
                }
                for pair in pairs {
                    packages.push(Package::Translation(pair));
                }
                needs_runtime = true;
            }
            target_code => {
                settings::validate_language(target_code)?;
                let pairs = plan_translation_pairs(default_source_lang, target_code)?;
                if pairs.is_empty() {
                    notes.push(tr!(
                        "Hinweis: Ausgangs- und Zielsprache sind beide `{target_code}`; kein Übersetzungspaket nötig.",
                        "Note: source and target language are both `{target_code}`; no translation package needed."
                    ));
                } else {
                    if pairs.len() == 2 {
                        notes.push(tr!(
                            "Hinweis: {default_source_lang} → {target_code} nutzt zwei Sprachpakete über Englisch ({} + {}).",
                            "Note: {default_source_lang} → {target_code} chains two packages via English ({} + {}).",
                            pairs[0],
                            pairs[1]
                        ));
                    }
                    for pair in pairs {
                        packages.push(Package::Translation(pair));
                    }
                    needs_runtime = true;
                }
            }
        }
    }

    if needs_runtime && resolve_runtime_lib(models_root).is_none() {
        packages.insert(0, Package::Runtime);
    }

    packages.sort();
    packages.dedup();
    Ok((packages, notes))
}

fn download_command(models_root: &Path, args: &[&str]) -> Result<(), String> {
    let mut assume_yes = false;
    let mut targets = Vec::new();
    for &arg in args {
        if arg == "--yes" || arg == "-y" {
            assume_yes = true;
        } else {
            targets.push(arg);
        }
    }
    if targets.is_empty() {
        return Err(tr!(
            "Gib mindestens ein Modell an, z. B. `opendictate model download speech` oder `opendictate model download de-en`.",
            "Specify at least one model, e.g. `opendictate model download speech` or `opendictate model download de-en`."
        ));
    }
    let source_lang = paths::settings_path()
        .ok()
        .and_then(|p| settings::Settings::load(&p).ok())
        .and_then(|s| s.language)
        .unwrap_or_else(|| "de".to_string());

    let (packages, notes) = resolve_requested_packages(models_root, &targets, &source_lang)?;
    for note in notes {
        println!("{note}");
    }
    let missing: Vec<Package> = packages
        .into_iter()
        .filter(|pkg| !pkg.is_verified(models_root))
        .collect();
    if missing.is_empty() {
        println!(
            "{}",
            t(
                "Alle gewählten Modelle sind bereits vollständig geladen.",
                "All selected models are already installed."
            )
        );
        return Ok(());
    }

    let mut total_bytes = 0u64;
    println!(
        "{}",
        t("Folgende Pakete werden geladen:", "Packages to download:")
    );
    for pkg in &missing {
        let bytes = pkg.bytes()?;
        total_bytes += bytes;
        println!("  - {}: {}", pkg.label(), format_mib(bytes));
    }
    println!(
        "{}",
        tr!(
            "Gesamtgröße: {} (SHA-256 wird vor der Aktivierung geprüft).",
            "Total download size: {} (SHA-256 verified before activation).",
            format_mib(total_bytes)
        )
    );

    if !assume_yes {
        if !io::stdin().is_terminal() || !io::stdout().is_terminal() {
            return Err(tr!(
                "Bestätigung benötigt ein Terminal (oder übergib `--yes`).",
                "Confirmation requires a terminal (or pass `--yes`)."
            ));
        }
        if !confirm_download()? {
            println!("{}", t("Download abgebrochen.", "Download cancelled."));
            return Ok(());
        }
    }

    install_packages(models_root, &missing, None)
}

fn confirm_download() -> Result<bool, String> {
    print!(
        "{}",
        t("Jetzt herunterladen? [J/n]: ", "Download now? [Y/n]: ")
    );
    let _ = io::stdout().flush();
    let mut line = String::new();
    io::stdin()
        .lock()
        .read_line(&mut line)
        .map_err(|_| tr!("Eingabe fehlgeschlagen.", "Could not read input."))?;
    let trimmed = line.trim().to_ascii_lowercase();
    Ok(matches!(trimmed.as_str(), "" | "j" | "ja" | "y" | "yes"))
}

/// Installs the given packages with SHA-256 verification. `url_prefix_override`
/// is used only by offline tests to route requests to a loopback stub.
pub fn install_packages(
    models_root: &Path,
    packages: &[Package],
    url_prefix_override: Option<&str>,
) -> Result<(), String> {
    for pkg in packages {
        match pkg {
            Package::Runtime => install_runtime(models_root, url_prefix_override)?,
            Package::Speech => install_speech(models_root, url_prefix_override)?,
            Package::TinyAsr => install_tinyasr(models_root, url_prefix_override)?,
            Package::Translation(pair) => install_pair(models_root, pair, url_prefix_override)?,
        }
    }
    println!(
        "{}",
        t("Modelle geprüft und bereit.", "Models verified and ready.")
    );
    Ok(())
}

fn rewrite_url(url: &str, override_base: Option<&str>) -> String {
    let Some(base) = override_base else {
        return url.to_string();
    };
    if let Some(idx) = url.find("://") {
        let rest = &url[idx + 3..];
        if let Some(slash) = rest.find('/') {
            return format!("{}{}", base.trim_end_matches('/'), &rest[slash..]);
        }
    }
    url.to_string()
}

fn install_runtime(models_root: &Path, override_base: Option<&str>) -> Result<(), String> {
    let archive = runtime_archive().ok_or_else(|| {
        tr!(
            "Für diese Prozessorarchitektur ist kein fertiges ONNX-Runtime-Paket hinterlegt.",
            "No prebuilt ONNX Runtime archive is configured for this CPU architecture."
        )
    })?;
    let dest = managed_runtime_path(models_root);
    let parent = dest.parent().ok_or_else(|| {
        tr!(
            "Ungültiges Zielverzeichnis.",
            "Invalid destination directory."
        )
    })?;
    ensure_private_dir(parent)?;
    let wheel_tmp = parent.join(format!(".ort-{}.whl.part", std::process::id()));
    let so_tmp = parent.join(format!(".ort-{}.so.part", std::process::id()));
    let url = rewrite_url(&archive.url, override_base);

    let res = (|| {
        download_verified_file(
            &url,
            &wheel_tmp,
            archive.bytes,
            &archive.sha256,
            "ONNX Runtime",
            override_base.is_some(),
        )?;
        let wheel_bytes = fs::read(&wheel_tmp).map_err(|_| {
            tr!(
                "Heruntergeladenes Archiv konnte nicht gelesen werden.",
                "Downloaded archive could not be read."
            )
        })?;
        let _ = fs::remove_file(&wheel_tmp);
        let so_bytes = extract_zip_member(&wheel_bytes, &archive.zip_member)?;
        write_atomic_file(&so_tmp, &dest, &so_bytes, 0o700)
    })();
    let _ = fs::remove_file(&wheel_tmp);
    let _ = fs::remove_file(&so_tmp);
    res
}

fn install_speech(models_root: &Path, override_base: Option<&str>) -> Result<(), String> {
    let dir = speech_dir(models_root);
    ensure_private_dir(&dir)?;
    for (filename, spec) in &manifest().speech.files {
        let dest = dir.join(filename);
        if has_exact_file(&dest, spec.bytes) && file_matches_sha256(&dest, &spec.sha256) {
            continue;
        }
        let url = rewrite_url(
            &format!("{}/{filename}", manifest().speech.base_url),
            override_base,
        );
        let part = dir.join(format!(".{filename}.{}.part", std::process::id()));
        let label = format!("Parakeet/{filename}");
        let res = download_verified_file(
            &url,
            &part,
            spec.bytes,
            &spec.sha256,
            &label,
            override_base.is_some(),
        )
        .and_then(|()| {
            fs::rename(&part, &dest).map_err(|_| {
                tr!(
                    "Modelldatei konnte nicht gespeichert werden.",
                    "Model file could not be saved."
                )
            })
        });
        let _ = fs::remove_file(&part);
        res?;
    }
    Ok(())
}

fn install_tinyasr(models_root: &Path, override_base: Option<&str>) -> Result<(), String> {
    let dir = tinyasr_dir(models_root);
    ensure_private_dir(&dir)?;
    for (filename, spec) in &manifest().tinyasr.files {
        let dest = dir.join(filename);
        if has_exact_file(&dest, spec.bytes) && file_matches_sha256(&dest, &spec.sha256) {
            continue;
        }
        let url = rewrite_url(
            &format!("{}/{filename}", manifest().tinyasr.base_url),
            override_base,
        );
        let part = dir.join(format!(".{filename}.{}.part", std::process::id()));
        let label = format!("TinyASR/{filename}");
        let res = download_verified_file(
            &url,
            &part,
            spec.bytes,
            &spec.sha256,
            &label,
            override_base.is_some(),
        )
        .and_then(|()| {
            fs::rename(&part, &dest).map_err(|_| {
                tr!(
                    "Modelldatei konnte nicht gespeichert werden.",
                    "Model file could not be saved."
                )
            })
        });
        let _ = fs::remove_file(&part);
        res?;
    }
    Ok(())
}

pub fn import_tinyasr_command(models_root: &Path, source_dir: &Path) -> Result<(), String> {
    let (src_asr, src_vad) = resolve_tinyasr_files_in_dir(source_dir).ok_or_else(|| {
        tr!(
            "Keine gültigen TinyASR-Modelldateien (`.tzf[.gz]` + `silero_vad.onnx[.gz]`) in {} gefunden.",
            "No valid TinyASR model files (`.tzf[.gz]` + `silero_vad.onnx[.gz]`) found in {}.",
            source_dir.display()
        )
    })?;
    crate::local_daemon::stop_if_running();
    let dir = tinyasr_dir(models_root);
    ensure_private_dir(&dir)?;
    for src in [&src_asr, &src_vad] {
        let name = src
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| tr!("Ungültiger Dateiname.", "Invalid filename."))?;
        let bytes = fs::read(src).map_err(|_| {
            tr!(
                "Modelldatei konnte nicht gelesen werden: {}",
                "Model file could not be read: {}",
                src.display()
            )
        })?;
        let tmp = dir.join(format!(".{name}.{}.part", std::process::id()));
        let dest = dir.join(name);
        let res = write_atomic_file(&tmp, &dest, &bytes, 0o600);
        let _ = fs::remove_file(&tmp);
        res?;
    }
    // Verify the imported bundle actually loads in TinyAsrEngine before declaring success.
    crate::tinyasr_engine::TinyAsrEngine::load(&dir)?;
    println!(
        "{}",
        tr!(
            "TinyASR-Modell lokal importiert und geprüft: {}",
            "TinyASR model imported locally and verified: {}",
            dir.display()
        )
    );
    Ok(())
}

fn install_pair(models_root: &Path, pair: &str, override_base: Option<&str>) -> Result<(), String> {
    let files = manifest().translation.pairs.get(pair).ok_or_else(|| {
        tr!(
            "Unbekanntes Übersetzungspaket: {pair}.",
            "Unknown translation package: {pair}."
        )
    })?;
    let dir = pair_dir(models_root, pair);
    ensure_private_dir(&dir)?;
    for (filename, spec) in files {
        let dest = dir.join(filename);
        if has_exact_file(&dest, spec.bytes) && file_matches_sha256(&dest, &spec.sha256) {
            continue;
        }
        let url = rewrite_url(
            &format!("{}/{pair}/{filename}", manifest().translation.base_url),
            override_base,
        );
        let part = dir.join(format!(".{filename}.{}.part", std::process::id()));
        let label = format!("{pair}/{filename}");
        let res = download_verified_file(
            &url,
            &part,
            spec.bytes,
            &spec.sha256,
            &label,
            override_base.is_some(),
        )
        .and_then(|()| {
            fs::rename(&part, &dest).map_err(|_| {
                tr!(
                    "Modelldatei konnte nicht gespeichert werden.",
                    "Model file could not be saved."
                )
            })
        });
        let _ = fs::remove_file(&part);
        res?;
    }
    Ok(())
}

fn ensure_private_dir(dir: &Path) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|_| {
        tr!(
            "Modellverzeichnis konnte nicht angelegt werden.",
            "Model directory could not be created."
        )
    })?;
    let meta = fs::symlink_metadata(dir).map_err(|_| {
        tr!(
            "Modellverzeichnis konnte nicht geprüft werden.",
            "Model directory could not be checked."
        )
    })?;
    if !meta.file_type().is_dir() || meta.file_type().is_symlink() {
        return Err(tr!(
            "Modellverzeichnis darf kein symbolischer Link sein.",
            "Model directory must not be a symbolic link."
        ));
    }
    fs::set_permissions(dir, fs::Permissions::from_mode(0o700)).map_err(|_| {
        tr!(
            "Rechte des Modellverzeichnisses konnten nicht gesetzt werden.",
            "Model directory permissions could not be set."
        )
    })
}

fn write_atomic_file(tmp: &Path, dest: &Path, bytes: &[u8], mode: u32) -> Result<(), String> {
    let mut file = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(mode)
        .custom_flags(libc::O_NOFOLLOW)
        .open(tmp)
        .map_err(|_| {
            tr!(
                "Temporäre Modelldatei konnte nicht angelegt werden.",
                "Temporary model file could not be created."
            )
        })?;
    file.set_permissions(fs::Permissions::from_mode(mode))
        .and_then(|()| file.write_all(bytes))
        .and_then(|()| file.sync_all())
        .map_err(|_| {
            tr!(
                "Modelldatei konnte nicht geschrieben werden.",
                "Model file could not be written."
            )
        })?;
    drop(file);
    fs::rename(tmp, dest).map_err(|_| {
        tr!(
            "Modelldatei konnte nicht aktiviert werden.",
            "Model file could not be activated."
        )
    })
}

fn is_allowed_download_url(url: &str, allow_loopback_http: bool) -> bool {
    if url.starts_with("https://") {
        return true;
    }
    allow_loopback_http
        && (url.starts_with("http://127.0.0.1:") || url.starts_with("http://[::1]:"))
}

fn open_https_follow(url: &str, allow_loopback_http: bool) -> Result<ureq::Response, String> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(60))
        .redirects(0)
        .build();
    let mut current = url.to_string();
    for _ in 0..=5 {
        if !is_allowed_download_url(&current, allow_loopback_http) {
            return Err(tr!(
                "Unsichere Download-Adresse abgelehnt (nur HTTPS erlaubt).",
                "Insecure download address rejected (HTTPS required)."
            ));
        }
        match agent.get(&current).call() {
            Ok(resp) if matches!(resp.status(), 301 | 302 | 303 | 307 | 308) => {
                let loc = resp.header("Location").ok_or_else(|| {
                    tr!(
                        "Weiterleitung ohne Zieladresse beim Modell-Download.",
                        "Redirect without Location header during model download."
                    )
                })?;
                current = if loc.starts_with("https://") || loc.starts_with("http://") {
                    loc.to_string()
                } else if loc.starts_with('/') {
                    let origin_end = current
                        .find("://")
                        .and_then(|i| current[i + 3..].find('/').map(|s| i + 3 + s))
                        .unwrap_or(current.len());
                    format!("{}{loc}", &current[..origin_end])
                } else {
                    return Err(tr!(
                        "Ungültige Weiterleitung beim Modell-Download.",
                        "Invalid redirect during model download."
                    ));
                };
            }
            Ok(resp) => return Ok(resp),
            Err(ureq::Error::Status(code, _)) => {
                return Err(tr!(
                    "Modell-Download fehlgeschlagen (HTTP {code}).",
                    "Model download failed (HTTP {code})."
                ));
            }
            Err(ureq::Error::Transport(_)) => {
                return Err(tr!(
                    "Netzwerkfehler beim Modell-Download.",
                    "Network error during model download."
                ));
            }
        }
    }
    Err(tr!(
        "Zu viele Weiterleitungen beim Modell-Download.",
        "Too many redirects during model download."
    ))
}

fn download_verified_file(
    url: &str,
    part_path: &Path,
    expected_bytes: u64,
    expected_sha256: &str,
    label: &str,
    allow_loopback_http: bool,
) -> Result<(), String> {
    let tty = io::stdout().is_terminal();
    println!(
        "{}",
        tr!(
            "Lade {label} ({}) …",
            "Downloading {label} ({}) …",
            format_mib(expected_bytes)
        )
    );
    let response = open_https_follow(url, allow_loopback_http)?;
    let mut reader = response
        .into_reader()
        .take(expected_bytes.saturating_add(1));
    let mut file = OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(part_path)
        .map_err(|_| {
            tr!(
                "Temporäre Datei für {label} konnte nicht geöffnet werden.",
                "Temporary file for {label} could not be opened."
            )
        })?;
    let _ = file.set_permissions(fs::Permissions::from_mode(0o600));

    let mut hasher = Sha256::new();
    let mut written = 0u64;
    let mut last_report = 0u64;
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        let n = reader.read(&mut buf).map_err(|_| {
            tr!(
                "Verbindung beim Laden von {label} unterbrochen.",
                "Connection interrupted while downloading {label}."
            )
        })?;
        if n == 0 {
            break;
        }
        written += n as u64;
        if written > expected_bytes {
            return Err(tr!(
                "Größenprüfung für {label} fehlgeschlagen (Datei größer als erwartet).",
                "Size check for {label} failed (file larger than expected)."
            ));
        }
        hasher.update(&buf[..n]);
        file.write_all(&buf[..n]).map_err(|_| {
            tr!(
                "Schreibfehler beim Speichern von {label}.",
                "Write error while saving {label}."
            )
        })?;
        if tty && expected_bytes >= 5 * 1024 * 1024 && written - last_report >= 8 * 1024 * 1024 {
            last_report = written;
            let pct = (written * 100) / expected_bytes.max(1);
            eprint!(
                "\r  {label}: {} / {} ({pct}%)",
                format_mib(written),
                format_mib(expected_bytes)
            );
            let _ = io::stderr().flush();
        }
    }
    if tty && last_report > 0 {
        eprintln!();
    }
    if written != expected_bytes {
        return Err(tr!(
            "Größenprüfung für {label} fehlgeschlagen ({written} statt {expected_bytes} Bytes).",
            "Size check for {label} failed ({written} instead of {expected_bytes} bytes)."
        ));
    }
    let actual_sha = hex::encode(hasher.finalize());
    if !actual_sha.eq_ignore_ascii_case(expected_sha256) {
        return Err(tr!(
            "SHA-256-Prüfsumme für {label} stimmt nicht überein! Datei wurde verworfen.",
            "SHA-256 checksum mismatch for {label}! File was discarded."
        ));
    }
    file.sync_all().map_err(|_| {
        tr!(
            "Schreibpuffer für {label} konnte nicht geleert werden.",
            "Could not flush {label} to disk."
        )
    })
}

pub fn file_matches_sha256(path: &Path, expected_sha256: &str) -> bool {
    let Ok(mut f) = File::open(path) else {
        return false;
    };
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let Ok(n) = f.read(&mut buf) else {
            return false;
        };
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    hex::encode(hasher.finalize()).eq_ignore_ascii_case(expected_sha256)
}

fn remove_command(models_root: &Path, target: &str) -> Result<(), String> {
    crate::local_daemon::stop_if_running();
    match target {
        "all" => {
            for sub in ["speech", "tinyasr", "translation", "runtime"] {
                let path = models_root.join(sub);
                if path.exists() {
                    fs::remove_dir_all(&path).map_err(|_| {
                        tr!(
                            "{sub} konnte nicht gelöscht werden.",
                            "{sub} could not be removed."
                        )
                    })?;
                }
            }
            println!(
                "{}",
                t(
                    "Alle lokalen Modelle wurden gelöscht.",
                    "All local models have been removed."
                )
            );
            Ok(())
        }
        "tinyasr" | "tinyasr-dach-v2" | "dach-fast" => {
            let dir = tinyasr_dir(models_root);
            if dir.exists() {
                fs::remove_dir_all(&dir).map_err(|_| {
                    tr!(
                        "TinyASR-Modell konnte nicht gelöscht werden.",
                        "TinyASR model could not be removed."
                    )
                })?;
            }
            println!(
                "{}",
                t(
                    "Kompaktes Sprachmodell (TinyASR) gelöscht.",
                    "Compact speech model (TinyASR) removed."
                )
            );
            Ok(())
        }
        "speech" | "parakeet" => {
            let dir = speech_dir(models_root);
            if dir.exists() {
                fs::remove_dir_all(&dir).map_err(|_| {
                    tr!(
                        "Sprachmodell konnte nicht gelöscht werden.",
                        "Speech model could not be removed."
                    )
                })?;
            }
            println!(
                "{}",
                t("Sprachmodell gelöscht.", "Speech model removed.")
            );
            Ok(())
        }
        "runtime" => {
            let dir = models_root.join("runtime");
            if dir.exists() {
                fs::remove_dir_all(&dir).map_err(|_| {
                    tr!(
                        "Laufzeit konnte nicht gelöscht werden.",
                        "Runtime could not be removed."
                    )
                })?;
            }
            println!(
                "{}",
                t("Lokale Laufzeit gelöscht.", "Local runtime removed.")
            );
            Ok(())
        }
        pair if manifest().translation.pairs.contains_key(pair) => {
            let dir = pair_dir(models_root, pair);
            if dir.exists() {
                fs::remove_dir_all(&dir).map_err(|_| {
                    tr!(
                        "Übersetzungspaket {pair} konnte nicht gelöscht werden.",
                        "Translation package {pair} could not be removed."
                    )
                })?;
            }
            println!(
                "{}",
                tr!(
                    "Übersetzungspaket {pair} gelöscht.",
                    "Translation package {pair} removed."
                )
            );
            Ok(())
        }
        other => Err(tr!(
            "Unbekanntes Ziel `{other}`. Möglich: `tinyasr`, `speech`, `runtime`, ein Sprachpaar wie `de-en` oder `all`.",
            "Unknown target `{other}`. Possible: `tinyasr`, `speech`, `runtime`, a pair such as `de-en`, or `all`."
        )),
    }
}

/// Extracts one named member from a standard ZIP archive (such as a Python
/// `.whl` package), verifying both CRC-32 and uncompressed length.
pub fn extract_zip_member(archive: &[u8], member_name: &str) -> Result<Vec<u8>, String> {
    if archive.len() < 22 {
        return Err("Archive too small to be a ZIP file.".to_string());
    }
    let min_eocd = archive.len().saturating_sub(65_557);
    let mut eocd_pos = None;
    for pos in (min_eocd..=archive.len() - 22).rev() {
        if archive[pos..pos + 4] == [0x50, 0x4b, 0x05, 0x06] {
            eocd_pos = Some(pos);
            break;
        }
    }
    let eocd = eocd_pos.ok_or_else(|| "ZIP end-of-central-directory not found.".to_string())?;
    let total_entries = u16::from_le_bytes([archive[eocd + 10], archive[eocd + 11]]) as usize;
    let cd_offset = u32::from_le_bytes([
        archive[eocd + 16],
        archive[eocd + 17],
        archive[eocd + 18],
        archive[eocd + 19],
    ]) as usize;

    let mut cursor = cd_offset;
    for _ in 0..total_entries {
        if cursor + 46 > archive.len() || archive[cursor..cursor + 4] != [0x50, 0x4b, 0x01, 0x02] {
            return Err("Corrupt ZIP central directory.".to_string());
        }
        let method = u16::from_le_bytes([archive[cursor + 10], archive[cursor + 11]]);
        let expected_crc = u32::from_le_bytes([
            archive[cursor + 16],
            archive[cursor + 17],
            archive[cursor + 18],
            archive[cursor + 19],
        ]);
        let comp_size = u32::from_le_bytes([
            archive[cursor + 20],
            archive[cursor + 21],
            archive[cursor + 22],
            archive[cursor + 23],
        ]) as usize;
        let uncomp_size = u32::from_le_bytes([
            archive[cursor + 24],
            archive[cursor + 25],
            archive[cursor + 26],
            archive[cursor + 27],
        ]) as usize;
        let name_len = u16::from_le_bytes([archive[cursor + 28], archive[cursor + 29]]) as usize;
        let extra_len = u16::from_le_bytes([archive[cursor + 30], archive[cursor + 31]]) as usize;
        let comment_len = u16::from_le_bytes([archive[cursor + 32], archive[cursor + 33]]) as usize;
        let lfh_offset = u32::from_le_bytes([
            archive[cursor + 42],
            archive[cursor + 43],
            archive[cursor + 44],
            archive[cursor + 45],
        ]) as usize;

        let name_end = cursor + 46 + name_len;
        if name_end > archive.len() {
            return Err("Truncated ZIP entry name.".to_string());
        }
        let name = std::str::from_utf8(&archive[cursor + 46..name_end]).unwrap_or("");
        cursor = name_end + extra_len + comment_len;

        if name != member_name {
            continue;
        }
        if lfh_offset + 30 > archive.len()
            || archive[lfh_offset..lfh_offset + 4] != [0x50, 0x4b, 0x03, 0x04]
        {
            return Err("Corrupt ZIP local file header.".to_string());
        }
        let lfh_name_len =
            u16::from_le_bytes([archive[lfh_offset + 26], archive[lfh_offset + 27]]) as usize;
        let lfh_extra_len =
            u16::from_le_bytes([archive[lfh_offset + 28], archive[lfh_offset + 29]]) as usize;
        let data_start = lfh_offset + 30 + lfh_name_len + lfh_extra_len;
        let data_end = data_start.saturating_add(comp_size);
        if data_end > archive.len() {
            return Err("Truncated ZIP compressed payload.".to_string());
        }
        if &archive[lfh_offset + 30..lfh_offset + 30 + lfh_name_len] != member_name.as_bytes() {
            return Err("ZIP local header filename mismatch.".to_string());
        }
        let payload = &archive[data_start..data_end];
        let out = match method {
            0 => payload.to_vec(),
            8 => {
                let mut decoder =
                    DeflateDecoder::new(payload).take(uncomp_size.saturating_add(1) as u64);
                let mut buf = Vec::with_capacity(uncomp_size);
                decoder
                    .read_to_end(&mut buf)
                    .map_err(|_| "ZIP DEFLATE decompression failed.".to_string())?;
                buf
            }
            other => return Err(format!("Unsupported ZIP compression method {other}.")),
        };
        if out.len() != uncomp_size {
            return Err("ZIP uncompressed length mismatch.".to_string());
        }
        let mut crc = Crc::new();
        crc.update(&out);
        if crc.sum() != expected_crc {
            return Err("ZIP CRC-32 mismatch.".to_string());
        }
        return Ok(out);
    }
    Err(format!("ZIP archive does not contain `{member_name}`."))
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::DeflateEncoder;
    use flate2::Compression;

    fn build_single_file_zip(name: &str, content: &[u8]) -> Vec<u8> {
        let mut enc = DeflateEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(content).unwrap();
        let compressed = enc.finish().unwrap();
        let mut crc = Crc::new();
        crc.update(content);
        let crc_val = crc.sum();

        let mut zip = Vec::new();
        // Local file header
        zip.extend_from_slice(&[0x50, 0x4b, 0x03, 0x04]);
        zip.extend_from_slice(&20u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&8u16.to_le_bytes());
        zip.extend_from_slice(&0u32.to_le_bytes());
        zip.extend_from_slice(&crc_val.to_le_bytes());
        zip.extend_from_slice(&(compressed.len() as u32).to_le_bytes());
        zip.extend_from_slice(&(content.len() as u32).to_le_bytes());
        zip.extend_from_slice(&(name.len() as u16).to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(name.as_bytes());
        zip.extend_from_slice(&compressed);

        let cd_offset = zip.len() as u32;
        // Central directory header
        zip.extend_from_slice(&[0x50, 0x4b, 0x01, 0x02]);
        zip.extend_from_slice(&20u16.to_le_bytes());
        zip.extend_from_slice(&20u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&8u16.to_le_bytes());
        zip.extend_from_slice(&0u32.to_le_bytes());
        zip.extend_from_slice(&crc_val.to_le_bytes());
        zip.extend_from_slice(&(compressed.len() as u32).to_le_bytes());
        zip.extend_from_slice(&(content.len() as u32).to_le_bytes());
        zip.extend_from_slice(&(name.len() as u16).to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&0u32.to_le_bytes());
        zip.extend_from_slice(&0u32.to_le_bytes());
        zip.extend_from_slice(name.as_bytes());
        let cd_size = (zip.len() as u32) - cd_offset;

        // EOCD
        zip.extend_from_slice(&[0x50, 0x4b, 0x05, 0x06]);
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip.extend_from_slice(&1u16.to_le_bytes());
        zip.extend_from_slice(&1u16.to_le_bytes());
        zip.extend_from_slice(&cd_size.to_le_bytes());
        zip.extend_from_slice(&cd_offset.to_le_bytes());
        zip.extend_from_slice(&0u16.to_le_bytes());
        zip
    }

    #[test]
    fn manifest_covers_all_thirteen_target_languages() {
        for target in [
            "en", "de", "fr", "es", "it", "pt", "nl", "pl", "tr", "uk", "ja", "zh", "ko",
        ] {
            let from_de = plan_translation_pairs("de", target).unwrap();
            if target == "de" {
                assert!(from_de.is_empty());
            } else if target == "en" {
                assert_eq!(from_de, vec!["de-en"]);
            } else {
                assert_eq!(from_de, vec!["de-en".to_string(), format!("en-{target}")]);
            }
        }
        assert_eq!(
            plan_translation_pairs("en-US", "de").unwrap(),
            vec!["en-de"]
        );
        assert!(plan_translation_pairs("de", "xx").is_err());
    }

    #[test]
    fn tinyasr_manifest_entry_is_self_contained_without_onnx_runtime() {
        let empty_dir = crate::test_support::unique_temp_dir("tinyasr-no-ort");
        let (pkgs, notes) = resolve_requested_packages(&empty_dir, &["tinyasr"], "de").unwrap();
        assert!(notes.is_empty());
        assert_eq!(pkgs, vec![Package::TinyAsr]);
        assert!(tinyasr_total_bytes() > 30 * 1024 * 1024);
        assert_eq!(manifest().tinyasr.license, "Apache-2.0");
        let _ = fs::remove_dir_all(&empty_dir);
    }

    #[test]
    fn zip_extractor_verifies_crc_and_member_name() {
        let original = b"fake shared library payload 1234567890".repeat(40);
        let mut archive =
            build_single_file_zip("onnxruntime/capi/libonnxruntime.so.1.32.0", &original);
        let extracted =
            extract_zip_member(&archive, "onnxruntime/capi/libonnxruntime.so.1.32.0").unwrap();
        assert_eq!(extracted, original);
        assert!(extract_zip_member(&archive, "other.so").is_err());

        let mut header_corrupt = archive.clone();
        header_corrupt[55] ^= 0xff;
        assert!(
            extract_zip_member(&header_corrupt, "onnxruntime/capi/libonnxruntime.so.1.32.0")
                .is_err()
        );

        // Flipping one compressed payload byte must fail CRC or inflate check.
        archive[76] ^= 0xff;
        assert!(extract_zip_member(&archive, "onnxruntime/capi/libonnxruntime.so.1.32.0").is_err());
    }

    #[test]
    fn sha256_mismatch_discards_temporary_file_and_http_downgrade_is_refused() {
        let dir = crate::test_support::unique_temp_dir("model-dl");
        let part = dir.join("test.part");

        // Plain non-loopback HTTP is always rejected before connecting.
        assert!(download_verified_file(
            "http://example.com/model.onnx",
            &part,
            4,
            "0000000000000000000000000000000000000000000000000000000000000000",
            "test",
            false,
        )
        .is_err());
        assert!(!part.exists());

        // Loopback stub serving wrong bytes fails SHA-256 and leaves no activated file.
        let body = "wrong";
        let (endpoint, handle) = crate::test_http::serve("200 OK", body);
        let err = download_verified_file(
            &endpoint,
            &part,
            body.len() as u64,
            "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff",
            "probe",
            true,
        )
        .unwrap_err();
        let _ = handle.join();
        assert!(err.contains("SHA-256"));
        let _ = fs::remove_dir_all(&dir);
    }
}

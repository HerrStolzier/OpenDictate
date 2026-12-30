//! Real CLI output with private settings, command stubs and loopback HTTP.
use std::fs;
use std::io::{Read, Write};
use std::os::fd::FromRawFd;
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::process::Command;
use std::time::{Duration, Instant};

struct Fixture(PathBuf);

impl Fixture {
    fn new() -> Self {
        let mut random = [0u8; 16];
        fs::File::open("/dev/urandom")
            .unwrap()
            .read_exact(&mut random)
            .unwrap();
        let root =
            std::env::temp_dir().join(format!("opendictate-settings-cli-{}", hex::encode(random)));
        fs::create_dir(&root).unwrap();
        Self(root)
    }

    fn command(&self, locale: &str) -> Command {
        let mut command = Command::new(env!("CARGO_BIN_EXE_opendictate"));
        command
            .env("XDG_CONFIG_HOME", &self.0)
            .env("XDG_DATA_HOME", self.0.join("data"))
            .env("XDG_STATE_HOME", self.0.join("state"))
            .env("XDG_RUNTIME_DIR", self.0.join("run"))
            .env("LC_ALL", locale)
            .env_remove("OPENAI_BASE_URL");
        command
    }

    fn run(&self, args: &[&str], locale: &str, endpoint: Option<&str>) -> String {
        let mut command = self.command(locale);
        command.args(args);
        if let Some(endpoint) = endpoint {
            command.env("OPENAI_BASE_URL", endpoint);
        }
        let output = command.output().unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        String::from_utf8(output.stdout).unwrap()
    }

    fn stub(&self, name: &str, body: &str) {
        let bin = self.0.join("bin");
        fs::create_dir_all(&bin).unwrap();
        let path = bin.join(name);
        fs::write(&path, format!("#!/bin/sh\n{body}\n")).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    }

    fn setup(&self, answers: &str) -> String {
        let (mut master, mut slave) = (-1, -1);
        assert_eq!(
            unsafe {
                libc::openpty(
                    &mut master,
                    &mut slave,
                    std::ptr::null_mut(),
                    std::ptr::null(),
                    std::ptr::null(),
                )
            },
            0
        );
        let mut master = unsafe { fs::File::from_raw_fd(master) };
        let slave = unsafe { fs::File::from_raw_fd(slave) };
        let mut command = self.command("C");
        command
            .arg("setup")
            .env("PATH", self.0.join("bin"))
            .stdin(slave.try_clone().unwrap())
            .stdout(slave.try_clone().unwrap())
            .stderr(slave);
        let mut child = command.spawn().unwrap();
        drop(command);
        master.write_all(answers.as_bytes()).unwrap();
        let reader = std::thread::spawn(move || {
            let mut output = Vec::new();
            // A Linux PTY ends with EIO after the slave closes.
            let _ = master.take(1024 * 1024).read_to_end(&mut output);
            String::from_utf8_lossy(&output).into_owned()
        });
        let deadline = Instant::now() + Duration::from_secs(15);
        let status = loop {
            if let Some(status) = child.try_wait().unwrap() {
                break status;
            }
            if Instant::now() >= deadline {
                child.kill().unwrap();
                break child.wait().unwrap();
            }
            std::thread::sleep(Duration::from_millis(10));
        };
        let output = reader.join().unwrap();
        assert!(status.success(), "{output}");
        output
    }
}

impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[test]
fn saved_address_output_tracks_the_actual_service_in_both_languages() {
    let fixture = Fixture::new();
    fixture.run(
        &["settings", "server", "https://custom.invalid/v1"],
        "C",
        None,
    );
    fixture.run(&["settings", "service", "openai"], "C", None);
    let args = ["settings", "server", "https://changed.invalid/v1"];
    for (locale, active, inactive, key_notice) in [
        (
            "C",
            "Service: OpenAI",
            "The stored address is not active.",
            "Your stored API key is sent to this server.",
        ),
        (
            "de_DE.UTF-8",
            "Dienst: OpenAI",
            "Die gespeicherte Adresse ist nicht aktiv.",
            "Dein gespeicherter API-Schlüssel wird an diesen Server gesendet.",
        ),
    ] {
        let output = fixture.run(&args, locale, None);
        assert!(output.contains(active) && output.contains(inactive));
        assert!(output.contains("opendictate settings service custom"));
        assert!(!output.contains(key_notice));
    }
    let output = fixture.run(&args, "C", Some("http://127.0.0.1:9090/v1"));
    assert!(output.contains("Service: Custom server") && output.contains("OPENAI_BASE_URL"));
    assert!(output.contains("The stored address is not active."));
    assert!(!output.contains("Your stored API key is sent to this server."));

    fixture.run(&["settings", "service", "custom"], "C", None);
    let output = fixture.run(&args, "C", None);
    assert!(output.contains("Service: Custom server"));
    assert!(output.contains("Your stored API key is sent to this server."));
    assert!(!output.contains("The stored address is not active."));
}

#[test]
fn setup_reports_manual_work_and_persists_only_installed_bindings() {
    let hold = r#"[{"modmask":64,"key":"D","arg":"opendictate start"},{"modmask":64,"key":"D","release":true,"arg":"opendictate stop"}]"#;
    let mixed = r#"[{"modmask":64,"key":"D","arg":"opendictate toggle"},{"modmask":64,"key":"D","arg":"opendictate start"},{"modmask":64,"key":"D","release":true,"arg":"opendictate stop"}]"#;
    for (binds, answer, config_style, confirmed) in [
        ("[]", "2", "missing", false),
        ("[]", "3", "missing", false),
        (
            r#"[{"modmask":64,"key":"D","arg":"opendictate toggle"}]"#,
            "1",
            "missing",
            false,
        ),
        (
            r#"[{"modmask":64,"key":"D","arg":"opendictate toggle"}]"#,
            "1",
            "lua",
            false,
        ),
        (
            r#"[{"modmask":64,"key":"D","arg":"opendictate toggle"}]"#,
            "1",
            "classic",
            true,
        ),
        (hold, "1", "lua", true),
        (mixed, "1", "lua", false),
    ] {
        let fixture = Fixture::new();
        let automatic = config_style == "classic";
        let original = if automatic {
            "bind = SUPER, D, exec, opendictate toggle\n"
        } else {
            "hl.bind(\"SUPER + D\", hl.dsp.exec_cmd(\"opendictate toggle\"))\n"
        };
        let config = fixture.0.join(if automatic {
            "hypr/bindings.conf"
        } else {
            "hypr/hyprland.lua"
        });
        if config_style != "missing" {
            fs::create_dir_all(config.parent().unwrap()).unwrap();
            fs::write(&config, original).unwrap();
        }
        fixture.stub("secret-tool", "printf 'fixture-present'");
        let installed = r#"[{"modmask":64,"key":"D","arg":"opendictate start"},{"modmask":64,"key":"D","release":true,"arg":"opendictate stop"}]"#;
        fixture.stub(
            "hyprctl",
            &format!("[ \"$1\" = binds ] || exit 1\nif [ -f '{config}' ] && /bin/grep -q 'opendictate start' '{config}'; then printf '%s' '{installed}'; else printf '%s' '{binds}'; fi", config=config.display()),
        );
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        listener.set_nonblocking(true).unwrap();
        let server = std::thread::spawn(move || {
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut stream = loop {
                match listener.accept() {
                    Ok((stream, _)) => break stream,
                    Err(error)
                        if error.kind() == std::io::ErrorKind::WouldBlock
                            && Instant::now() < deadline =>
                    {
                        std::thread::sleep(Duration::from_millis(10))
                    }
                    Err(error) => panic!("setup did not query fixture: {error}"),
                }
            };
            stream
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            stream
                .set_write_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            let mut request = Vec::new();
            let mut byte = [0u8; 1];
            while !request.ends_with(b"\r\n\r\n") && request.len() < 8192 {
                stream.read_exact(&mut byte).unwrap();
                request.push(byte[0]);
            }
            assert!(request.starts_with(b"GET /v1/models "));
            assert!(!String::from_utf8_lossy(&request).contains("Authorization"));
            stream
                .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
                .unwrap();
        });
        let output = fixture.setup(&format!(
            "2\nhttp://{address}/v1\nlarge-v3\n2\n{answer}\n\n"
        ));
        server.join().unwrap();
        let saved: serde_json::Value =
            serde_json::from_slice(&fs::read(fixture.0.join("opendictate/settings.json")).unwrap())
                .unwrap();
        assert_eq!(
            saved["shortcut_mode"],
            if confirmed { "hold" } else { "tap" }
        );
        if confirmed {
            assert!(output.contains("Done. Hold"));
            if automatic {
                assert!(!fs::read_to_string(&config)
                    .unwrap()
                    .contains("opendictate toggle"));
            } else {
                assert_eq!(fs::read_to_string(config).unwrap(), original);
            }
        } else {
            assert!(output.contains("opendictate start") && output.contains("opendictate stop"));
            assert!(output.contains("Manual setup pending. Stored recording mode: tap."));
            assert!(!output.contains("Done. Hold"));
            assert!(output.contains("Replace") && output.contains("OpenDictate binding"));
            if config_style == "missing" {
                assert!(!fixture.0.join("hypr").exists());
            } else {
                assert_eq!(fs::read_to_string(config).unwrap(), original);
            }
        }
    }
}

#[test]
fn local_setup_needs_no_api_key_and_model_status_works() {
    let fixture = Fixture::new();
    fixture.stub("secret-tool", "printf 'fixture-present'");
    fixture.stub("hyprctl", "[ \"$1\" = binds ] && printf '[]'");

    // Pick 1 (local on this computer), decline speech download ('n'), decline translation ('n'),
    // pick 1 (tap), pick 1 (super-d).
    let output = fixture.setup("1\nn\nn\n1\n1\n");
    assert!(output.contains("On this computer"), "{output}");
    assert!(
        output.contains("opendictate model download speech"),
        "{output}"
    );
    assert!(!output.contains("Paste the API key"), "{output}");

    let saved: serde_json::Value =
        serde_json::from_slice(&fs::read(fixture.0.join("opendictate/settings.json")).unwrap())
            .unwrap();
    assert_eq!(saved["service"], "local");

    let show_de = fixture.run(&["settings", "show"], "de_DE.UTF-8", None);
    assert!(
        show_de.contains("Dienst: Auf diesem Rechner")
            && show_de.contains("model=parakeet-tdt-0.6b-v3-int8")
            && show_de.contains("server=local"),
        "{show_de}"
    );

    let status_de = fixture.run(&["model", "status"], "de_DE.UTF-8", None);
    assert!(
        status_de.contains("CC-BY-4.0") && status_de.contains("MPL-2.0"),
        "{status_de}"
    );
}

#[test]
fn local_service_ignores_openai_base_url_in_report_and_settings() {
    let fixture = Fixture::new();
    fixture.run(&["settings", "service", "local"], "C", None);

    let report_bad_env = fixture.run(
        &["report", "--print"],
        "C",
        Some("http://192.168.1.5:11434/v1"),
    );
    assert!(
        report_bad_env.contains("custom_server%3Dno") && report_bad_env.contains("model%3Dlocal"),
        "{report_bad_env}"
    );
    fixture.run(
        &["settings", "model", "gpt-4o-mini-transcribe"],
        "C",
        Some("http://192.168.1.5:11434/v1"),
    );

    let report_loopback_env = fixture.run(
        &["report", "--print"],
        "C",
        Some("http://127.0.0.1:9090/v1"),
    );
    assert!(
        report_loopback_env.contains("custom_server%3Dno")
            && report_loopback_env.contains("model%3Dlocal"),
        "{report_loopback_env}"
    );

    fixture.run(
        &["settings", "server", "https://first.invalid/v1"],
        "C",
        None,
    );
    fixture.run(&["settings", "service", "local"], "C", None);
    let out = fixture.run(
        &["settings", "server", "http://127.0.0.1:9090/v1"],
        "C",
        Some("http://127.0.0.1:9090/v1"),
    );
    assert!(out.contains("Service: On this computer"), "{out}");
    assert!(out.contains("The stored address is not active."), "{out}");
}

#[test]
fn model_download_detects_corrupted_files_with_matching_byte_lengths() {
    let fixture = Fixture::new();
    let models = fixture.0.join("data/opendictate/models");
    let rt_dir = models.join("runtime");
    fs::create_dir_all(&rt_dir).unwrap();
    fs::write(rt_dir.join("libonnxruntime.so.1.32.0"), b"\x7fELFstub").unwrap();

    let pair_dir = models.join("translation/de-en");
    fs::create_dir_all(&pair_dir).unwrap();
    for (name, bytes) in [
        ("encoder_model.int8.onnx", 23_135_744_u64),
        ("decoder_model_merged.int8.onnx", 33_146_026),
        ("source.tsv", 942_592),
        ("vocab.json", 624_588),
        ("target_vocab.json", 624_604),
    ] {
        fs::File::create(pair_dir.join(name))
            .unwrap()
            .set_len(bytes)
            .unwrap();
    }

    let output = fixture
        .command("C")
        .args(["model", "download", "de-en"])
        .output()
        .unwrap();
    let stdout = String::from_utf8_lossy(&output.stdout);
    let stderr = String::from_utf8_lossy(&output.stderr);
    assert!(
        !output.status.success() && stderr.contains("Confirmation requires a terminal"),
        "corrupted de-en files were accepted as installed: status={:?} stdout={stdout:?} stderr={stderr:?}",
        output.status.code()
    );
}

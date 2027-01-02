#[cfg(test)]
mod cli_flow_tests;

mod clipboard;
mod i18n;
mod insert;
mod ipc;
mod keyring;
mod local_daemon;
mod local_engine;
mod model_store;
mod notify;
mod ort_ffi;
mod paths;
mod policy;
mod record;
mod recovery;
mod report;
mod server;
mod settings;
mod setup;
mod shortcut;
mod spoken_numbers;
mod state;
mod tinyasr_engine;
mod transcribe;
mod translate;
mod usage;
mod waybar;
mod window;

#[cfg(test)]
mod security_rules;
#[cfg(test)]
mod test_http;
#[cfg(test)]
mod test_support;

use std::fs::{self, File, OpenOptions};
use std::io::{self, IsTerminal, Read, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::io::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use ipc::Event;

const CLIPBOARD_SPIKE_DE: &str = "OpenDictate: Zwischenablage ok.";
const CLIPBOARD_SPIKE_EN: &str = "OpenDictate: clipboard ok.";
const USAGE_DE: &str = "\
opendictate — Diktieren für Hyprland (Beta)

Zum Start: `opendictate setup` lädt das lokale Sprachmodell und richtet dein
Tastenkürzel ein — ohne Konto und ohne API-Schlüssel.

Befehle:
  setup                  geführte Einrichtung: lokales Modell und Kürzel
  toggle                 Diktat starten oder beenden
  live                   interaktives Terminal-Diktat mit Live-Wortvorschau
  model status           geladene lokale Modelle und Größen anzeigen
  model download ZIEL    Modell laden (`tinyasr`, `speech` oder Sprachpaar wie `de-en`)
  model remove ZIEL      lokales Modell löschen (`tinyasr`, `speech`, Paar oder `all`)
  vocabulary add WORT    eigenes Wort oder Ersetzung (`alt -> Neu`) speichern
  vocabulary remove WORT Eintrag entfernen; `list` zeigt, `clear` leert die Liste

  start                  Aufnahme starten; laufende Aufnahme bleibt unverändert
  stop                   Aufnahme beenden; ohne Aufnahme passiert nichts
  status                 Zustand (idle, starting, recording, processing, delivering)
  bar                    Status als JSON-Zeile für Omarchy-Leiste oder Waybar
  cancel                 Aufnahme oder Verarbeitung sicher abbrechen
  report                 Fehlerbericht prüfen und im Browser öffnen; --print nur Adresse
  retry                  letzte gesicherte Aufnahme nochmal verarbeiten
  retry --skipped        letzte zu kurze oder stille Aufnahme trotzdem verarbeiten
  copy-status            festen Statustext in die Zwischenablage
  settings show          Dienst, Sprache und Übersetzung anzeigen
  settings language CODE Sprache setzen; `auto` für Erkennung
  settings target CODE   Übersetzen in Zielsprache, z. B. `en`; `off` aus
  settings target toggle Übersetzung aus- oder mit letzter Zielsprache einschalten
  settings insert on|off automatisch ins Fenster einfügen, in dem du gestartet hast
  shortcut status        Kürzel und freie Tasten anzeigen
  shortcut set KÜRZEL    super-d, f9 oder right-alt in die Hyprland-Konfiguration
  usage                  lokale Verbrauchsanzeige; `usage reset` setzt sie zurück
  version                Version anzeigen

Erweitert (eigener Server oder OpenAI):
  settings service local|custom|openai  Dienst wählen, Adresse und Modelle behalten
  settings server URL    Eigener Server: Server-Adresse inkl. /v1; `off` = OpenAI
  settings model NAME    Modell für die Abschrift (Server / OpenAI) setzen
  settings translation-model NAME  Modell für die Übersetzung (Server / OpenAI)
  secrets probe|status|set-api-key|init-auth  Schlüsselbund verwalten
  retry --openai         gesicherte Aufnahme ausdrücklich einmal an OpenAI senden
";
const USAGE_EN: &str = "\
opendictate — dictation for Hyprland (beta)

To begin: `opendictate setup` downloads the local speech model and sets up your
shortcut — no account and no API key required.

Commands:
  setup                  guided setup: local model and shortcut
  toggle                 start or stop a dictation
  live                   interactive terminal dictation with live word preview
  model status           show installed local models and sizes
  model download TARGET  download a model (`tinyasr`, `speech` or pair such as `de-en`)
  model remove TARGET    delete a local model (`tinyasr`, `speech`, pair or `all`)
  vocabulary add WORD    save a word or replacement (`wrong -> Right`)
  vocabulary remove WORD remove an entry; `list` shows, `clear` empties the list

  start                  start recording; an existing recording stays unchanged
  stop                   stop recording; does nothing without a recording
  status                 state (idle, starting, recording, processing, delivering)
  bar                    status as a JSON line for the Omarchy bar or Waybar
  cancel                 safely cancel a recording or processing
  report                 review a problem report and open the browser; --print prints URL
  retry                  process the last kept recording again
  retry --skipped        process the last too short or silent recording anyway
  copy-status            put a fixed status text in the clipboard
  settings show          show service, language and translation
  settings language CODE set the spoken language; `auto` to detect it
  settings target CODE   translate into a language, e.g. `en`; `off` to stop
  settings target toggle turn translation off, or on with the last language
  settings insert on|off paste the text into the window you started in
  shortcut status        show the shortcut and which keys are free
  shortcut set KEY       write super-d, f9 or right-alt into the Hyprland config
  usage                  local usage summary; `usage reset` clears it
  version                show the version

Advanced (custom server or OpenAI):
  settings service local|custom|openai  choose service, keep address and models
  settings server URL    custom server: server address incl. /v1; `off` = OpenAI
  settings model NAME    set the transcription model (server / OpenAI)
  settings translation-model NAME  set the translation model (server / OpenAI)
  secrets probe|status|set-api-key|init-auth  manage keyring entries
  retry --openai         explicitly send the last kept recording to OpenAI once
";

fn main() {
    match run(std::env::args().skip(1).collect()) {
        Ok(()) => {}
        Err(message) => {
            eprintln!("{message}");
            std::process::exit(1);
        }
    }
}

fn run(args: Vec<String>) -> Result<(), String> {
    match args
        .iter()
        .map(String::as_str)
        .collect::<Vec<_>>()
        .as_slice()
    {
        [] | ["help"] | ["-h"] | ["--help"] => {
            print!("{}", i18n::t(USAGE_DE, USAGE_EN));
            Ok(())
        }
        ["version"] | ["--version"] => {
            println!("opendictate {}", env!("CARGO_PKG_VERSION"));
            Ok(())
        }
        ["setup"] => setup::run(),
        ["model", rest @ ..] => model_store::run_cli(rest),
        ["model-daemon"] => local_daemon::run_daemon(),
        ["vocabulary", "add", word] => vocabulary(Some((true, word))),
        ["vocabulary", "remove", word] => vocabulary(Some((false, word))),
        ["vocabulary", "list"] => vocabulary(None),
        ["vocabulary", "clear"] => {
            let path = paths::settings_path().map_err(path_error)?;
            let mut settings = settings::Settings::load(&path)?;
            settings.vocabulary.clear();
            settings.save(&path)
        }

        ["usage"] => usage::show(false),
        ["usage", "reset"] => usage::show(true),
        ["shortcut", "status"] => shortcut_status(),
        ["shortcut", "set", id] => shortcut_set(id),
        ["toggle"] => toggle(),
        ["live"] => live_dictate(),
        ["start"] => control(Control::Start),
        ["stop"] => control(Control::Stop),
        ["status"] => status(),
        ["bar"] | ["waybar"] => waybar_status(),
        ["cancel"] => cancel(),
        ["report"] => report::run(false),
        ["report", "--print"] => report::run(true),
        ["retry"] => retry(false, false),
        ["retry", "--openai"] => retry(false, true),
        ["retry", "--skipped"] => retry(true, false),
        ["copy-status"] => copy_status(),
        ["secrets", "probe"] => secrets_probe(),
        ["secrets", "status"] => secrets_status(),
        ["secrets", "set-api-key"] => set_api_key(),
        ["secrets", "init-auth"] => init_auth(),
        ["settings", "show"] => settings_show(),
        ["settings", "model", model] => settings_model(model),
        ["settings", "language", language] => settings_language(language),
        ["settings", "target", "toggle"] => settings_target_toggle(),
        ["settings", "target", target] => settings_target(target),
        ["settings", "insert", "on"] => settings_insert(true),
        ["settings", "insert", "off"] => settings_insert(false),
        ["settings", "translation-model", model] => settings_translation_model(model),
        ["settings", "service", "local"] => settings_service(settings::Service::Local),
        ["settings", "service", "openai"] => settings_service(settings::Service::Openai),
        ["settings", "service", "custom"] => settings_service(settings::Service::Custom),
        ["settings", "server", "off"] => settings_server_off(),
        ["settings", "server", address] => settings_server(address),
        ["record", "--daemon"] => worker(),
        _ => Err(tr!(
            "Unbekanntes Kommando. `opendictate help` zeigt die Befehle.",
            "Unknown command. `opendictate help` lists the commands."
        )),
    }
}

fn toggle() -> Result<(), String> {
    control(Control::Toggle)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Control {
    Toggle,
    Start,
    Stop,
}

fn control(command: Control) -> Result<(), String> {
    // Held until this call returns: a second `toggle` before the worker has
    // even bound its socket is refused instead of starting another worker.
    let deadline = Instant::now() + record::START_TIMEOUT + Duration::from_secs(1);
    let _lock = loop {
        if let Some(lock) = lock_toggle()? {
            break lock;
        }
        // A quick release must not get lost while `start` waits for the
        // microphone. It uses the same lock and stops once startup finishes.
        if command != Control::Stop || Instant::now() >= deadline {
            return Err(starting());
        }
        std::thread::sleep(Duration::from_millis(20));
    };
    let socket = paths::socket_path().map_err(path_error)?;
    let state_path = paths::state_path().map_err(path_error)?;
    let current = state::read(&state_path, &socket);
    if control_is_noop(command, current) {
        return Ok(());
    }
    match current {
        state::State::Idle => start_worker(),
        state::State::Recording => match ipc::send(&socket, ipc::STOP) {
            Ok(reply) if reply == ipc::PROCESSING => {
                println!(
                    "{}",
                    i18n::t(
                        "Aufnahme beendet. Wird zu Text …",
                        "Recording stopped. Turning it into text …"
                    )
                );
                Ok(())
            }
            Ok(_) => Err(tr!(
                "Aufnahme konnte nicht gestoppt werden.",
                "Recording could not be stopped."
            )),
            Err(_) => Err(tr!(
                "Aufnahmeprozess hat nicht geantwortet.",
                "Recording process did not respond."
            )),
        },
        state::State::Starting => Err(starting()),
        state::State::Processing | state::State::Delivering => Err(tr!(
            "OpenDictate verarbeitet bereits eine Aufnahme.",
            "OpenDictate is already processing a recording."
        )),
    }
}

fn control_is_noop(command: Control, state: state::State) -> bool {
    command == Control::Start && state != state::State::Idle
        || command == Control::Stop && state != state::State::Recording
}

/// Takes the lock shared by `toggle` and `retry`; `None` while another
/// command holds it.
fn lock_toggle() -> Result<Option<File>, String> {
    let file = OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .mode(0o600)
        .open(paths::toggle_lock_path().map_err(path_error)?)
        .map_err(path_error)?;
    // SAFETY: flock only reads the descriptor, which `file` keeps open.
    if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
        return match io::Error::last_os_error().kind() {
            io::ErrorKind::WouldBlock => Ok(None),
            _ => Err(tr!(
                "Aufnahme konnte nicht starten.",
                "Recording could not start."
            )),
        };
    }
    Ok(Some(file))
}

fn starting() -> String {
    tr!(
        "Die Aufnahme startet gerade. Versuch es gleich nochmal.",
        "The recording is starting. Try again in a moment."
    )
}

fn start_worker() -> Result<(), String> {
    let exe = std::env::current_exe()
        .map_err(|_| tr!("Programmdatei nicht gefunden.", "Program file not found."))?;
    let log = paths::worker_log_path().map_err(path_error)?;
    let log_file = open_operations_log(&log)
        .map_err(|_| tr!("Protokoll nicht schreibbar.", "Log is not writable."))?;
    let mut command = Command::new(exe);
    command
        .arg("record")
        .arg("--daemon")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(log_file)
        .env_remove("OPENAI_API_KEY")
        .env_remove("OPENDICTATE_API_KEY")
        .env(START_BY_ENV, start_by_millis().to_string());
    command.process_group(0);
    let mut child = command.spawn().map_err(|_| {
        tr!(
            "Aufnahmeprozess konnte nicht starten.",
            "Recording process could not start."
        )
    })?;
    // The worker gives up at the deadline passed above; waiting a second
    // longer means a recording never starts after this reported a failure.
    wait_for_recording(
        &mut child,
        &log,
        record::START_TIMEOUT + Duration::from_secs(1),
    )?;
    let started = i18n::t("Aufnahme läuft", "Recording");
    notify::status(started);
    println!("{started}");
    Ok(())
}

/// Passes the start deadline to the detached worker, as milliseconds since
/// the Unix epoch, so both processes measure it from the same moment.
const START_BY_ENV: &str = "OPENDICTATE_START_BY";

fn start_by_millis() -> u128 {
    (SystemTime::now() + record::START_TIMEOUT)
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis())
        .unwrap_or_default()
}

/// The deadline `toggle` passed in, or `START_TIMEOUT` from now when the
/// worker was started some other way.
fn start_deadline() -> SystemTime {
    std::env::var(START_BY_ENV)
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .map(|millis| UNIX_EPOCH + Duration::from_millis(millis))
        .unwrap_or_else(|| SystemTime::now() + record::START_TIMEOUT)
}

/// Waits until the detached worker reports a running recording. A worker that
/// exits first has written its reason to the log (its stderr).
fn wait_for_recording(child: &mut Child, log: &Path, timeout: Duration) -> Result<(), String> {
    let socket = paths::socket_path().map_err(path_error)?;
    let state_path = paths::state_path().map_err(path_error)?;
    let cancel_path = paths::cancel_path().map_err(path_error)?;
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        let current = state::read(&state_path, &socket);
        // The worker clears the cancel request before it reports Starting, so
        // one seen from then on was made during this start, which then ends.
        if matches!(current, state::State::Starting | state::State::Recording)
            && cancel_path.is_file()
        {
            return Err(tr!("Aufnahme abgebrochen.", "Recording cancelled."));
        }
        if current == state::State::Recording {
            return Ok(());
        }
        // A second worker that lost the socket to a running one exits too;
        // only an exit that left no socket behind means the start failed.
        if matches!(child.try_wait(), Ok(Some(_))) && !socket.exists() {
            let log = log.display();
            return Err(tr!(
                "Aufnahme konnte nicht starten. Der Grund steht in {log}.",
                "Recording could not start. The reason is in {log}."
            ));
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    Err(tr!(
        "Aufnahmeprozess hat nicht geantwortet.",
        "Recording process did not respond."
    ))
}

fn status() -> Result<(), String> {
    let socket = paths::socket_path().map_err(path_error)?;
    let state_path = paths::state_path().map_err(path_error)?;
    println!("{}", state::read(&state_path, &socket).as_str());
    if let Ok(path) = network_hint_path() {
        if fs::metadata(path)
            .ok()
            .and_then(|metadata| metadata.modified().ok())
            .and_then(|time| time.elapsed().ok())
            .is_some_and(|age| age < Duration::from_secs(24 * 60 * 60))
        {
            println!("{}", i18n::t("Letzte Server-Anfrage fehlgeschlagen: `opendictate retry --openai` sendet die gesicherte Aufnahme einmal an OpenAI.", "Last server request failed: `opendictate retry --openai` sends the kept recording to OpenAI once."));
        }
    }
    Ok(())
}

fn waybar_status() -> Result<(), String> {
    let socket = paths::socket_path().map_err(path_error)?;
    let state_path = paths::state_path().map_err(path_error)?;
    let state = state::read(&state_path, &socket);
    // A broken settings file must not claim a service was read successfully.
    let settings = paths::settings_path()
        .map_err(path_error)
        .and_then(|path| settings::Settings::load(&path));
    let rendered = match settings {
        Ok(settings) => waybar::render(state, &settings),
        Err(_) => waybar::render_settings_error(state),
    };
    let mut value: serde_json::Value = serde_json::from_str(&rendered)
        .map_err(|_| tr!("Leistenanzeige nicht verfügbar.", "Bar unavailable."))?;
    let hint = usage::tooltip().unwrap_or_else(|_| tr!("Verbrauch unbekannt", "Usage unknown"));
    value["tooltip"] = serde_json::Value::String(format!(
        "{}\n{hint}",
        value["tooltip"].as_str().unwrap_or("")
    ));
    println!("{value}");
    Ok(())
}

fn cancel() -> Result<(), String> {
    let socket = paths::socket_path().map_err(path_error)?;
    let state_path = paths::state_path().map_err(path_error)?;
    let cancel_path = paths::cancel_path().map_err(path_error)?;
    let mut current = state::read(&state_path, &socket);
    if current == state::State::Idle {
        return Err(tr!(
            "Keine laufende Aufnahme oder Verarbeitung.",
            "No recording or processing is running."
        ));
    }
    state::request_cancel(&cancel_path).map_err(path_error)?;
    // A start may switch to Recording right after the worker checked for a
    // cancel; then the recording has to be stopped like any other.
    let deadline = Instant::now() + record::START_TIMEOUT + Duration::from_secs(1);
    while current == state::State::Starting && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(20));
        current = state::read(&state_path, &socket);
    }
    // The marker stays, so the worker ends the start once the microphone
    // answers; until then nothing has been cancelled yet.
    if current == state::State::Starting {
        return Err(tr!(
            "Das Mikrofon startet noch; die Aufnahme wird abgebrochen, sobald es antwortet.",
            "The microphone is still starting; the recording is cancelled once it responds."
        ));
    }
    // A worker that saw the cancel itself ends without answering; that is
    // the requested outcome, not a failure.
    if current == state::State::Recording
        && ipc::send(&socket, ipc::STOP).is_err()
        && state::read(&state_path, &socket) != state::State::Idle
    {
        return Err(tr!(
            "Aufnahmeprozess hat nicht geantwortet.",
            "Recording process did not respond."
        ));
    }
    println!("{}", cancel_requested());
    Ok(())
}

fn copy_status() -> Result<(), String> {
    clipboard::copy_text(i18n::t(CLIPBOARD_SPIKE_DE, CLIPBOARD_SPIKE_EN))?;
    let updated = i18n::t("Zwischenablage aktualisiert", "Clipboard updated");
    notify::status(updated);
    println!("{updated}");
    Ok(())
}

fn secrets_probe() -> Result<(), String> {
    keyring::probe()?;
    println!(
        "{}",
        i18n::t("Schlüsselbund erreichbar", "Keyring reachable")
    );
    Ok(())
}

fn secrets_status() -> Result<(), String> {
    let (api_key, recording_auth) = keyring::status()?;
    println!(
        "api-key={} recording-auth={}",
        present(api_key),
        present(recording_auth)
    );
    Ok(())
}

fn present(exists: bool) -> &'static str {
    if exists {
        "present"
    } else {
        "missing"
    }
}

fn set_api_key() -> Result<(), String> {
    if atty_stdin() {
        return Err(tr!(
            "Gib den API-Schlüssel per Pipe weiter, z. B. `printf %s \"$KEY\" | opendictate secrets set-api-key`.",
            "Pass the API key through a pipe, e.g. `printf %s \"$KEY\" | opendictate secrets set-api-key`."
        ));
    }
    let mut value = String::new();
    io::stdin().read_to_string(&mut value).map_err(|_| {
        tr!(
            "API-Schlüssel konnte nicht gelesen werden.",
            "API key could not be read."
        )
    })?;
    if value.ends_with('\n') {
        value.pop();
        if value.ends_with('\r') {
            value.pop();
        }
    }
    keyring::store_api_key(&value)?;
    println!("{}", i18n::t("API-Schlüssel gespeichert", "API key saved"));
    Ok(())
}

fn init_auth() -> Result<(), String> {
    keyring::ensure_recording_auth()?;
    println!(
        "{}",
        i18n::t(
            "Sicherungsschlüssel bereit",
            "Key for kept recordings ready"
        )
    );
    Ok(())
}

fn settings_show() -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let settings = settings::Settings::load(&path)?;
    println!("shortcut-mode={}", settings.shortcut_mode.name());
    println!(
        "{}",
        tr!(
            "Vokabular: {} Einträge",
            "Vocabulary: {} entries",
            settings.vocabulary.len()
        )
    );
    if settings.is_local() {
        println!(
            "{}",
            i18n::t("Dienst: Auf diesem Rechner", "Service: On this computer")
        );
        let tr_model = if settings.target_language.is_some() {
            "firefox-translations-int8"
        } else {
            "local"
        };
        let active_local_id = paths::models_dir()
            .ok()
            .filter(|root| local_engine::should_use_tinyasr(root, false, &settings))
            .map(|_| model_store::manifest().tinyasr.id.as_str())
            .unwrap_or_else(|| {
                if settings.prefers_tinyasr() {
                    model_store::manifest().tinyasr.id.as_str()
                } else {
                    model_store::manifest().speech.id.as_str()
                }
            });
        println!(
            "model={} language={} target={} translation-model={tr_model} insert={} server=local",
            active_local_id,
            settings.language.as_deref().unwrap_or("auto"),
            settings.target_language.as_deref().unwrap_or("off"),
            if settings.auto_insert { "on" } else { "off" },
        );
        return Ok(());
    }
    let (server, source) = settings.resolve_server()?;
    println!(
        "{}",
        if server.is_custom() {
            i18n::t("Dienst: Eigener Server", "Service: Custom server")
        } else {
            i18n::t("Dienst: OpenAI", "Service: OpenAI")
        }
    );
    let settings = settings.for_request()?.0;
    let server = match source {
        server::Source::Default => "openai".to_string(),
        server::Source::Settings => server.base().to_string(),
        server::Source::Environment => format!("{} ({})", server.base(), server::BASE_URL_ENV),
    };
    println!(
        "model={} language={} target={} translation-model={} insert={} server={}",
        settings.model,
        settings.language.as_deref().unwrap_or("auto"),
        settings.target_language.as_deref().unwrap_or("off"),
        settings.translation_model,
        if settings.auto_insert { "on" } else { "off" },
        server
    );
    Ok(())
}

fn vocabulary(change: Option<(bool, &str)>) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    match change {
        None => {
            for word in &settings.vocabulary {
                println!("{word}");
            }
            return Ok(());
        }
        Some((true, word)) => {
            let word = word.to_string();
            if !settings.vocabulary.contains(&word) {
                settings.vocabulary.push(word);
            }
        }
        Some((false, word)) => settings.vocabulary.retain(|value| value != word),
    }
    settings.save(&path)?;
    println!("{}", i18n::t("Vokabular gespeichert", "Vocabulary saved"));
    Ok(())
}

fn settings_model(model: &str) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    if let Some(local_choice) = settings::canonical_local_model(model) {
        settings.local_model = Some(local_choice.to_string());
        settings.save(&path)?;
        println!(
            "{}",
            i18n::t(
                "Lokales Sprachmodell gespeichert",
                "Local speech model saved"
            )
        );
        return Ok(());
    }
    let (server, _) = settings.resolve_server()?;
    settings::validate_model_for(model, &server)?;
    if server.is_custom() {
        settings.custom_model = model.to_string();
    } else {
        settings.model = model.to_string();
    }
    settings.save(&path)?;
    println!("{}", i18n::t("Modell gespeichert", "Model saved"));
    Ok(())
}

fn settings_language(language: &str) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    settings.language = if language == "auto" {
        None
    } else {
        settings::validate_language(language)?;
        Some(language.to_string())
    };
    settings.save(&path)?;
    println!("{}", i18n::t("Sprache gespeichert", "Language saved"));
    Ok(())
}

fn settings_target(target: &str) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    settings.set_target(if target == "off" {
        None
    } else {
        settings::validate_language(target)?;
        Some(target.to_string())
    });
    settings.save(&path)?;
    println!(
        "{}",
        i18n::t("Zielsprache gespeichert", "Target language saved")
    );
    Ok(())
}

fn settings_target_toggle() -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    settings.toggle_target();
    settings.save(&path)?;
    let status = match settings.target_language.as_deref() {
        Some(target) => tr!("Übersetzung nach {target} an", "Translation to {target} on"),
        None => tr!("Übersetzung aus", "Translation off"),
    };
    notify::status(&status);
    println!("{status}");
    Ok(())
}

fn settings_insert(enabled: bool) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    settings.auto_insert = enabled;
    settings.save(&path)?;
    println!(
        "{}",
        match enabled {
            true => i18n::t("Automatisches Einfügen an", "Auto-paste on"),
            false => i18n::t("Automatisches Einfügen aus", "Auto-paste off"),
        }
    );
    Ok(())
}

fn settings_translation_model(model: &str) -> Result<(), String> {
    settings::validate_translation_model(model)?;
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    if settings.resolve_server()?.0.is_custom() {
        settings.custom_translation_model = model.to_string();
    } else {
        settings.translation_model = model.to_string();
    }
    settings.save(&path)?;
    println!(
        "{}",
        i18n::t("Übersetzungsmodell gespeichert", "Translation model saved")
    );
    Ok(())
}

fn shortcut_status() -> Result<(), String> {
    let binds = shortcut::active_binds();
    let current = shortcut::current(binds.as_deref());
    let config = match shortcut::detect(&shortcut::hypr_dir().map_err(path_error)?) {
        Some(target) => format!(
            "{} ({})",
            shortcut::display_path(&target.path),
            match target.style {
                shortcut::Style::OmarchyLua => "omarchy-lua",
                shortcut::Style::Lua => "lua",
                shortcut::Style::Classic => "classic",
            }
        ),
        None => "none".to_string(),
    };
    println!(
        "current={} config={config}",
        current.map(shortcut::Choice::id).unwrap_or("none")
    );
    for choice in shortcut::Choice::ALL {
        let availability = match shortcut::availability(choice, binds.as_deref()) {
            shortcut::Availability::Free => "free".to_string(),
            shortcut::Availability::OpenDictate => "opendictate".to_string(),
            shortcut::Availability::Taken(action) => format!("taken ({action})"),
            shortcut::Availability::Unknown => "unknown".to_string(),
        };
        println!("{}={availability}", choice.id());
    }
    if shortcut::has_other_opendictate_bind(binds.as_deref(), current) {
        println!("other-opendictate-bind=yes");
    }
    if shortcut::right_alt_suits() == Some(false) {
        println!(
            "{}",
            i18n::t(
                "Hinweis: Auf diesem Tastaturlayout ist die rechte Alt-Taste AltGr (für @, € usw.).",
                "Note: on this keyboard layout right Alt is AltGr (for @, € and so on)."
            )
        );
    }
    Ok(())
}

fn shortcut_set(id: &str) -> Result<(), String> {
    let choice = shortcut::Choice::from_id(id).ok_or_else(|| {
        tr!(
            "Unbekanntes Kürzel. Möglich: super-d, f9, right-alt.",
            "Unknown shortcut. Possible: super-d, f9, right-alt."
        )
    })?;
    let binds = shortcut::active_binds();
    if let shortcut::Availability::Taken(action) = shortcut::availability(choice, binds.as_deref())
    {
        return Err(tr!(
            "{} ist schon belegt ({action}). `opendictate setup` fragt, ob es trotzdem gelten soll.",
            "{} is already taken ({action}). `opendictate setup` asks whether to use it anyway.",
            choice.label()
        ));
    }
    if choice == shortcut::Choice::RightAlt && shortcut::right_alt_suits() == Some(false) {
        println!(
            "{}",
            i18n::t(
                "Achtung: Auf diesem Tastaturlayout ist die rechte Alt-Taste AltGr; Zeichen wie @ oder € gehen dann nicht mehr über sie.",
                "Careful: on this keyboard layout right Alt is AltGr; characters like @ or € no longer work through it."
            )
        );
    }
    setup::apply(choice, false).map(|_| ())
}

fn settings_server(address: &str) -> Result<(), String> {
    let server = server::Server::parse(address)?;
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    if !server.is_custom() {
        return settings_server_off();
    }
    let first = settings.server.is_none();
    settings.server = Some(server.base().to_string());
    if first {
        settings.service = Some(settings::Service::Custom);
    }
    settings.save(&path)?;
    println!(
        "{}",
        tr!(
            "Eigener Server gespeichert: {}",
            "Custom server saved: {}",
            server.base()
        )
    );
    if server.lacks_path() {
        println!(
            "{}",
            i18n::t(
                "Hinweis: Die meisten Server erwarten die Adresse mit /v1 am Ende.",
                "Note: most servers expect the address to end in /v1."
            )
        );
    }
    let (active, _) = settings.resolve_server()?;
    settings_show()?;
    if settings.is_local() || active.base() != server.base() {
        println!(
            "{}",
            i18n::t(
                "Die gespeicherte Adresse ist nicht aktiv. Mit `opendictate settings service custom` nutzt du sie für Diktate.",
                "The stored address is not active. Use `opendictate settings service custom` to use it for dictation."
            )
        );
        return Ok(());
    }
    println!(
        "{}",
        if server.sends_api_key() {
            i18n::t(
                "Dein gespeicherter API-Schlüssel wird an diesen Server gesendet.",
                "Your stored API key is sent to this server.",
            )
        } else {
            i18n::t(
                "An Adressen auf diesem Rechner sendet OpenDictate keinen API-Schlüssel.",
                "OpenDictate sends no API key to addresses on this computer.",
            )
        }
    );
    println!(
        "{}",
        tr!(
            "Die Modellnamen deines Servers setzt du mit `opendictate settings model NAME`, für Übersetzungen mit `opendictate settings translation-model NAME` (jetzt: {}, {}).",
            "Set your server's model names with `opendictate settings model NAME`, for translations with `opendictate settings translation-model NAME` (now: {}, {}).",
            settings.custom_model,
            settings.custom_translation_model
        )
    );
    Ok(())
}

/// The legacy alias keeps the saved address and both model choices.
fn settings_server_off() -> Result<(), String> {
    settings_service(settings::Service::Openai)
}

fn settings_service(service: settings::Service) -> Result<(), String> {
    let path = paths::settings_path().map_err(path_error)?;
    let mut settings = settings::Settings::load(&path)?;
    settings.choose_service(service)?;
    settings.save(&path)?;
    settings_show()
}

/// The key for the server, or none for an address on this computer, which
/// works without a key and never receives one.
fn api_key_for(server: &server::Server) -> Result<Option<String>, String> {
    if server.sends_api_key() {
        keyring::api_key().map(Some)
    } else {
        Ok(None)
    }
}

/// Log suffix naming a custom server by host only, never path or key.
fn server_log(server: &server::Server) -> String {
    if server.is_custom() {
        format!(" server={}", server.log_host())
    } else {
        String::new()
    }
}

/// Returns the text to deliver: the transcript itself, or its translation
/// when a target language is set. Fails instead of falling back silently, so
/// the caller keeps the audio for retry.
fn deliverable_text(
    transcript: String,
    settings: &settings::Settings,
    server: &server::Server,
    api_key: Option<&str>,
    state_guard: &state::StateGuard,
) -> Result<(String, Option<usage::Translation>), String> {
    let Some(target) = settings.target_language.as_deref() else {
        return Ok((transcript, None));
    };
    log_ops(&format!(
        "translation-started target={target}{}",
        server_log(server)
    ));
    let translation = translate::Translator::new(server)
        .translate(&transcript, target, &settings.translation_model, api_key)
        .inspect_err(|error| {
            mark_network_failure(error);
            log_ops("translation-failed");
        })?;
    ensure_not_cancelled(state_guard)?;
    if translation.text.is_empty() {
        log_ops("translation-failed");
        return Err(tr!("Leere Übersetzung.", "Empty translation."));
    }
    Ok((
        translation.text,
        Some(usage::Translation {
            model: settings.translation_model.clone(),
            input_tokens: translation.input_tokens,
            output_tokens: translation.output_tokens,
        }),
    ))
}

/// Pastes into the window captured at recording start when allowed and
/// returns the status suffix. A skip keeps the text in the clipboard, except
/// when the clipboard no longer holds it: that is an undelivered transcript,
/// so the caller keeps the audio.
fn auto_insert(
    target: Option<&window::TargetWindow>,
    text: &str,
    settings: &settings::Settings,
    state_guard: &state::StateGuard,
) -> Result<Option<String>, String> {
    if !settings.auto_insert {
        return Ok(None);
    }
    let result = match target {
        _ if state_guard.is_cancelled() => Err(insert::Skip::Unavailable),
        Some(target) => insert::paste_into(target, text),
        None => Err(insert::Skip::Unavailable),
    };
    match result {
        Ok(()) => {
            log_ops("insert-sent");
            Ok(Some(tr!("eingefügt", "pasted")))
        }
        Err(skip) => {
            log_ops(&format!("insert-skipped reason={}", skip.log_reason()));
            if skip.loses_clipboard() {
                return Err(format!("{}.", skip.message()));
            }
            Ok(Some(tr!(
                "{} – der Text liegt in der Zwischenablage",
                "{} – the text is in the clipboard",
                skip.message()
            )))
        }
    }
}

fn finish_usage(
    state_guard: &state::StateGuard,
    receipt: Option<usage::Receipt>,
) -> Result<(), String> {
    if let Err(error) = ensure_not_cancelled(state_guard) {
        if let Some(receipt) = receipt {
            if receipt.rollback().is_err() {
                log_ops("usage-rollback-failed");
            }
        }
        return Err(error);
    }
    Ok(())
}

fn delivered_status(settings: &settings::Settings, retry: bool) -> String {
    let copied = tr!(
        "{} in die Zwischenablage kopiert",
        "{} copied to the clipboard",
        delivered_subject(settings)
    );
    if retry {
        tr!("Nochmal gesendet. {copied}", "Sent again. {copied}")
    } else {
        copied
    }
}

fn delivered_subject(settings: &settings::Settings) -> String {
    match settings.target_language.as_deref() {
        Some(target) => tr!("Übersetzung ({target})", "Translation ({target})"),
        None => tr!("Text", "Text"),
    }
}

fn worker() -> Result<(), String> {
    let socket = paths::socket_path().map_err(path_error)?;
    let listener = ipc::bind_socket(&socket).map_err(|error| {
        if error.kind() == io::ErrorKind::AddrInUse {
            tr!("Aufnahme läuft bereits.", "A recording is already running.")
        } else {
            tr!(
                "Aufnahmeprozess konnte nicht starten.",
                "Recording process could not start."
            )
        }
    })?;
    let _guard = SocketGuard {
        path: socket.clone(),
    };
    let deadline = start_deadline();
    let state_guard = state::StateGuard::begin(
        paths::state_path().map_err(path_error)?,
        paths::cancel_path().map_err(path_error)?,
        state::State::Starting,
    )
    .map_err(path_error)?;
    let target = window::active_window();
    if let Some(target) = &target {
        log_ops(&format!("window-captured class={}", target.class));
    }
    let path = paths::next_pending_path().map_err(path_error)?;
    restrict_file_parent(&path)?;
    let saved_at_start = paths::settings_path()
        .ok()
        .and_then(|p| settings::Settings::load(&p).ok());
    let stream_tinyasr = saved_at_start.as_ref().is_some_and(|s| {
        s.is_local()
            && paths::models_dir()
                .ok()
                .is_some_and(|root| local_engine::should_use_tinyasr(&root, false, s))
    });
    let (tap_tx, tap_rx) = if stream_tinyasr {
        let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<f32>>(128);
        (Some(tx), Some(rx))
    } else {
        (None, None)
    };
    // This process runs detached: `toggle` reports a started recording only
    // once the state says so, and a failed start is shown as a notification.
    let handle = record::start_with_tap(&path, tap_tx).inspect_err(|error| {
        log_ops("recording-failed");
        notify::status(error);
    })?;
    if SystemTime::now() > deadline {
        abort_start(handle, &path, "timeout");
        let error = tr!(
            "Das Mikrofon hat zu lange zum Starten gebraucht; die Aufnahme wurde abgebrochen.",
            "The microphone took too long to start; the recording was stopped."
        );
        notify::status(&error);
        return Err(error);
    }
    // A cancel written before this check ends the start here; a later one
    // finds Recording and stops it via the socket, keeping the audio.
    let published = ensure_not_cancelled(&state_guard)
        .and_then(|()| state_guard.set(state::State::Recording).map_err(path_error));
    if let Err(error) = published {
        let reason = if state_guard.is_cancelled() {
            "cancelled"
        } else {
            "state-failed"
        };
        abort_start(handle, &path, reason);
        return Err(error);
    }
    log_ops(&format!(
        "recording-started rate={} ch={} fmt={}",
        handle.sample_rate(),
        handle.channels(),
        handle.sample_format_name()
    ));
    let src_rate = handle.sample_rate();
    let stream_join = match (tap_rx, saved_at_start) {
        (Some(rx), Some(saved)) => Some(std::thread::spawn(move || {
            run_live_stream_worker(rx, src_rate, &saved, None)
        })),
        (None, Some(saved)) => {
            if saved.is_local() {
                let prefer_tiny = saved.prefers_tinyasr();
                local_daemon::warm_in_background(
                    saved.language,
                    saved.target_language,
                    prefer_tiny,
                );
            }
            None
        }
        _ => None,
    };
    prune_stale_pending();
    let event = ipc::wait_for_stop(&listener, Instant::now() + record::MAX_RECORDING, &log_ops);
    state_guard
        .set(state::State::Processing)
        .map_err(path_error)?;
    if let Event::Stop(mut stream) = event {
        let _ = ipc::reply(&mut stream, ipc::PROCESSING);
    }
    let recording = handle
        .stop()
        .map_err(|error| keep_interrupted_recording(&path, error))?;
    restrict_file(&recording.path)?;
    log_ops(&format!(
        "recording-stopped milliseconds={}",
        recording.duration.as_millis()
    ));
    let precomputed = if state_guard.is_cancelled() {
        None
    } else {
        stream_join
            .and_then(|j| j.join().ok())
            .and_then(Result::ok)
            .filter(|s| !s.is_empty())
    };
    process_new_recording_with_stream(&recording.path, target.as_ref(), &state_guard, precomputed)
}

fn run_live_stream_worker(
    rx: std::sync::mpsc::Receiver<Vec<f32>>,
    src_rate: u32,
    settings: &settings::Settings,
    mut on_preview: Option<&mut dyn FnMut(&str)>,
) -> Result<String, String> {
    let mut client = local_daemon::LiveStreamClient::connect(settings)?;
    while let Ok(chunk) = rx.recv() {
        let pcm16k = local_engine::resample_to_16k(&chunk, src_rate);
        if let Ok(preview) = client.push_pcm16k(&pcm16k) {
            if let Some(cb) = on_preview.as_mut() {
                cb(&preview);
            }
        }
    }
    client.finish()
}

/// Interactive terminal dictation (`opendictate live`) displaying a real-time
/// word-by-word preview directly on terminal stdout (never written to logs or
/// Waybar) and copying the finalized text to the clipboard when Enter is pressed.
fn live_dictate() -> Result<(), String> {
    if !io::stdin().is_terminal() || !io::stdout().is_terminal() {
        return Err(tr!(
            "`opendictate live` benötigt ein interaktives Terminal.",
            "`opendictate live` requires an interactive terminal."
        ));
    }
    let saved = settings::Settings::load(&paths::settings_path().map_err(path_error)?)?;
    let models_root = paths::models_dir().map_err(path_error)?;
    if !model_store::is_tinyasr_installed(&models_root) {
        return Err(tr!(
            "Live-Wortvorschau benötigt TinyASR (`opendictate model download tinyasr`).",
            "Live word preview requires TinyASR (`opendictate model download tinyasr`)."
        ));
    }
    let path = paths::next_pending_path().map_err(path_error)?;
    restrict_file_parent(&path)?;
    let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<f32>>(128);
    let handle = record::start_with_tap(&path, Some(tx))?;
    let src_rate = handle.sample_rate();
    println!(
        "{}",
        i18n::t(
            "Live-Diktat läuft — sprich jetzt, drück Enter zum Beenden:",
            "Live dictation running — speak now, press Enter to finish:"
        )
    );
    let saved_clone = saved.clone();
    let join = std::thread::spawn(move || {
        let mut last = String::new();
        let mut render = |preview: &str| {
            if preview != last && !preview.is_empty() {
                print!("\r\x1b[2K  {preview}");
                let _ = io::stdout().flush();
                last = preview.to_string();
            }
        };
        run_live_stream_worker(rx, src_rate, &saved_clone, Some(&mut render))
    });
    let mut line = String::new();
    let _ = io::stdin().read_line(&mut line);
    let recording = handle.stop().map_err(|e| e.message)?;
    let _ = restrict_file(&recording.path);
    let text = join
        .join()
        .map_err(|_| tr!("Live-Stream unterbrochen.", "Live stream interrupted."))??;
    println!();
    if text.is_empty() {
        let _ = fs::remove_file(&recording.path);
        return Err(tr!("Kein Text erkannt.", "No text came back."));
    }
    let delivered = match saved.target_language.as_deref() {
        None => text,
        Some(target) => local_daemon::translate(&text, saved.language.as_deref(), target)?,
    };
    clipboard::copy_text(&delivered)?;
    let _ = fs::remove_file(&recording.path);
    println!("{delivered}");
    Ok(())
}

fn normalize_german_numbers(transcript: String, settings: &settings::Settings) -> String {
    if settings
        .language
        .as_deref()
        .is_none_or(|l| model_store::primary_lang(l) == "de")
    {
        spoken_numbers::written(&transcript)
    } else {
        transcript
    }
}

fn recognize_and_translate(
    audio_bytes: &[u8],
    saved: &settings::Settings,
    openai_override: bool,
    state_guard: &state::StateGuard,
    is_retry: bool,
    precomputed_local_transcript: Option<String>,
) -> Result<(settings::Settings, String, Option<usage::Receipt>), String> {
    let start_event = if is_retry {
        "retry-started"
    } else {
        "transcription-started"
    };

    if !openai_override && saved.is_local() {
        log_ops(&format!("{start_event} service=local"));
        let transcript = match precomputed_local_transcript.filter(|s| !s.is_empty()) {
            Some(streamed) => streamed,
            None => local_daemon::transcribe_bytes(audio_bytes, saved).inspect_err(|_| {
                log_ops("transcription-failed");
            })?,
        };
        ensure_not_cancelled(state_guard)?;
        if transcript.is_empty() {
            log_ops("transcription-failed");
            return Err(tr!(
                "Kein Text erkannt. Die Aufnahme bleibt gesichert.",
                "No text came back. Your recording is kept."
            ));
        }
        let text = match saved.target_language.as_deref() {
            None => transcript,
            Some(target) => {
                log_ops(&format!(
                    "translation-started target={target} service=local"
                ));
                let translated =
                    local_daemon::translate(&transcript, saved.language.as_deref(), target)
                        .inspect_err(|_| {
                            log_ops("translation-failed");
                        })?;
                ensure_not_cancelled(state_guard)?;
                if translated.is_empty() {
                    log_ops("translation-failed");
                    return Err(tr!("Leere Übersetzung.", "Empty translation."));
                }
                translated
            }
        };
        let usage_receipt = match usage::record_local(audio_bytes, saved.target_language.is_some())
        {
            Ok(receipt) => Some(receipt),
            Err(_) => {
                log_ops("usage-write-failed");
                None
            }
        };
        return Ok((saved.clone(), text, usage_receipt));
    }

    let (settings, server) = if openai_override {
        (openai_retry_settings(saved), server::Server::openai())
    } else {
        saved.for_request()?
    };
    let api_key = api_key_for(&server)?;
    log_ops(&format!("{start_event}{}", server_log(&server)));
    let transcript = transcribe::Transcriber::new(&server)
        .transcribe_bytes(audio_bytes, api_key.as_deref(), &settings)
        .inspect_err(|error| {
            mark_network_failure(error);
            log_ops("transcription-failed");
        })?;
    ensure_not_cancelled(state_guard)?;
    if transcript.is_empty() {
        log_ops("transcription-failed");
        return Err(tr!(
            "Kein Text erkannt. Die Aufnahme bleibt gesichert.",
            "No text came back. Your recording is kept."
        ));
    }
    let transcript = normalize_german_numbers(transcript, &settings);
    let (text, translation_usage) = deliverable_text(
        transcript,
        &settings,
        &server,
        api_key.as_deref(),
        state_guard,
    )?;
    ensure_not_cancelled(state_guard)?;
    let usage_receipt = match usage::record(audio_bytes, &server, &settings, translation_usage) {
        Ok(receipt) => Some(receipt),
        Err(_) => {
            log_ops("usage-write-failed");
            None
        }
    };
    Ok((settings, text, usage_receipt))
}

#[cfg(test)]
fn process_new_recording(
    path: &Path,
    target: Option<&window::TargetWindow>,
    state_guard: &state::StateGuard,
) -> Result<(), String> {
    process_new_recording_with_stream(path, target, state_guard, None)
}

fn process_new_recording_with_stream(
    path: &Path,
    target: Option<&window::TargetWindow>,
    state_guard: &state::StateGuard,
    precomputed_local_transcript: Option<String>,
) -> Result<(), String> {
    clear_network_hint();
    let result: Result<Option<(String, record::AudioSummary)>, String> = (|| {
        ensure_not_cancelled(state_guard)?;
        let prepared = match record::prepare_for_upload(path)? {
            record::Upload::Ready(prepared) => prepared,
            record::Upload::Skipped { message, summary } => return Ok(Some((message, summary))),
        };
        let summary = prepared.summary();
        log_ops(&format!(
            "recording-ready duration_ms={} speech_ms={} peak_db={:.1} floor_db={:.1} threshold_db={:.1}",
            summary.duration_ms,
            summary.speech_ms,
            summary.peak_db,
            summary.floor_db,
            summary.threshold_db
        ));
        ensure_not_cancelled(state_guard)?;
        let saved = settings::Settings::load(&paths::settings_path().map_err(path_error)?)?;
        let audio = fs::read(prepared.path())
            .map_err(|_| tr!("Aufnahme nicht lesbar.", "Recording unreadable."))?;
        let (settings, text, usage_receipt) = recognize_and_translate(
            &audio,
            &saved,
            false,
            state_guard,
            false,
            precomputed_local_transcript,
        )?;
        finish_usage(state_guard, usage_receipt)?;
        state_guard
            .set(state::State::Delivering)
            .map_err(path_error)?;
        clipboard::copy_text(&text)?;
        let insert_status = auto_insert(target, &text, &settings, state_guard)?;
        // `cancel` promises to keep the recording, also during delivery.
        ensure_not_cancelled(state_guard)?;
        if policy::can_delete_audio(&text, true) && fs::remove_file(path).is_err() {
            log_ops("pending-cleanup-failed");
        }
        let status = match insert_status {
            Some(insert_status) => {
                format!("{}: {insert_status}", delivered_subject(&settings))
            }
            None => delivered_status(&settings, false),
        };
        notify::status(&status);
        log_ops("transcription-copied");
        Ok(None)
    })();
    match result {
        Ok(None) => {
            prune_kept_recordings();
            Ok(())
        }
        Ok(Some((skipped, summary))) => {
            // Kept like any other recording, but marked: plain `retry` passes
            // it over, and only `retry --skipped` sends it.
            let preservation = preserve_recording(path, true);
            log_ops(&format!(
                "recording-skipped preserved={} duration_ms={} speech_ms={} peak_db={:.1} floor_db={:.1} threshold_db={:.1}",
                preservation.is_ok(),
                summary.duration_ms,
                summary.speech_ms,
                summary.peak_db,
                summary.floor_db,
                summary.threshold_db
            ));
            notify::status(&skipped);
            match preservation {
                Ok(()) => Err(tr!(
                    "{skipped} `opendictate retry --skipped` sendet sie trotzdem.",
                    "{skipped} `opendictate retry --skipped` sends it anyway."
                )),
                Err(preservation_error) => Err(tr!(
                    "{skipped} {preservation_error} Original blieb erhalten.",
                    "{skipped} {preservation_error} The original was kept."
                )),
            }
        }
        Err(error) => {
            log_ops("recording-kept");
            let preservation = preserve_recording(path, false);
            notify::status(&error);
            match preservation {
                Ok(()) => Err(tr!(
                    "{error} Die Aufnahme ist gesichert; `opendictate retry` sendet sie nochmal.",
                    "{error} The recording is kept; `opendictate retry` sends it again."
                )),
                Err(preservation_error) => Err(tr!(
                    "{error} {preservation_error} Original blieb erhalten.",
                    "{error} {preservation_error} The original was kept."
                )),
            }
        }
    }
}

fn network_hint_path() -> Result<std::path::PathBuf, String> {
    Ok(paths::state_dir()
        .map_err(path_error)?
        .join("custom-network-failure"))
}

fn clear_network_hint() {
    if let Ok(path) = network_hint_path() {
        let _ = fs::remove_file(path);
    }
}

fn mark_network_failure(error: &server::Failure) {
    if !error.custom_network {
        return;
    }
    if let Ok(path) = network_hint_path() {
        if let Ok(mut file) = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(path)
        {
            let _ = file.write_all(b"custom-network-failure\n");
        }
    }
}

fn openai_retry_settings(saved: &settings::Settings) -> settings::Settings {
    let mut request = saved.clone();
    if settings::validate_model(&request.model).is_err() {
        request.model = settings::DEFAULT_MODEL.to_string();
    }
    // A custom model name, including a gpt-* name, does not prove OpenAI support.
    request.translation_model = settings::DEFAULT_TRANSLATION_MODEL.to_string();
    request
}

fn retry(skipped: bool, openai: bool) -> Result<(), String> {
    // Same lock as `toggle`, held until the socket and the Processing state
    // are in place: a retry cannot take the socket from a worker that
    // `toggle` is starting, and a later `toggle` sees Processing.
    let toggle_lock = lock_toggle()?.ok_or_else(|| {
        tr!(
            "OpenDictate ist gerade beschäftigt. Versuch es gleich nochmal.",
            "OpenDictate is busy right now. Try again in a moment."
        )
    })?;
    let socket = paths::socket_path().map_err(path_error)?;
    let _listener = ipc::bind_socket(&socket).map_err(|error| {
        if error.kind() == io::ErrorKind::AddrInUse {
            tr!(
                "OpenDictate ist bereits beschäftigt.",
                "OpenDictate is already busy."
            )
        } else {
            tr!(
                "OpenDictate konnte nicht nochmal senden.",
                "OpenDictate could not send again."
            )
        }
    })?;
    let _socket_guard = SocketGuard {
        path: socket.clone(),
    };
    let state_guard = state::StateGuard::begin(
        paths::state_path().map_err(path_error)?,
        paths::cancel_path().map_err(path_error)?,
        state::State::Processing,
    )
    .map_err(path_error)?;
    drop(toggle_lock);
    let auth = keyring::recording_auth()?;
    let recovery_dir = paths::recovery_dir().map_err(path_error)?;
    recovery::prune(&recovery_dir, &auth)?;
    let Some((entry, authenticated_bytes)) =
        recovery::newest_authenticated(&recovery_dir, &auth, skipped)?
    else {
        if !skipped && recovery::newest_authenticated(&recovery_dir, &auth, true)?.is_some() {
            return Err(tr!(
                "Gesichert sind nur zu kurze oder stille Aufnahmen. `opendictate retry --skipped` sendet die letzte davon trotzdem.",
                "Only recordings that were too short or silent are kept. `opendictate retry --skipped` sends the last one anyway."
            ));
        }
        return Err(tr!(
            "Keine gesicherte Aufnahme zum Nochmal-Senden.",
            "No kept recording to send again."
        ));
    };
    ensure_not_cancelled(&state_guard)?;
    let saved = settings::Settings::load(&paths::settings_path().map_err(path_error)?)?;
    clear_network_hint();
    let (settings, text, usage_receipt) = recognize_and_translate(
        &authenticated_bytes,
        &saved,
        openai,
        &state_guard,
        true,
        None,
    )?;
    finish_usage(&state_guard, usage_receipt)?;
    state_guard
        .set(state::State::Delivering)
        .map_err(path_error)?;
    clipboard::copy_text(&text)?;
    recovery::delete(&entry)?;
    let status = delivered_status(&settings, true);
    notify::status(&status);
    log_ops("retry-copied");
    println!("{status}");
    Ok(())
}

/// Ends a start that is not used. A recording without audio and without a
/// capture error is removed;
/// one that already holds audio is secured for `retry` like any kept one,
/// and stays where it is if that fails.
fn abort_start(handle: record::RecordingHandle, path: &Path, reason: &str) {
    let Some(complete) = handle.abort() else {
        log_ops(&format!("recording-start-{reason} kept=false"));
        return;
    };
    let preserved = complete && preserve_recording(path, false).is_ok();
    log_ops(&format!(
        "recording-start-{reason} kept=true preserved={preserved}"
    ));
}

/// Reports a recording that ended with an error after it was stopped, such as
/// an unplugged microphone. The audio captured so far is secured for `retry`.
fn keep_interrupted_recording(path: &Path, error: record::StopError) -> String {
    let preservation = if error.complete {
        preserve_recording(path, false).map(|()| true)
    } else {
        Ok(false)
    };
    log_ops(&format!(
        "recording-stop-failed preserved={}",
        preservation == Ok(true)
    ));
    let message = error.message;
    let message = match preservation {
        Ok(true) => tr!(
            "{message} Die Aufnahme ist gesichert; `opendictate retry` sendet sie nochmal.",
            "{message} The recording is kept; `opendictate retry` sends it again."
        ),
        Ok(false) => tr!(
            "{message} Original blieb erhalten.",
            "{message} The original was kept."
        ),
        Err(preservation_error) => tr!(
            "{message} {preservation_error} Original blieb erhalten.",
            "{message} {preservation_error} The original was kept."
        ),
    };
    notify::status(&message);
    message
}

/// Removes kept recordings past the recovery limits after a dictation that
/// needed none, so they do not wait for the next failure. Best effort: the
/// dictation itself is done, and no key is created here.
fn prune_kept_recordings() {
    let Ok(recovery_dir) = paths::recovery_dir() else {
        return;
    };
    if !recovery::has_recordings(&recovery_dir) {
        return;
    }
    let pruned = keyring::recording_auth().and_then(|auth| recovery::prune(&recovery_dir, &auth));
    if pruned.is_err() {
        log_ops("recovery-prune-failed");
    }
}

/// Removes pending audio past the 24-hour limit; its secured copy could not
/// be made, so `retry` would never send it. Best effort.
fn prune_stale_pending() {
    let Ok(pending_dir) = paths::pending_dir() else {
        return;
    };
    let removed = recovery::prune_stale_pending(&pending_dir);
    if removed > 0 {
        log_ops(&format!("pending-pruned files={removed}"));
    }
}

fn preserve_recording(path: &Path, skipped: bool) -> Result<(), String> {
    if !path.exists() {
        return Ok(());
    }
    keyring::ensure_recording_auth()?;
    let auth = keyring::recording_auth()?;
    let recovery_dir = paths::recovery_dir().map_err(path_error)?;
    recovery::preserve(path, &recovery_dir, &auth, skipped)?;
    Ok(())
}

fn ensure_not_cancelled(state_guard: &state::StateGuard) -> Result<(), String> {
    if state_guard.is_cancelled() {
        Err(tr!("Verarbeitung abgebrochen.", "Processing cancelled."))
    } else {
        Ok(())
    }
}

fn restrict_file_parent(path: &Path) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mut perms = fs::metadata(parent).map_err(path_error)?.permissions();
            perms.set_mode(0o700);
            fs::set_permissions(parent, perms).map_err(path_error)?;
        }
    }
    Ok(())
}

fn restrict_file(path: &Path) -> Result<(), String> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let mut perms = fs::metadata(path).map_err(path_error)?.permissions();
        perms.set_mode(0o600);
        fs::set_permissions(path, perms).map_err(path_error)?;
    }
    Ok(())
}

fn log_ops(event: &str) {
    let Ok(path) = paths::worker_log_path() else {
        return;
    };
    let Ok(mut file) = open_operations_log(&path) else {
        return;
    };
    let _ = writeln!(file, "{event}");
}

/// Above this size the operations log moves to `operations.log.1`, replacing
/// the previous one, so at most two bounded files exist.
const OPERATIONS_LOG_LIMIT: u64 = 1_024 * 1_024;

/// Opens the operations log for appending, owner-only (also when an older
/// version created it with a wider mode) and never through a symbolic link.
fn open_operations_log(path: &Path) -> io::Result<File> {
    use std::os::unix::fs::PermissionsExt;

    if fs::symlink_metadata(path).is_ok_and(|metadata| metadata.len() > OPERATIONS_LOG_LIMIT) {
        let mut rotated = path.as_os_str().to_owned();
        rotated.push(".1");
        fs::rename(path, rotated)?;
    }
    let file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?;
    file.set_permissions(fs::Permissions::from_mode(0o600))?;
    Ok(file)
}

fn path_error(error: io::Error) -> String {
    tr!(
        "OpenDictate-Verzeichnis nicht verfügbar: {error}",
        "OpenDictate folder unavailable: {error}"
    )
}

fn cancel_requested() -> &'static str {
    i18n::t(
        "Wird abgebrochen. Die Aufnahme bleibt gesichert.",
        "Cancelling. Your recording is kept.",
    )
}

fn atty_stdin() -> bool {
    io::stdin().is_terminal()
}

struct SocketGuard {
    path: std::path::PathBuf,
}

impl Drop for SocketGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn explicit_recording_edges_are_idempotent() {
        use super::{control_is_noop, Control};
        use crate::state::State;
        for state in [
            State::Idle,
            State::Starting,
            State::Recording,
            State::Processing,
            State::Delivering,
        ] {
            assert_eq!(control_is_noop(Control::Start, state), state != State::Idle);
            assert_eq!(
                control_is_noop(Control::Stop, state),
                state != State::Recording
            );
            assert!(!control_is_noop(Control::Toggle, state));
        }
    }

    #[test]
    fn one_off_openai_settings_do_not_change_the_saved_service() {
        let saved = crate::settings::Settings {
            model: "large-v3".to_string(),
            translation_model: "gpt-local".to_string(),
            server: Some("http://127.0.0.1:8080/v1".to_string()),
            ..crate::settings::Settings::default()
        };
        let before = serde_json::to_vec(&saved).unwrap();
        let request = super::openai_retry_settings(&saved);
        assert_eq!(request.model, crate::settings::DEFAULT_MODEL);
        assert_eq!(
            request.translation_model,
            crate::settings::DEFAULT_TRANSLATION_MODEL
        );
        assert_eq!(serde_json::to_vec(&saved).unwrap(), before);
        assert!(crate::server::Server::openai().sends_api_key());
    }
    use super::*;

    #[test]
    fn unknown_command_is_an_error() {
        let error = run(vec!["nope".to_string()]).unwrap_err();
        assert!(error.contains("Unbekanntes Kommando"));
    }

    #[test]
    fn version_is_a_command() {
        assert!(run(vec!["version".to_string()]).is_ok());
        assert!(run(vec!["--version".to_string()]).is_ok());
    }

    #[test]
    fn operations_log_is_owner_only_and_rotates_once() {
        use std::os::unix::fs::PermissionsExt;

        let dir = test_support::unique_temp_dir("operations-log");
        let log = dir.join("operations.log");
        let rotated = dir.join("operations.log.1");
        fs::write(&log, b"old\n").unwrap();
        fs::set_permissions(&log, fs::Permissions::from_mode(0o644)).unwrap();
        writeln!(open_operations_log(&log).unwrap(), "event").unwrap();
        let mode = fs::metadata(&log).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        assert_eq!(fs::read_to_string(&log).unwrap(), "old\nevent\n");
        assert!(!rotated.exists());

        fs::write(&rotated, b"older").unwrap();
        fs::write(&log, vec![b'x'; OPERATIONS_LOG_LIMIT as usize + 1]).unwrap();
        writeln!(open_operations_log(&log).unwrap(), "fresh").unwrap();
        assert_eq!(fs::read_to_string(&log).unwrap(), "fresh\n");
        assert_eq!(
            fs::metadata(&rotated).unwrap().len(),
            OPERATIONS_LOG_LIMIT + 1
        );
        let mode = fs::metadata(&log).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn operations_log_is_not_opened_through_a_link() {
        let dir = test_support::unique_temp_dir("operations-log-link");
        let target = dir.join("elsewhere");
        fs::write(&target, b"").unwrap();
        std::os::unix::fs::symlink(&target, dir.join("operations.log")).unwrap();
        assert!(open_operations_log(&dir.join("operations.log")).is_err());
        let _ = fs::remove_dir_all(&dir);
    }
}

//! Warm background worker (`opendictate model-daemon`) keeping loaded ONNX
//! models in memory across hotkey dictations, with an automatic idle timeout.
//!
//! Communicates only over `$XDG_RUNTIME_DIR/opendictate/model.sock` (`0700`
//! folder + `SO_PEERCRED` UID verification). Never logs transcripts or audio.

use std::fs;
use std::io::{self, Read, Write};
use std::os::unix::io::AsRawFd;
use std::os::unix::net::{UnixListener, UnixStream};
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::local_engine::LocalModelHost;
use crate::{model_store, path_error, paths, settings, tr};

const IDLE_TIMEOUT: Duration = Duration::from_secs(30 * 60);
const MAX_HEADER_BYTES: usize = 64 * 1024;
const MAX_PAYLOAD_BYTES: usize = 25 * 1024 * 1024;
const REQUEST_READ_TIMEOUT: Duration = Duration::from_secs(10);
const CLIENT_INFERENCE_TIMEOUT: Duration = Duration::from_secs(120);
const STREAM_CHUNK_TIMEOUT: Duration = Duration::from_secs(100);
const STREAM_TAG_PUSH: u8 = 1;
const STREAM_TAG_FINISH: u8 = 2;

#[derive(Debug, Serialize, Deserialize)]
enum Request {
    Ping,
    Warm {
        language: Option<String>,
        target_language: Option<String>,
        #[serde(default)]
        prefer_tinyasr: bool,
    },
    Transcribe {
        language: Option<String>,
        vocabulary: Vec<String>,
    },
    StreamSession {
        language: Option<String>,
        vocabulary: Vec<String>,
    },
    Translate {
        spoken_language: Option<String>,
        target_language: String,
    },
    Shutdown,
}

#[derive(Debug, Serialize, Deserialize)]
struct Response {
    ok: bool,
    text: String,
}

/// Runs the warm local model worker loop until `Shutdown` or `IDLE_TIMEOUT`.
pub fn run_daemon() -> Result<(), String> {
    let socket = paths::model_socket_path().map_err(path_error)?;
    if socket.exists() {
        match UnixStream::connect(&socket) {
            Ok(_) => return Ok(()),
            Err(err)
                if matches!(
                    err.kind(),
                    io::ErrorKind::ConnectionRefused | io::ErrorKind::NotFound
                ) =>
            {
                let _ = fs::remove_file(&socket);
            }
            Err(_) => return Ok(()),
        }
    }
    let listener = match UnixListener::bind(&socket) {
        Ok(l) => l,
        Err(err) if err.kind() == io::ErrorKind::AddrInUse => return Ok(()),
        Err(err) => return Err(path_error(err)),
    };
    listener.set_nonblocking(true).map_err(path_error)?;
    let _guard = UnlinkOnDrop::new(socket);

    let models_root = paths::models_dir().map_err(path_error)?;
    let mut host = LocalModelHost::new(models_root);
    let mut last_used = Instant::now();

    loop {
        match listener.accept() {
            Ok((stream, _)) => {
                last_used = Instant::now();
                if handle_client(stream, &mut host) {
                    break;
                }
            }
            Err(err) if err.kind() == io::ErrorKind::WouldBlock => {
                if last_used.elapsed() >= IDLE_TIMEOUT {
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(_) => {
                std::thread::sleep(Duration::from_millis(50));
            }
        }
    }
    Ok(())
}

/// Stops the warm background worker if it is running (for example before
/// removing model files from disk).
pub fn stop_if_running() {
    let Ok(socket) = paths::model_socket_path() else {
        return;
    };
    if !socket.exists() {
        return;
    }
    let _ = send_raw(&socket, &Request::Shutdown, &[], Duration::from_secs(2));
    let _ = fs::remove_file(&socket);
}

/// Starts warming installed local models in the background when a recording
/// begins, so the model is ready in RAM by the time the user stops speaking.
pub fn warm_in_background(
    language: Option<String>,
    target_language: Option<String>,
    prefer_tinyasr: bool,
) {
    let Ok(models_root) = paths::models_dir() else {
        return;
    };
    if !model_store::is_speech_installed(&models_root)
        && !model_store::is_tinyasr_installed(&models_root)
    {
        return;
    }
    std::thread::spawn(move || {
        let _ = call_or_spawn(
            &Request::Warm {
                language,
                target_language,
                prefer_tinyasr,
            },
            &[],
            Duration::from_secs(30),
        );
    });
}

/// Live streaming client connected to `opendictate model-daemon` over `model.sock`.
/// Streams 16 kHz mono float32 chunks into `TinyAsrLiveSession` during recording
/// so words decode in real time and stop-to-text latency drops to `< 15 ms`.
pub struct LiveStreamClient {
    stream: UnixStream,
}

impl LiveStreamClient {
    pub fn connect(settings: &settings::Settings) -> Result<Self, String> {
        let socket = paths::model_socket_path().map_err(path_error)?;
        if send_raw(&socket, &Request::Ping, &[], Duration::from_millis(300)).is_err() {
            spawn_daemon()?;
            let deadline = Instant::now() + Duration::from_secs(3);
            let mut ready = false;
            while Instant::now() < deadline {
                if send_raw(&socket, &Request::Ping, &[], Duration::from_millis(300)).is_ok() {
                    ready = true;
                    break;
                }
                std::thread::sleep(Duration::from_millis(25));
            }
            if !ready {
                return Err(tr!(
                    "Lokaler Hintergrund-Dienst hat nicht geantwortet.",
                    "Local background worker did not respond."
                ));
            }
        }
        let mut stream = UnixStream::connect(&socket).map_err(|e| e.to_string())?;
        stream
            .set_read_timeout(Some(Duration::from_secs(30)))
            .and_then(|()| stream.set_write_timeout(Some(REQUEST_READ_TIMEOUT)))
            .map_err(|e| e.to_string())?;
        let req = Request::StreamSession {
            language: settings.language.clone(),
            vocabulary: settings.vocabulary.clone(),
        };
        let header = serde_json::to_vec(&req).map_err(|e| e.to_string())?;
        stream
            .write_all(&(header.len() as u32).to_le_bytes())
            .and_then(|()| stream.write_all(&0u32.to_le_bytes()))
            .and_then(|()| stream.write_all(&header))
            .and_then(|()| stream.flush())
            .map_err(|e| e.to_string())?;
        let resp = read_response(&mut stream)?;
        if !resp.ok {
            return Err(resp.text);
        }
        Ok(Self { stream })
    }

    pub fn push_pcm16k(&mut self, samples: &[f32]) -> Result<String, String> {
        if samples.is_empty() {
            return Ok(String::new());
        }
        let byte_len = samples
            .len()
            .checked_mul(4)
            .filter(|&n| n <= MAX_PAYLOAD_BYTES)
            .ok_or_else(|| "Stream chunk too large".to_string())?;
        let mut payload = Vec::with_capacity(1 + 4 + byte_len);
        payload.push(STREAM_TAG_PUSH);
        payload.extend_from_slice(&(byte_len as u32).to_le_bytes());
        for &s in samples {
            payload.extend_from_slice(&s.to_le_bytes());
        }
        self.stream
            .write_all(&payload)
            .and_then(|()| self.stream.flush())
            .map_err(|e| e.to_string())?;
        let resp = read_response(&mut self.stream)?;
        if resp.ok {
            Ok(resp.text)
        } else {
            Err(resp.text)
        }
    }

    pub fn finish(mut self) -> Result<String, String> {
        let mut frame = [0u8; 5];
        frame[0] = STREAM_TAG_FINISH;
        self.stream
            .write_all(&frame)
            .and_then(|()| self.stream.flush())
            .map_err(|e| e.to_string())?;
        let resp = read_response(&mut self.stream)?;
        if resp.ok {
            Ok(resp.text)
        } else {
            Err(resp.text)
        }
    }
}

/// Transcribes `wav_bytes` locally via the warm background worker, falling back
/// to in-process execution if the socket cannot be started.
pub fn transcribe_bytes(wav_bytes: &[u8], settings: &settings::Settings) -> Result<String, String> {
    let req = Request::Transcribe {
        language: settings.language.clone(),
        vocabulary: settings.vocabulary.clone(),
    };
    match call_or_spawn(&req, wav_bytes, CLIENT_INFERENCE_TIMEOUT) {
        Ok(resp) if resp.ok => Ok(resp.text),
        Ok(resp) => Err(resp.text),
        Err(_) => {
            let models_root = paths::models_dir().map_err(path_error)?;
            let mut host = LocalModelHost::new(models_root);
            host.transcribe_wav(wav_bytes, settings)
        }
    }
}

/// Translates `text` locally via the warm background worker, falling back to
/// in-process execution if the socket cannot be started.
pub fn translate(
    text: &str,
    spoken_language: Option<&str>,
    target_language: &str,
) -> Result<String, String> {
    let req = Request::Translate {
        spoken_language: spoken_language.map(str::to_string),
        target_language: target_language.to_string(),
    };
    match call_or_spawn(&req, text.as_bytes(), CLIENT_INFERENCE_TIMEOUT) {
        Ok(resp) if resp.ok => Ok(resp.text),
        Ok(resp) => Err(resp.text),
        Err(_) => {
            let models_root = paths::models_dir().map_err(path_error)?;
            let mut host = LocalModelHost::new(models_root);
            host.translate(text, spoken_language, target_language)
        }
    }
}

fn call_or_spawn(request: &Request, payload: &[u8], timeout: Duration) -> Result<Response, String> {
    let socket = paths::model_socket_path().map_err(path_error)?;
    if let Ok(resp) = send_raw(&socket, request, payload, timeout) {
        return Ok(resp);
    }
    spawn_daemon()?;
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        if send_raw(&socket, &Request::Ping, &[], Duration::from_millis(300)).is_ok() {
            return send_raw(&socket, request, payload, timeout);
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    Err(tr!(
        "Lokaler Hintergrund-Dienst hat nicht geantwortet.",
        "Local background worker did not respond."
    ))
}

fn spawn_daemon() -> Result<(), String> {
    let exe = std::env::current_exe()
        .map_err(|_| tr!("Programmdatei nicht gefunden.", "Program file not found."))?;
    let mut cmd = Command::new(exe);
    cmd.arg("model-daemon")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .env_remove("OPENAI_API_KEY")
        .env_remove("OPENDICTATE_API_KEY")
        .process_group(0);
    cmd.spawn().map(|_| ()).map_err(|_| {
        tr!(
            "Lokaler Dienst konnte nicht starten.",
            "Local worker could not start."
        )
    })
}

/// Handles one client; returns `true` when `Shutdown` was requested.
fn handle_client(mut stream: UnixStream, host: &mut LocalModelHost) -> bool {
    if check_same_uid(&stream).is_err()
        || stream.set_nonblocking(false).is_err()
        || stream.set_read_timeout(Some(REQUEST_READ_TIMEOUT)).is_err()
        || stream
            .set_write_timeout(Some(REQUEST_READ_TIMEOUT))
            .is_err()
    {
        return false;
    }
    let Ok((req, payload)) = read_frame(&mut stream) else {
        return false;
    };
    let mut should_exit = false;
    let response = match req {
        Request::Ping => Response {
            ok: true,
            text: "pong".to_string(),
        },
        Request::Shutdown => {
            should_exit = true;
            Response {
                ok: true,
                text: "bye".to_string(),
            }
        }
        Request::Warm {
            language,
            target_language,
            prefer_tinyasr,
        } => match host.warm(
            language.as_deref(),
            target_language.as_deref(),
            prefer_tinyasr,
        ) {
            Ok(()) => Response {
                ok: true,
                text: String::new(),
            },
            Err(err) => Response {
                ok: false,
                text: err,
            },
        },
        Request::StreamSession {
            language,
            vocabulary,
        } => {
            handle_stream_session(&mut stream, host, language.as_deref(), &vocabulary);
            return false;
        }
        Request::Transcribe {
            language,
            vocabulary,
        } => {
            let req_settings = settings::Settings {
                language,
                vocabulary,
                ..settings::Settings::default()
            };
            match host.transcribe_wav(&payload, &req_settings) {
                Ok(text) => Response { ok: true, text },
                Err(err) => Response {
                    ok: false,
                    text: err,
                },
            }
        }
        Request::Translate {
            spoken_language,
            target_language,
        } => {
            let input = String::from_utf8_lossy(&payload);
            match host.translate(&input, spoken_language.as_deref(), &target_language) {
                Ok(text) => Response { ok: true, text },
                Err(err) => Response {
                    ok: false,
                    text: err,
                },
            }
        }
    };
    let _ = write_response(&mut stream, &response);
    should_exit
}

fn check_same_uid(stream: &UnixStream) -> io::Result<()> {
    let mut credentials = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut length = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: `stream` stays open and `credentials` is a valid writable `ucred`.
    let rc = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut credentials as *mut libc::ucred).cast(),
            &mut length,
        )
    };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: `geteuid` has no preconditions.
    if credentials.uid != unsafe { libc::geteuid() } {
        return Err(io::Error::from(io::ErrorKind::PermissionDenied));
    }
    Ok(())
}

fn send_raw(
    socket: &Path,
    request: &Request,
    payload: &[u8],
    timeout: Duration,
) -> Result<Response, String> {
    let header = serde_json::to_vec(request).map_err(|e| e.to_string())?;
    if header.len() > MAX_HEADER_BYTES || payload.len() > MAX_PAYLOAD_BYTES {
        return Err("IPC payload exceeds limit".to_string());
    }
    let mut stream = UnixStream::connect(socket).map_err(|e| e.to_string())?;
    stream
        .set_read_timeout(Some(timeout))
        .and_then(|()| stream.set_write_timeout(Some(REQUEST_READ_TIMEOUT)))
        .map_err(|e| e.to_string())?;

    stream
        .write_all(&(header.len() as u32).to_le_bytes())
        .and_then(|()| stream.write_all(&(payload.len() as u32).to_le_bytes()))
        .and_then(|()| stream.write_all(&header))
        .and_then(|()| stream.write_all(payload))
        .and_then(|()| stream.flush())
        .map_err(|e| e.to_string())?;

    read_response(&mut stream)
}

fn read_response(stream: &mut UnixStream) -> Result<Response, String> {
    let mut len_buf = [0u8; 4];
    stream.read_exact(&mut len_buf).map_err(|e| e.to_string())?;
    let resp_len = u32::from_le_bytes(len_buf) as usize;
    if resp_len > MAX_PAYLOAD_BYTES {
        return Err("IPC response exceeds limit".to_string());
    }
    let mut resp_buf = vec![0u8; resp_len];
    stream
        .read_exact(&mut resp_buf)
        .map_err(|e| e.to_string())?;
    serde_json::from_slice(&resp_buf).map_err(|e| e.to_string())
}

fn handle_stream_session(
    stream: &mut UnixStream,
    host: &mut LocalModelHost,
    language: Option<&str>,
    vocabulary: &[String],
) {
    let engine = match host.ensure_tinyasr_engine() {
        Ok(engine) => engine,
        Err(err) => {
            let _ = write_response(
                stream,
                &Response {
                    ok: false,
                    text: err,
                },
            );
            return;
        }
    };
    let mut live = match engine.start_live_session(language, vocabulary) {
        Ok(session) => session,
        Err(err) => {
            let _ = write_response(
                stream,
                &Response {
                    ok: false,
                    text: err,
                },
            );
            return;
        }
    };
    if write_response(
        stream,
        &Response {
            ok: true,
            text: String::new(),
        },
    )
    .is_err()
    {
        return;
    }
    let _ = stream.set_read_timeout(Some(STREAM_CHUNK_TIMEOUT));
    loop {
        let mut head = [0u8; 5];
        if stream.read_exact(&mut head).is_err() {
            break;
        }
        let tag = head[0];
        let byte_len = u32::from_le_bytes([head[1], head[2], head[3], head[4]]) as usize;
        if byte_len > MAX_PAYLOAD_BYTES || byte_len % 4 != 0 {
            break;
        }
        let mut buf = vec![0u8; byte_len];
        if byte_len > 0 && stream.read_exact(&mut buf).is_err() {
            break;
        }
        match tag {
            STREAM_TAG_PUSH => {
                let mut samples = Vec::with_capacity(byte_len / 4);
                for &chunk in buf.as_chunks::<4>().0 {
                    samples.push(f32::from_le_bytes(chunk));
                }
                let upd = live.push_pcm16k(&samples);
                if write_response(
                    stream,
                    &Response {
                        ok: true,
                        text: upd.preview,
                    },
                )
                .is_err()
                {
                    break;
                }
            }
            STREAM_TAG_FINISH => {
                let raw = live.finish();
                let cleaned = LocalModelHost::postprocess_transcript(&raw, language, vocabulary);
                let _ = write_response(
                    stream,
                    &Response {
                        ok: true,
                        text: cleaned,
                    },
                );
                break;
            }
            _ => break,
        }
    }
}

fn read_frame(stream: &mut UnixStream) -> io::Result<(Request, Vec<u8>)> {
    let mut lens = [0u8; 8];
    stream.read_exact(&mut lens)?;
    let header_len = u32::from_le_bytes([lens[0], lens[1], lens[2], lens[3]]) as usize;
    let payload_len = u32::from_le_bytes([lens[4], lens[5], lens[6], lens[7]]) as usize;
    if header_len > MAX_HEADER_BYTES || payload_len > MAX_PAYLOAD_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "frame too large",
        ));
    }
    let mut header_buf = vec![0u8; header_len];
    stream.read_exact(&mut header_buf)?;
    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        stream.read_exact(&mut payload)?;
    }
    let req: Request = serde_json::from_slice(&header_buf)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    Ok((req, payload))
}

fn write_response(stream: &mut UnixStream, response: &Response) -> io::Result<()> {
    let body =
        serde_json::to_vec(response).map_err(|e| io::Error::new(io::ErrorKind::InvalidData, e))?;
    stream.write_all(&(body.len() as u32).to_le_bytes())?;
    stream.write_all(&body)?;
    stream.flush()
}

struct UnlinkOnDrop {
    path: std::path::PathBuf,
    inode: Option<u64>,
}

impl UnlinkOnDrop {
    fn new(path: std::path::PathBuf) -> Self {
        use std::os::unix::fs::MetadataExt;
        let inode = fs::symlink_metadata(&path).ok().map(|m| m.ino());
        Self { path, inode }
    }
}

impl Drop for UnlinkOnDrop {
    fn drop(&mut self) {
        use std::os::unix::fs::MetadataExt;
        if let Some(expected) = self.inode {
            if fs::symlink_metadata(&self.path)
                .ok()
                .is_some_and(|m| m.ino() == expected)
            {
                let _ = fs::remove_file(&self.path);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::MetadataExt;

    #[test]
    fn second_daemon_start_does_not_unlink_busy_daemon_socket() {
        let dir = crate::test_support::unique_temp_dir("daemon-busy");
        let run_dir = dir.join("run");
        let data_dir = dir.join("data");
        let _env = crate::test_support::Environment::new(&[
            ("XDG_RUNTIME_DIR", Some(run_dir.as_os_str())),
            ("XDG_DATA_HOME", Some(data_dir.as_os_str())),
        ]);
        let socket = paths::model_socket_path().unwrap();
        let busy_listener = UnixListener::bind(&socket).unwrap();
        let original_inode = fs::symlink_metadata(&socket).unwrap().ino();

        let second = std::thread::spawn(run_daemon);
        let deadline = Instant::now() + Duration::from_millis(800);
        while !second.is_finished() && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(20));
        }
        let finished_without_stealing = second.is_finished();
        if !finished_without_stealing {
            let _ = send_raw(&socket, &Request::Shutdown, &[], Duration::from_secs(1));
        }
        second.join().unwrap().unwrap();

        let current_inode = fs::symlink_metadata(&socket).ok().map(|m| m.ino());
        assert!(
            finished_without_stealing && current_inode == Some(original_inode),
            "busy daemon socket was stolen or unlinked (finished={finished_without_stealing}, current_inode={current_inode:?}, expected={original_inode})"
        );
        drop(busy_listener);
        let _ = fs::remove_dir_all(&dir);
    }
}

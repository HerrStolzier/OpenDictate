using System;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Threading;
using OpenDictate.Core;
using OpenDictate.Provider;
using OpenDictate.Windows;
using TriggerAction = OpenDictate.Core.TriggerAction;

namespace OpenDictate.App;

// Wires the shortcut, the microphone, the protected recovery copy, the
// provider and the paste into one dictation at a time. Everything here runs
// on the UI thread; the hook thread only posts key events to it.
internal sealed class DictationController : IDisposable
{
    private static readonly string LocalRoot = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "OpenDictate");
    internal static readonly string RecordingRoot = Path.Combine(LocalRoot, "Recordings");
    private static readonly string RecoveryRoot = Path.Combine(LocalRoot, "Recovery");
    // Shorter audio holds no dictation; it is kept, never uploaded.
    private const int MinimumAudioBytes = PcmJournal.SampleRate * 2 / 2;

    private readonly Dispatcher dispatcher;
    private readonly DictationFlow flow = new();
    private readonly TriggerControl trigger = new();
    private readonly IndicatorWindow indicator = new();
    private readonly DispatcherTimer clock = new() { Interval = TimeSpan.FromMilliseconds(200) };
    private readonly Stopwatch elapsed = new();
    private readonly CancellationTokenSource shutdown = new();
    private readonly KeyboardHook hook;
    private ShortcutGesture gesture;
    private AudioSession? audio;
    private Task operation = Task.CompletedTask;
    private Guid? retryable;
    private bool closing;

    internal DictationController(Dispatcher dispatcher, ShortcutKey key, TriggerMode mode)
    {
        this.dispatcher = dispatcher;
        gesture = NewGesture(key, mode);
        indicator.RetryRequested += () => { if (retryable is { } id) Retry(id); };
        clock.Tick += (_, _) =>
        {
            if (audio is { } current) indicator.UpdateLine(IndicatorText.Detail(IndicatorPhase.Listening, elapsed.Elapsed), current.Peak);
        };
        hook = new KeyboardHook((virtualKey, down, time) =>
            dispatcher.BeginInvoke(DispatcherPriority.Input, () => OnKey(virtualKey, down, time)));
    }

    internal Task<bool> ShortcutReady => hook.Ready;
    internal string? LastText { get; private set; }
    internal bool IsRecording => audio is not null;
    internal bool IsBusy => flow.IsBusy;
    // Set while the settings window is in front: gestures only show there,
    // unless a recording is running.
    internal Action<ShortcutGestureKind>? GestureTest { get; set; }
    internal event Action? StateChanged;
    internal event Action? SettingsNeeded;

    internal static RecoveryStore OpenRecovery() => new(RecoveryRoot);

    // Plaintext journals left by a crash or a failed seal go after 24 hours,
    // like every kept recording. Runs off the UI thread at startup.
    internal static void RemoveExpiredJournals()
    {
        try { ProtectedJournal.RemoveExpired(RecordingRoot, DateTimeOffset.UtcNow); }
        catch (Exception) { /* Kept; tried again at the next start. */ }
    }

    private static ShortcutGesture NewGesture(ShortcutKey key, TriggerMode mode) => new(key, mode, Native.IsDown);

    // Called only after the new choice was saved, so a failed save keeps the
    // working shortcut and the stored preference together.
    internal void UseShortcut(ShortcutKey key, TriggerMode mode)
    {
        if (gesture.Key == key && gesture.Mode == mode) return;
        gesture = NewGesture(key, mode);
        trigger.Reset();
    }

    private void OnKey(int virtualKey, bool down, long time)
    {
        if (closing) return;
        Apply(gesture, down ? gesture.KeyDown(virtualKey, time) : gesture.KeyUp(virtualKey, time));
    }

    private void Apply(ShortcutGesture owner, ShortcutStep step)
    {
        if (!ReferenceEquals(owner, gesture) || closing) return;
        if (step.MaskStartMenu) Native.MaskStartMenu();
        if (step.HoldDeadline is { } id)
        {
            var timer = new DispatcherTimer(DispatcherPriority.Input, dispatcher) { Interval = ShortcutGesture.HoldThreshold };
            timer.Tick += (_, _) => { timer.Stop(); Apply(owner, owner.HoldDeadlineReached(id)); };
            timer.Start();
        }
        if (step.Gesture is not { } kind) return;
        // A running recording keeps its stop and cancel gestures.
        if (GestureTest is { } test && !IsRecording) { test(kind); return; }
        switch (trigger.Handle(kind, IsRecording, IsBusy))
        {
            case TriggerAction.Start: Start(Native.ForegroundTarget()); break;
            case TriggerAction.Stop: audio?.Stop(); break;
            case TriggerAction.CancelKeepingAudio: flow.Cancel(); break;
        }
    }

    // From the tray menu: the front window is the taskbar, so the text only
    // goes to the clipboard.
    internal void ToggleFromMenu()
    {
        if (IsRecording) audio?.Stop();
        else if (!IsBusy) Start(null);
    }

    private (DictationSettings Settings, ProviderServer Server, string? Key)? Prepare()
    {
        DictationSettings settings;
        ProviderServer server;
        try
        {
            (settings, server) = SettingsFile.Load(SettingsFile.DefaultPath).ForDictation();
            if (!settings.UsesOnDevicePc)
                DictationSettings.ValidateModelFor(settings.Model, server);
        }
        catch (UserFacingException error) { Oops(error.Message); return null; }
        if (settings.UsesOnDevicePc && !TinyAsrNativeEngine.IsModelInstalled)
        {
            Oops(UiText.T(
                "Das lokale Sprachmodell (TinyASR DACH · 31 MB) fehlt auf diesem PC. Wähl in den Einstellungen OpenAI oder einen eigenen Server.",
                "The local speech model (TinyASR DACH · 31 MB) is missing on this PC. Choose OpenAI or a custom server in Settings."));
            SettingsNeeded?.Invoke();
            return null;
        }
        string? key = null;
        bool needsKey = settings.UsesOnDevicePc
            ? settings.TargetLanguage is not null && server.SendsApiKey
            : server.SendsApiKey;
        // Local TinyASR and servers on this computer get no key and need none.
        if (needsKey)
        {
            try { key = new CredentialStore().Read(); }
            catch (Exception) { Oops(UiText.T("Die Windows-Anmeldeinformationsverwaltung ist nicht erreichbar.", "Windows Credential Manager is not available.")); return null; }
            if (string.IsNullOrWhiteSpace(key))
            {
                Oops(UiText.T("Noch kein API-Schlüssel. Richte ihn in den Einstellungen ein.", "No API key yet. Set it up in the settings."));
                SettingsNeeded?.Invoke();
                return null;
            }
        }
        return (settings, server, key);
    }

    private void Start(WindowTarget? target)
    {
        if (closing || IsBusy || Prepare() is not { } prepared) return;
        RecoveryStore store;
        try { store = OpenRecovery(); }
        catch (Exception) { Oops(UiText.T("OpenDictate kann Aufnahmen gerade nicht sicher speichern. Darum wurde nichts aufgenommen.", "OpenDictate cannot store recordings safely right now, so nothing was recorded.")); return; }
        indicator.Anchor = target?.Window ?? 0;
        operation = RunAsync(prepared.Settings, prepared.Server, prepared.Key, store, target);
    }

    private async Task RunAsync(DictationSettings settings, ProviderServer server, string? key, RecoveryStore store, WindowTarget? target)
    {
        Guid? saved = null;
        var clipboard = ClipboardPaste.Result.ClipboardOnly;
        bool tooShort = false, interrupted = false;
        retryable = null;
        var result = await flow.RunAsync(async token =>
        {
            // Runs synchronously up to the first await, so the microphone is
            // on before the gesture that started it returns.
            AudioSession? current = null;
            try { current = new AudioSession(RecordingRoot); current.Start(); }
            catch (Exception)
            {
                if (current is not null) RemoveSilentJournal(current.Journal);
                throw new UserFacingException(MicrophoneMessage);
            }
            audio = current;
            elapsed.Restart(); clock.Start();
            indicator.Show(IndicatorPhase.Listening, IndicatorText.Detail(IndicatorPhase.Listening));
            StateChanged?.Invoke();
            try
            {
                using (token.Register(current.Stop)) await current.Completion;
            }
            // Released before the first samples arrived: nothing was recorded.
            catch (Exception) when (current.Journal.BytesWritten == 0)
            {
                RemoveSilentJournal(current.Journal);
                token.ThrowIfCancellationRequested();
                tooShort = true;
                throw new UserFacingException(TooShortMessage);
            }
            // A lost microphone ends the recording early. What arrived is sealed
            // like any recording, so it is encrypted, can be sent again and
            // goes after 24 hours instead of staying in the recordings folder.
            catch (Exception) { interrupted = true; }
            finally { audio = null; clock.Stop(); elapsed.Stop(); StateChanged?.Invoke(); }
            if (!token.IsCancellationRequested && !interrupted)
                indicator.Show(IndicatorPhase.Writing, IndicatorText.Detail(IndicatorPhase.Writing, translating: settings.TargetLanguage is not null));
            RecoveredRecording recording;
            // A cancelled dictation is sealed too: cancelling keeps the audio.
            // An interrupted capture never wrote its WAV; it is exported from the
            // raw original here, which stays if that fails.
            try
            {
                recording = await Task.Run(() =>
                {
                    if (interrupted && !File.Exists(current.Journal.WavePath)) current.Journal.ExportWave();
                    return ProtectedJournal.Seal(current.Journal, store);
                });
            }
            catch (Exception)
            {
                throw new UserFacingException(UiText.T(
                    "Die Aufnahme ließ sich nicht verschlüsselt sichern. Das Original liegt 24 Stunden im Aufnahmeordner.",
                    "The recording could not be saved encrypted. The original stays in the recordings folder for 24 hours."));
            }
            saved = recording.Entry.Id;
            RemoveEmptyJournal(current.Journal);
            token.ThrowIfCancellationRequested();
            // Kept for 24 hours like every recording, but never sent; a
            // resend refuses it as well.
            if (recording.Wave.Length - 44 < MinimumAudioBytes) { tooShort = true; throw new UserFacingException(TooShortMessage); }
            if (interrupted)
                throw new UserFacingException(UiText.T("Die Aufnahme wurde unterbrochen.", "The recording was interrupted."));
            return recording.Wave;
        }, (wave, token) => TranscribeAsync(server, wave, key, settings, token), async (text, _) =>
        {
            LastText = text;
            clipboard = await ClipboardPaste.DeliverAsync(text, target, settings.AutoInsert);
            return clipboard switch
            {
                ClipboardPaste.Result.Pasted => TextDelivery.Completed,
                ClipboardPaste.Result.PasteUncertain => TextDelivery.Uncertain,
                _ => TextDelivery.Rejected,
            };
        }, shutdown.Token);
        Finish(result, saved, clipboard, canResend: !tooShort);
    }

    private static async Task<string> TranscribeAsync(ProviderServer server, ReadOnlyMemory<byte> wave, string? key, DictationSettings settings, CancellationToken token)
    {
        using var provider = new ProviderSession(server);
        return await provider.ProcessAsync(wave, key, settings, token);
    }

    private void Finish(DictationResult result, Guid? saved, ClipboardPaste.Result clipboard, bool canResend = true)
    {
        StateChanged?.Invoke();
        if (closing) return;
        if (result.Outcome == DictationOutcome.ManualDelivery && clipboard == ClipboardPaste.Result.ClipboardUnavailable)
        {
            Oops(UiText.T("Die Zwischenablage war belegt. Der Text liegt unter „Letzten Text kopieren“ im Symbol.",
                "The clipboard was busy. The text is under “Copy last text” in the tray icon."));
            return;
        }
        var ending = IndicatorText.Ending(result, saved is not null);
        if (ending is not { } shown) { indicator.Show(IndicatorPhase.Closed, ""); return; }
        // A failure keeps its recording one click away from a resend.
        retryable = canResend && shown.Phase == IndicatorPhase.Oops && result.Outcome is DictationOutcome.Failed or DictationOutcome.EmptyResponse ? saved : null;
        indicator.Show(shown.Phase, shown.Phase == IndicatorPhase.Oops ? shown.Reason : IndicatorText.Detail(shown.Phase), retryable is not null);
    }

    // After a resend confirmation: the stored recording goes out once more,
    // and the text only reaches the clipboard, never an automatic paste.
    internal void Retry(Guid id)
    {
        // Settings, server and key are checked first, so the question names
        // where the recording really goes.
        if (closing || IsBusy || Prepare() is not { } prepared) return;
        string prompt;
        if (prepared.Settings.UsesOnDevicePc && prepared.Settings.TargetLanguage is null)
        {
            prompt = UiText.T(
                "Diese Aufnahme nochmal lokal auf diesem PC (TinyASR DACH · 31 MB) erkennen?",
                "Transcribe this recording locally on this PC (TinyASR DACH · 31 MB) again?");
        }
        else
        {
            string where = prepared.Settings.UsesOnDevicePc
                ? UiText.T("diesem PC (mit OpenAI-Übersetzung)", "this PC (with OpenAI translation)")
                : prepared.Server.IsCustom
                    ? UiText.T($"den eigenen Server ({prepared.Server.Host})", $"your server ({prepared.Server.Host})")
                    : "OpenAI";
            prompt = UiText.T(
                $"Diese Aufnahme nochmal an {where} senden? OpenAI rechnet jedes Senden ab.",
                $"Send this recording to {where} again? OpenAI bills every send.");
        }
        var answer = MessageBox.Show(
            prompt,
            "OpenDictate", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (answer != MessageBoxResult.Yes || IsBusy) return;
        indicator.Anchor = 0;
        operation = RetryAsync(id, prepared.Settings, prepared.Server, prepared.Key);
    }

    private async Task RetryAsync(Guid id, DictationSettings settings, ProviderServer server, string? key)
    {
        var clipboard = ClipboardPaste.Result.ClipboardOnly;
        bool readable = false, tooShort = false;
        retryable = null;
        var result = await flow.RunAsync(async token =>
        {
            indicator.Show(IndicatorPhase.Writing, IndicatorText.Detail(IndicatorPhase.Writing, translating: settings.TargetLanguage is not null));
            StateChanged?.Invoke();
            try
            {
                byte[] wave = (await Task.Run(() => OpenRecovery().Read(id), token)).Wave;
                readable = true;
                if (wave.Length - 44 < MinimumAudioBytes) { tooShort = true; throw new UserFacingException(TooShortMessage); }
                return wave;
            }
            catch (UserFacingException) { throw; }
            catch (Exception error) when (error is not OperationCanceledException)
            { throw new UserFacingException(UiText.T("Diese Aufnahme ist abgelaufen oder nicht mehr lesbar.", "This recording has expired or can no longer be read.")); }
        }, (wave, token) => TranscribeAsync(server, wave, key, settings, token), async (text, _) =>
        {
            LastText = text;
            clipboard = await ClipboardPaste.DeliverAsync(text, null, autoInsert: false);
            return TextDelivery.Rejected;
        }, shutdown.Token);
        Finish(result, readable ? id : null, clipboard, canResend: !tooShort);
    }

    // Sealing removed the journal's audio; its format note and folder are
    // all that is left of this operation's own journal.
    private static void RemoveEmptyJournal(PcmJournal journal)
    {
        try
        {
            File.Delete(Path.Combine(journal.DirectoryPath, PcmJournal.FormatFileName));
            Directory.Delete(journal.DirectoryPath, recursive: false);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }
    }

    // A journal of this operation that never received a sample holds no
    // audio: an empty audio.pcm next to its format note.
    private static void RemoveSilentJournal(PcmJournal journal)
    {
        try
        {
            journal.Close();
            if (journal.BytesWritten != 0 || File.Exists(journal.WavePath) || new FileInfo(journal.RawPath).Length != 0) return;
            File.Delete(journal.RawPath);
            RemoveEmptyJournal(journal);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }
    }

    private string TooShortMessage => gesture.Mode == TriggerMode.Tap
        ? UiText.T("Zu kurz. Tipp das Kürzel an, sprich und tipp es dann nochmal an.", "Too short. Tap the shortcut, speak, then tap it again.")
        : UiText.T("Zu kurz. Halte das Kürzel, solange du sprichst.", "Too short. Hold the shortcut while you speak.");

    private static string MicrophoneMessage => UiText.T(
        "Kein Mikrofon verfügbar. Erlaube Desktop-Apps den Zugriff unter Einstellungen → Datenschutz und Sicherheit → Mikrofon und prüf, ob das Mikrofon angeschlossen ist.",
        "No microphone available. Allow desktop apps access under Settings → Privacy & security → Microphone and check that the microphone is connected.");

    internal void Oops(string reason)
    {
        if (closing) return;
        retryable = null;
        indicator.Show(IndicatorPhase.Oops, reason);
    }

    internal async Task ShutdownAsync()
    {
        if (closing) return;
        closing = true;
        flow.Cancel();
        audio?.Stop();
        shutdown.Cancel();
        try { await operation; } catch (Exception) { /* The recording stays on disk. */ }
        clock.Stop();
        indicator.Close();
    }

    public void Dispose()
    {
        hook.Dispose();
        shutdown.Dispose();
    }
}

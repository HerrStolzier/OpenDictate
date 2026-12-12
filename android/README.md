# OpenDictate für Android

**TL;DR**
- Deutsche QWERTZ-Systemtastatur mit 100 % lokalem Diktat (Parakeet INT8 über ONNX Runtime) — ohne Cloud, ohne Account und ohne API-Key.
- Schnelle Canvas-Tastaturfläche mit Dauer-/Wisch-Löschen, Leertasten-Cursor, Zwei-Daumen-Überlappung, Doppel-Leertaste (`. `), Langdruck-Zahlen/Satzzeichen/Akzenten, Wisch-Tippen, adaptivem Tippen lernen, Einhand-Modus, Emoji-Suche, Android-Autofill-Leiste und lokaler Zwischenablage (60 Min., nur im Arbeitsspeicher).
- Einmal bauen & prüfen mit `gradle -p android testDebugUnitTest assembleDebug assembleDebugAndroidTest` oder komplett am echten Android-Gerät mit `bash scripts/e2e-android-keyboard.sh`.

## Voraussetzungen

- Android 10 (API 29) oder neuer, empfohlen `arm64-v8a` (z. B. Pixel 11 Pro XL)
- JDK 17+, Android SDK 35 und Gradle 8.8+

## Bauen & testen

```bash
ANDROID_HOME=/opt/android-sdk gradle -p android testDebugUnitTest assembleDebug assembleDebugAndroidTest
```

Für die komplette End-to-End-Prüfung am verbundenen Android-Gerät (50-Fälle-DACH-Replay-Benchmark, Latenzgrenze, `KeyboardE2ETest`, Rand-Prüfung, `gfxinfo`-Frame-Timing und Screenshots):

```bash
bash scripts/e2e-android-keyboard.sh
```

Die fertige APK liegt danach unter `android/app/build/outputs/apk/debug/app-debug.apk`. Die deutschen Wort- und Bigrammlisten (`ios/Keyboard/wortschatz-de*.txt`), die Emoji-Tafel (`ios/Keyboard/emoji.txt`) sowie das Modell-Manifest (`fixtures/local-models/manifest.json`) werden beim Build automatisch eingebunden — ohne Duplikate im Repository.

## Auf deinem Android-Gerät installieren

1. USB-Debugging auf dem Handy einschalten und per USB verbinden.
2. APK installieren:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

3. **OpenDictate** öffnen und den drei Schritten folgen:
   - Mikrofon erlauben
   - Deutsches Sprachmodell laden (~665 MB, wird mit SHA-256 gegen das Manifest geprüft)
   - Tastatur in den Android-Systemeinstellungen aktivieren und auswählen

## Datenschutz & Offline-Regeln

- Die Tastatur (`OpenDictateImeService`) macht niemals Netzwerkanfragen.
- Nur dein ausdrücklicher Tipp auf „Sprachmodell laden“ in der Begleit-App lädt die ONNX-Modelldateien einmalig herunter.
- Missglückte Aufnahmen liegen begrenzt lokal zur Rettung (maximal 5 neueste, automatisch nach 24 Stunden gelöscht). Logs enthalten weder Transkripte noch Audio.
- In Passwort-, OTP- und Kreditkartenfeldern bleiben Autokorrektur und Sprachmodell automatisch aus.

## Eigenes DACH-Tipp-Sprachmodell (`OpenDictate-DE-38M`) einhängen

Sobald das auf den Sparks trainierte `opendictate_typing_lm_int8.onnx` fertig exportiert ist, lädt `OnnxTypingLanguageModel` es automatisch aus dem App-Ordner (`files/models/dach-typing-lm-v1/opendictate_typing_lm_int8.onnx` + `vocab.tsv`) — ohne Änderung an Tastatur oder UI.

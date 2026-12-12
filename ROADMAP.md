# OpenDictate Roadmap

Stand: 9. Dezember 2026.

Diese Datei ist die **einzige laufende Feature- und Plattform-To-do-Liste** (schlank
gehalten seit der Doku-Diät vom 2. Dezember 2026). Sie hält je Plattform nur den
aktuellen Stand und die nächsten konkreten Schritte fest. Sie setzt keinen Termin und
erteilt keine technische, Kosten-, Test- oder Veröffentlichungsfreigabe.

Zuständigkeiten: [PROJECT.md](PROJECT.md) hält Produkt, Preismodell und Entscheidungen
fest; [docs/remaining-acceptance.md](docs/remaining-acceptance.md) die belegten Stände
mit Nachweisen; [CHECKS.md](CHECKS.md) die Prüfwege.

## Grundsätze

- **DACH-Fokus & Lokal-first (2. Dezember 2026):** Primärer Zielmarkt ist der
  DACH-Raum. Künftige Entwicklung, Onboarding und neue Plattformen laufen rein
  lokal (Spracherkennung **und** Übersetzung offline, ohne API-Schlüssel);
  bestehende OpenAI-/Eigener-Server-Pfade in macOS und Linux bleiben vorerst
  unauffällig unter *Erweitert* erhalten, werden aber nicht weiter ausgebaut.
- **Fünf Tracks parallel (2. Dezember 2026):** Alle fünf Plattformen laufen weiter
  parallel. Weil Basti persönlich auf Linux und Android wechselt, werden diese beiden
  Tracks aktiv vorangetrieben; das Apple-Ökosystem (macOS, iOS) bleibt wegen der
  großen Nutzerbasis gleichwertig relevant.
- **Erst echtes Beta-Feedback, dann Name und Firma (2. Dezember 2026):** Erst echte
  Rückmeldungen fremder Beta-Nutzer prüfen, bevor neuer Name, Markenanwalt,
  Firmengründung und Bezahlweg geklärt werden.
- **Schlanke Doku (2. Dezember 2026):** Keine neuen langen Planungsdokumente mehr;
  hier stehen nur aktuelle nächste Schritte.
- **Einzelfall-Live-Tests übernehmen Beta-Nutzer:** Wir prüfen selbst den Kernweg
  (Installation + ein echtes Diktat); Randfälle stehen als bekannte Grenzen in der
  jeweiligen Anleitung.
- **Jede Veröffentlichung und jede Ankündigung braucht Bastis ausdrückliches Go.**

## Track macOS

**Stand:** Öffentliche Beta [`v0.1.0-beta.12`](https://github.com/HerrStolzier/OpenDictate/releases/tag/v0.1.0-beta.12)
(Build 12, 12. Oktober: eigener Server inkl. lokalem whisper.cpp, neue Diktatanzeige
mit Blink, Übersetzung, Einzeltasten-Kürzel). Auf `main` liegen zusätzlich für den
nächsten Build: Dienst-Auswahl (`OpenAI` / `Eigener Server`) mit „Mit OpenAI senden“,
lokale Apple-Übersetzung (ab macOS 26) und deutsche Uhrzeiten/Zahlen ab 13 als Ziffern.

**Nächste Schritte:**

1. Build 13 bauen, notarisieren und die neuen Punkte (Dienst-Auswahl, lokale
   Übersetzung, Zahlen als Ziffern) einmal live am Mac abnehmen; Veröffentlichung nur
   mit Bastis Go.
2. Ein-Klick-Lokalmodell in der App (Stufe 2, ohne Terminal-Server und ohne
   API-Schlüssel): unser eigenes `Parakeet-DACH` (Apple Core ML / FluidAudio,
   identisch zum iPhone-Paket) plus `OpenDictate-DE-38M` als stiller
   Homophon-Prüfer (*das/dass*, *seid/seit*, ohne Umformulieren) und lokales
   Nutzer-Wörterbuch nach dem „Tippen lernen“-Prinzip.
3. Offen für spätere Runden: „Fehler melden …“ ins Menü/Fehlerfenster, lokale
   Verbrauchsanzeige, Schalter zum Glätten, Bereinigung verwaister Audiooriginale.

**Bekannte Grenzen (Beta):** Intel-Macs, gehörte VoiceOver-Ausgabe, Programme jenseits
der [Kompatibilitätsmatrix](docs/compatibility-matrix.md), Beenden während laufender
Transkription.

## Track iOS

**Stand:** Beta-App unter [ios/](ios/README.md) mit Kurzbefehl/Aktionstaste/Rückseite,
OpenAI/eigenem Server, Apple-Erkennung, lokalem Parakeet (~500 MB) und seit
22.–25. November eigener Tastatur (warmes Mikro, Parakeet direkt ins Textfeld in
~0,3 s, deutsche Autokorrektur mit 50k-Häufigkeitsliste, Emojis, „Tippen lernen“ lokal
und standardmäßig außerhalb des Backups). Seit PR #230 laufen `swift format lint` und
alle 103 Unit-Tests automatisch in der CI.

**Nächste Schritte:**

1. Offene Tastatur-Details am Gerät abrunden (Großschreibung nach Zeilenumbruch,
   Komma-Blase beim Halten der Punkt-Taste, Routenwechsel-Verhalten bei warmem Mikro,
   Messung im Release-Build) sowie Hex-1.0.6-Schutzregeln, rückwirkende Satzkorrektur
   und optionalen Download unseres eigenen DACH-Tippmodells (Core ML fp16,
   [training/dach-typing-lm/](training/dach-typing-lm/README.md)) einbauen.
2. Vergleich OpenAI / Apple / Parakeet am iPhone mit festen deutschen Sätzen; vor einer
   öffentlichen Verteilung festlegen, woher das Parakeet-Modell geladen wird.
3. TestFlight-Beta (braucht Zertifikat „Apple Distribution“, App-Store-Connect-Eintrag
   und Bastis Go).

**Bekannte Grenzen (Beta):** Einfügen in einzelne Dritt-Apps, Hintergrundverhalten und
Datenschutz-Dialoge ungeprüfter iOS-Versionen.

## Track Android

**Stand:** Erster lauffähiger Tastatur-Prototyp (IME + Begleit-App) unter
[android/](android/README.md) für Bastis **Pixel 11 Pro XL**: deutsche QWERTZ-Tastatur
mit direkter Mikrofon-Taste (ohne App-Umweg), 100 % lokales Parakeet TDT 0.6B v3 INT8
über ONNX Runtime (SHA-256-geprüfter Download gegen `fixtures/local-models/manifest.json`),
Autokorrektur mit Wortschatz-50k + `TokenPolicy` + rückwirkender `t-1`-Reparatur samt
1-Tap-Undo, begrenzter Audio-Rettung (max. 5 / 24 Std.) und vorbereitetem Hook für
`opendictate_typing_lm_int8.onnx`. Kein Cloud-/API-Schlüssel-Onboarding. Das Trainings-
und Eval-Paket für das gemeinsame DACH-Tippmodell liegt unter
[training/dach-typing-lm/](training/dach-typing-lm/README.md).

**Nächste Schritte:**

1. Debug-APK am Pixel 11 Pro XL live testen (Mikrofon, Parakeet-Download, echtes Diktat,
   QWERTZ-Tippen + `t-1`-Korrektur in Messenger & Notizen).
2. Eigenes DACH-Tippmodell (~38M Parameter, rein permissive Daten ohne `CC-BY-SA`)
   auf den 4× DGX Spark (`levo-1..4`) trainieren, gegen `HexTypingLM-38M` messen und
   als ONNX int8 (Android) sowie Core ML fp16 (iOS) exportieren und einhängen.
3. Lokale Offline-Übersetzung ergänzen und Android-Beta per APK oder Google-Play-Testgruppe
   vorbereiten (Veröffentlichung nur mit Bastis Go).

## Track Windows

**Stand:** Beta-App `OpenDictate.App` unter [windows/](windows/README.md) mit
Infobereich, Diktatanzeige im Designsystem, Kürzel (`Strg+Win` halten, `rechte Strg`,
Halten/Antippen), Dienst-Wahl und Übersetzung; am 16. Oktober auf Bastis Windows-PC
xmg live in Notepad abgenommen. Vokabular, Verbrauchszähler und Fehlerbericht liegen
bereits im Kern (`OpenDictate.Core`), aber noch ohne UI-Anbindung.

**Nächste Schritte:**

1. Ein-Klick-Lokalmodell ohne API-Schlüssel als Standardweg einbauen: unser
   eigenes `Parakeet-DACH` (4-Datei-ONNX, identisch zu Linux/Android) + lokale
   Übersetzung + `OpenDictate-DE-38M` als stiller Homophon-Prüfer (*das/dass*,
   *seid/seit*) + deutsche Zahlen/Uhrzeiten als Ziffern.
2. Vokabular (inkl. lokalem Nutzer-Wörterbuch) und „Fehler melden …“ in der
   Windows-App-Oberfläche anbinden; reproduzierbares `win-x64`-Paket (MSIX für
   den Microsoft Store; Konto/Wahl mit Bastis Go).
3. Windows-Beta nach iOS; Spielchat im Vollbild bleibt optionaler Live-Test, blockiert
   Paket und Signatur nicht.

**Bekannte Grenzen (Beta):** Admin-Programme (Windows blockiert Einfügen ohne Hinweis),
Vollbild-Spielchat, Programme jenseits von Notepad/Chrome.

## Track Linux

**Stand:** Pre-Release [`linux-v0.1.0-beta.1`](https://github.com/HerrStolzier/OpenDictate/releases/tag/linux-v0.1.0-beta.1)
(11. Oktober), täglich auf Bastis Omarchy/Hyprland-Rechner im Einsatz. Auf `main`
liegen zusätzlich (offline geprüft, 161 Unit- + 5 CLI-Tests sowie echter
ONNX-Durchlauf auf dem DACH-Referenzset): eingebautes Lokalmodell als neuer
Standardweg ohne API-Schlüssel (Parakeet TDT 0.6B v3 INT8 + Mozilla Firefox
Translations INT8 inkl. Zwei-Schritt-Pivot über Englisch, SHA-256-Download,
warmer `model-daemon`, deutsche Zahlen ab 13 als Ziffern, lokale
Vokabular-Ersetzungen), Dienst-Auswahl mit OpenAI/eigenem Server unter
*Erweitert*, Halten/Antippen, Verbrauchsanzeige (CLI + Waybar),
`opendictate report`, reproduzierbares Paket-Skript.

**Nächste Schritte:**

1. Einmal live auf omarchy am echten Mikrofon prüfen (`opendictate setup`,
   lokales Diktat + lokale Übersetzung) und Linux-Beta 2 als Pre-Release
   veröffentlichen, sobald Basti Go gibt.
2. Auf unser eigenes `Parakeet-DACH` (Drop-in-4-Datei-ONNX) umstellen und
   `OpenDictate-DE-38M` als stillen Homophon-Prüfer (*das/dass*, *seid/seit*)
   in den lokalen Kern einklinken.

**Bekannte Grenzen (Beta):** Nur Hyprland auf Arch/omarchy; Chromium-/Electron-/Discord-Fenster
und gemischtes Deutsch/Englisch den Beta-Nutzern überlassen.

## Plattformübergreifend

| Thema | Stand | Nächster Schritt |
| --- | --- | --- |
| Beta-Feedback vor Verkauf | Am 2. Dezember 2026 entschieden ([PROJECT](PROJECT.md#preismodell)): erst Beta-Rückmeldungen, dann neuer Name, Markenanwalt, Firma, Bezahlweg. | Wenn Basti bereit ist: erste öffentliche Beta-Runde (Go je Ort). |
| Lokale Modelle in der App (Stufe 2, Standardweg) | DACH-Referenzset und Modell-Lizenzen geprüft ([fixtures/dach/](fixtures/dach/README.md), [fixtures/local-models/](fixtures/local-models/README.md): Parakeet CC BY 4.0, Firefox Translations MPL 2.0; Non-Commercial-Audio wie `STT4SG-350`/`Emilia` ausgeschlossen). `OpenDictate-DE-38M v2` ist trainiert (`95,5 %` auf dem DACH-Testset, Core ML + ONNX); Schritt 4 (`Parakeet-DACH` direkt auf `v3`) startet auf den 4× DGX Sparks. | Alle 5 Plattformen (macOS, iOS, Windows, Linux, Android) auf dasselbe DACH-Fundament ziehen: `Parakeet-DACH` (Core ML / 4-Datei-ONNX) + `OpenDictate-DE-38M` als stiller Homophon-Prüfer + Ein-Klick-Start + lokales Nutzer-Wörterbuch. |
| Vokabular & Lernen | Mac hat explizites Vokabular; Linux wendet Einträge und `alt -> Neu`-Ersetzungen lokal an (#164); Windows-Kern hat die Liste (#166). Mac-Machbarkeit für Textfeld-Mitlesen belegt ([Bericht](docs/machbarkeit-textfeld-lesen-mac-2026-11-26.md)). | Windows-UI und iOS nachziehen; vor Bau von „Lernen aus Korrekturen“ Schalter und `PRIVACY.md` festlegen. |
| Zahlen als Ziffern | Auf iOS, Mac und Linux (`main`, inkl. Zeilenumbruch-Fix) umgesetzt (Deutsch, Uhrzeiten und Zahlen ab 13). | Mac und Linux live prüfen; Zeilenumbruch-Randfall im Swift-Kern und Windows nachziehen. |
| Glätten auf Wunsch | Beschlossen (16. Oktober), Standard bleibt treue Abschrift ([PROJECT](PROJECT.md#grenzen-und-offene-entscheidungen)); nicht gebaut. | Zuerst auf macOS, vorher klären ob lokal oder über den gewählten Dienst. |
| Verbrauchsanzeige | Linux-CLI und Windows-Kern zählen lokal (#165/#167); macOS, iOS und Windows-UI offen. | In macOS, iOS und Windows-UI einbauen und `PRIVACY.md` nachziehen. |
| Fehler melden & Support | Support-Backend (`support.opendictate.app`) live (KI-Agent aus bis AVV mit OpenAI); Berichtsbau in Linux und Windows-Kern. | Menüpunkt/Knopf in macOS, Windows-UI und iOS anbinden; 2FA fürs Cloudflare-Konto (Basti). |
| Website & Marke | Live in 8 Sprachen unter `opendictate.app` mit 5 Blink-3D-Clips (6. Clip für iPhone wartet auf iOS-Release). | Echtes Bildschirmfoto/Clip der Mac-Notch-Anzeige ergänzen; OpenAI-Stimme von Blink später lokal ersetzen. |
| Verwaiste Audiooriginale | Windows löscht eigene 24h-Altreste beim Start (14. Oktober); Mac offen. | Auf macOS nach derselben 24h-Regel bereinigen. |
| Streaming & Echtzeit-Übersetzung | Recherchiert ([Plan](docs/linux-live-translation-plan.md)), nicht gebaut. | Erst nach Beta-Feedback, dass die Wartezeit stört. |

## Erledigt

Die vollständigen Einzel-Nachweise liegen in [docs/remaining-acceptance.md](docs/remaining-acceptance.md)
und im Entscheidungslog von [PROJECT.md](PROJECT.md#entscheidungen). Wichtige Meilensteine:

| Datum | Meilenstein | Nachweis |
| --- | --- | --- |
| 30. November 2026 | iOS-CI erweitert: `swift format lint` über alle 7 Beta-Ordner und 103 Unit-Tests im Simulator aktiv. | [PR #230](https://github.com/HerrStolzier/OpenDictate/pull/230) |
| 26. November 2026 | TL;DR in allen Nutzer-Dokumenten; Mac-Machbarkeit für Textfeld-Mitlesen geprüft. | [PR #228](https://github.com/HerrStolzier/OpenDictate/pull/228), [PR #227](https://github.com/HerrStolzier/OpenDictate/pull/227) |
| 22.–25. November 2026 | Eigene iOS-Tastatur mit warmem Mikro, Parakeet (~0,3 s), 50k-Autokorrektur, Emojis und „Tippen lernen“ (außerhalb des Backups); Zahlen als Ziffern am Mac. | [PR #221](https://github.com/HerrStolzier/OpenDictate/pull/221)–[#226](https://github.com/HerrStolzier/OpenDictate/pull/226) |
| 17. Oktober 2026 | Linux- und Windows-Kern-Ausbau (Issues #160–#174, #192): Dienst-Wahl, Vokabular, Verbrauch, Bericht, reproduzierbarer Linux-Paketbau. | [PR #189](https://github.com/HerrStolzier/OpenDictate/pull/189), [PR #191](https://github.com/HerrStolzier/OpenDictate/pull/191) |
| 16. Oktober 2026 | Windows-Beta auf xmg live abgenommen (15 Schutzprüfungen, beide Kürzel, Antippen); Website in 8 Sprachen und barrierefreier live; höherer Design-Kontrast (`edge`). | [Abnahme](docs/remaining-acceptance.md#windows), [PR #145](https://github.com/HerrStolzier/OpenDictate/pull/145), [PR #155](https://github.com/HerrStolzier/OpenDictate/pull/155) |
| 13.–14. Oktober 2026 | iOS-App live am iPhone 15 mit Parakeet und UI-Tests; 5 Blink-3D-Videos live auf `opendictate.app`; Support-Backend (`support.opendictate.app`) live geprüft. | [Abnahme](docs/remaining-acceptance.md#ios), [PR #123](https://github.com/HerrStolzier/OpenDictate/pull/123) |
| 11.–12. Oktober 2026 | Öffentliche Betas: macOS `v0.1.0-beta.12` (notarisiert, lokaler whisper.cpp-Server, Blink-Anzeige) und Linux `linux-v0.1.0-beta.1`; Website live; plattformübergreifende Sicherheitsfixes. | [Build 12](docs/release-plans/evidence/2026-10-12-build12.md), [Linux Beta 1](https://github.com/HerrStolzier/OpenDictate/releases/tag/linux-v0.1.0-beta.1) |
| 24. Sep – 8. Okt 2026 | Mac Stufe 1 & 2 (Build 8/9 notarisiert, Übersetzung), Linux Phase 1 & 2 auf omarchy im Alltag, gemeinsamer Provider-Vertrag und Designsystem unter `design/`. | [Archiv](docs/archive/README.md) |

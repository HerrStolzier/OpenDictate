# OpenDictate: Produkt und Umfang

## Ziel und Nutzen

Gesprochenen Text per Tastenkombination aufnehmen, transkribieren, wahlweise
in eine gewählte Zielsprache übersetzen und in der zuvor aktiven Anwendung
verfügbar machen: immer über die Zwischenablage, wo belegt auch durch
automatisches Einfügen. Primärer Zielmarkt (Entscheidung vom 2. Dezember 2026):
deutschsprachige Nutzer im **DACH-Raum**; neuer Standardweg ist **rein lokal
auf dem Gerät** (Spracherkennung und Übersetzung offline, ohne Konto und ohne
API-Schlüssel). Bestehende OpenAI-/Eigener-Server-Wege in macOS und Linux
bleiben vorerst unauffällig unter *Erweitert*, werden aber nicht mehr beworben
oder ausgebaut.

Verkaufsargumente (Hauptargument seit 12. Oktober 2026 ist das erste):

- 100 % lokal und ohne Abo: Spracherkennung und Übersetzung laufen direkt auf
  dem eigenen Gerät — ohne Cloud-Konto, ohne API-Schlüssel und ohne laufende
  Kosten. Bisher am iPhone direkt in der App (Parakeet + Apple-Übersetzung) und
  auf Mac/Linux über einen lokalen Server (Stufe 1); ohne Terminal-Einrichtung
  auf allen Plattformen mit Stufe 2 (lokale Modelle direkt in der App).
- Abrechnung pro gesprochener Minute statt Pauschale (belegt: 0,0045 $/min,
  rund 0,1 Cent bei einem typischen Diktat von rund 15 Sekunden, rund 18,5
  Stunden Sprache für den Preis einer 5-$-Monatspauschale). Die Zahlen stammen
  aus dem eigenen OpenAI-Verbrauch Juli bis Oktober 2026 und sind kein
  Qualitätsnachweis.
- Übersetzung beim Diktieren: Deutsch sprechen, Zielsprache wählen, der
  übersetzte Text kommt auf demselben Weg wie ein normales Diktat.
- Kein Diktat geht verloren: Eine fehlgeschlagene, abgebrochene oder nicht
  zugestellte Aufnahme bleibt erhalten und lässt sich wiederholen. Nach der
  Nutzerrecherche vom 7. und 8. Oktober 2026 sind verlorene Diktate und
  Abstürze der häufigste Grund, eine Diktier-App zu verlassen.
- Treue Abschrift: OpenDictate formt Sätze nicht ungefragt um. Jede
  Veränderung des Textes (heute: die Übersetzung) ist bewusst eingeschaltet und
  sichtbar. Einzige Ausnahme seit dem 30. Oktober (iPhone), 22. November (Mac)
  und 2. Dezember 2026 (Linux): Deutsche Uhrzeiten und Zahlen ab 13 werden als
  Ziffern geschrieben, so wie man sie tippen würde.
- Angestrebt bessere Transkriptionsqualität als das eingebaute Diktieren
  (noch ohne Vergleichsmessung).

Der eigene API-Schlüssel ist kein Alleinstellungsmerkmal: Auf dem Mac bieten
ihn die meisten Diktier-Apps an. Der Unterschied liegt in Übersetzung,
zuverlässigem Einfügen und erhaltenen Diktaten.

## Anwendungsfälle

- **Arbeit:** Mails, Chats, Editor, Terminal. Die Produktabnahme richtet sich
  nach Feldkategorien und Fokuswechseln, nicht nach der App-Liste einer Person;
  der aktuelle Plan steht in der [Kompatibilitätsmatrix](docs/compatibility-matrix.md).
- **Übersetzung:** Deutsch sprechen, Zielsprache wählen (zum Beispiel
  Englisch). Seit dem 5. Oktober 2026 auf Linux umgesetzt und im Alltag genutzt;
  die anderen Plattformen ziehen nach ([ROADMAP](ROADMAP.md)).
- **Gaming:** Basti hat beim Spielen von World of Warcraft gemerkt, wie viel
  schneller und praktischer es ist, in den Spielchat zu diktieren statt zu
  tippen. Die Hände bleiben an Maus und Tastatur, es gibt keinen
  Fensterwechsel. Daraus folgen Anforderungen: ein Kürzel mit höchstens zwei
  Tasten, Einfügen in ein Vollbildspiel, später Einzeltaste oder
  Halten-zum-Sprechen. Belegt ist bisher nur der Textchat in World of Warcraft
  mit der Mac-App; es ist keine allgemeine Spielekompatibilitätszusage. Ob der
  Spielbetreiber externe Diktier-Software duldet, ist vor einer öffentlichen
  Gaming-Botschaft zu klären.

## Preismodell

Entscheidung von Basti am 8. Oktober 2026. Sie bestätigt und präzisiert die
Notiz vom 12. September 2026, die bisher außerhalb des Repositorys lag.

- Der Quellcode bleibt vollständig offen (MIT). Wer will, baut jede Variante
  selbst und kostenlos.
- Die CLI-Builds (heute: Linux) bleiben gratis.
- Die fertig installierbare, signierte und gepflegte App mit Oberfläche kostet
  einmalig 9 Euro, ein Kauf für alle Desktop-Plattformen (Entscheidung vom
  16. Oktober 2026). Die iPhone-App wird einzeln im App Store verkauft, weil
  Apple dort keine Lizenzschlüssel erlaubt. Bezahlt wird Komfort, Signatur,
  Updates und Support, nicht eine künstlich gesperrte Funktion. Größere spätere
  Upgrades dürfen etwas kosten.
- Die API-Kosten zahlt jeder Nutzer selbst beim Anbieter.
- Reihenfolge vor dem Verkauf (Entscheidung vom 2. Dezember 2026): Erst echtes
  Beta-Feedback fremder Nutzer einholen und prüfen, ob Nachfrage da ist. Erst
  danach werden neuer Name, Markenanwalt, Firmengründung und Bezahlweg geklärt.
  Bis dahin bleibt alles kostenlos, auch die Betas.
- Reihenfolge beim Verkauf: macOS, iOS, Windows, Linux, Android.

Nicht entschieden: neuer Name, Bezahlweg, Firma (bewusst erst nach
Beta-Feedback). Ein Abo ist nicht vorgesehen.

## Plattformen und belegter Umfang

Alle Plattformen folgen denselben Regeln: Schlüssel nur im Schlüsselspeicher
des Systems, Audio geht zur Transkription an OpenAI oder an einen selbst
eingetragenen Server (auch ein lokales Modell auf demselben Rechner), nie an
Dritte darüber hinaus; fehlgeschlagene Aufnahmen bleiben begrenzt und authentifiziert
erhalten ([PRIVACY](PRIVACY.md)); Logs enthalten nie Schlüssel, Text oder Audio.
Der belegte Stand je Plattform mit Nachweisen steht in
[docs/remaining-acceptance.md](docs/remaining-acceptance.md); die nächsten
Schritte in der [ROADMAP](ROADMAP.md).

- **macOS:** Native Menüleisten-App für macOS 14+, SwiftPM und Swift 6, zuerst
  für Apple Silicon. Aufnahme, Transkription, Zwischenablage und automatisches
  Einfügen per ⌘V in die beim Start aktive App, eigenes Vokabular. Build 12 mit
  eigenem Server (auch lokales Modell ohne Schlüssel) und neuer Diktatanzeige ist
  seit dem 12. Oktober die öffentliche Beta `v0.1.0-beta.12`; er hat ein Diktat
  über einen lokalen whisper.cpp-Server bestanden
  ([Nachweis](docs/release-plans/evidence/2026-10-12-build12.md)). Auf `main`
  liegen zusätzlich Dienst-Auswahl, lokale Übersetzung (ab macOS 26) und Zahlen
  als Ziffern für den nächsten Build. Einrichtung: [README](README.md).
- **Linux:** Rust-CLI für Hyprland (Arch/omarchy) mit Aufnahme, Keyring,
  Transkription, Übersetzung, Zwischenablage, Auto-Einfügen in das beim Start
  erfasste Fenster, Leistenanzeige und Hotkey; seit 11. Oktober auch eigener
  Server und geführte Einrichtung (`opendictate setup`, offline geprüft). Seit
  dem 7. Oktober 2026 im Alltag genutzt, seit 11. Oktober als Pre-Release
  [`linux-v0.1.0-beta.1`](https://github.com/HerrStolzier/OpenDictate/releases/tag/linux-v0.1.0-beta.1) veröffentlicht; auf `main` zusätzlich Vokabular, Verbrauchsanzeige und Diagnosebericht. Einrichtung: [linux/README.de.md](linux/README.de.md).
- **Windows:** Beta-App unter [windows/](windows/README.md) seit dem
  11. Oktober 2026; seit dem 16. Oktober auf Bastis Windows-PC installiert:
  Schutzprüfungen bestanden, Diktat mit beiden Kürzeln sowie Dienst-Wahl und
  „Antippen“ in Notepad abgenommen. Paketierung und Signatur (Microsoft Store /
  MSIX) stehen aus; der Spielchat im Vollbild ist noch offen, hält den Rest aber
  nicht auf.
- **iOS:** Beta-App unter [ios/](ios/README.md) mit Kurzbefehl/Aktionstaste/Rückseite
  sowie seit dem 22. November eigener Tastatur (warmes Mikro, lokales Parakeet
  direkt ins Textfeld in ~0,3 s, deutsche Autokorrektur mit 50k-Häufigkeitsliste
  und lokalem „Tippen lernen“; [Tastatur](ios/README.md#tastatur)). Läuft auf
  Bastis iPhone 15; TestFlight ist offen.
- **Android:** Noch kein Code. Bleibt aktiver Parallel-Track und rückt seit dem
  2. Dezember 2026 näher, weil Basti vom iPhone auf ein Android-Handy wechselt.
- MIT-lizenzierter Quellcode. Nach erfolgreichen CI-Prüfungen sind zeitlich
  begrenzte, ad-hoc signierte [Entwicklungsarchive](docs/development.md#ci-development-archives)
  verfügbar; sie ersetzen keine Produktabnahme.

## Marken- und Gestaltungsrichtung

Basti hat am 29. September 2026 die langfristige Richtung konkretisiert:
Marketing, Markenauftritt und Produktoberfläche sollen zusammen eine
eigenständige, wiedererkennbare Identität bilden, die Lust auf das Produkt
macht und Freude an seiner Nutzung vermittelt. Die bisherige ruhige
Mockup-/Panel-Optik ist ein Zwischenstand, kein finales Gestaltungsziel.
Der schlanke Umfang und die einfache Bedienung bleiben dabei erhalten.

Als visuelle Referenzen dienen seine sechs bereitgestellten Screenshots:
CUA mit Maskottchen und inszeniertem Markenauftritt; Omarchy mit prägnanter
Pixelschrift, Farben und zusammenhängenden Themes; Meeting Recorder mit
gestalteten Aufnahme- und Transkriptionszuständen, Wellenformen und Retro-Grafik.
Entscheidend ist für Basti das Zusammenspiel von Typografie, Grafikdesign,
Farben, möglichen Maskottchen und Animationen über App und Marketing hinweg.
Die Referenzen legen weder einen bestimmten Retro-/Pixelstil noch ein
Maskottchen oder konkrete Markenbestandteile für OpenDictate fest.

Die spätere Gestaltung soll an tatsächlichen Produktzuständen und einem
Marketingbeispiel sichtbar beurteilt werden: Wiedererkennbarkeit, Freude an
der Nutzung, klare Zustände, Lesbarkeit und Bedienbarkeit einschließlich
reduzierter Bewegung. Stilwahl und konkrete Ausgestaltung bleiben offen. Die
Markenarbeit läuft seit dem 11. Oktober: Das Designsystem steckt in der
Mac-Diktatanzeige (seit Beta 12), der Linux-Leiste und der Website, im Code
auch in der Windows- und der iPhone-App (dort noch nicht veröffentlicht)
([ROADMAP](ROADMAP.md#plattformübergreifend)).

## Grenzen und offene Entscheidungen

- Kein Versprechen fehlerfreier Sprache, garantierter Latenz oder bestätigter
  Annahme in jedem Zieltextfeld. Repräsentative Programme sind Testbeispiele,
  keine pauschale Supportzusage. Die Zwischenablage bleibt der verlustfreie
  manuelle Rückweg.
- Keine ungefragte Nachbearbeitung: OpenDictate glättet, formatiert oder
  kürzt nicht von selbst; Ausnahme sind deutsche Uhrzeiten und Zahlen als
  Ziffern auf dem iPhone, dem Mac und unter Linux. Ein sichtbarer Schalter zum Glätten (Zeichensetzung,
  Füllwörter) ist seit dem 16. Oktober 2026 beschlossen, aber nicht gebaut;
  die treue Abschrift bleibt Standard.
- Streaming und Echtzeit-Übersetzung sind gewünscht, nicht implementiert und
  kein Teil des Funktionsumfangs. Hold-to-talk und Einzeltaste sind auf macOS
  seit Build 10 Teil der Beta (veröffentlicht am 11. Oktober 2026); auf den
  anderen Plattformen noch nicht. Stand in der
  [ROADMAP](ROADMAP.md#plattformübergreifend).
- Die Betas sind keine öffentlichen Releases mit Supportzusage. Jede
  Veröffentlichung braucht Bastis ausdrückliches Go.
- Künftige Preise, Vertrieb und Firmengründung bleiben offen; das Preismodell
  oben ist die Richtung, nicht die Umsetzung.
- Die Website unter opendictate.app (live seit dem 11. Oktober 2026) zeigt
  eine illustrative Demo, keinen Diktiernachweis.
- Support läuft seit dem 11. Oktober 2026 über support@opendictate.app und
  das Formular unter support.opendictate.app; zugesagte Antwortzeiten gibt es
  nicht, und der KI-Agent ist aus.

## Entscheidungen

Regel seit dem 8. Oktober 2026: Wer mit Basti eine Produkt- oder
Planungsentscheidung trifft, trägt sie in derselben Sitzung hier ein (Datum,
Entscheidung, Link zur Notiz) und ins Projektgedächtnis. Was nur im Gespräch
bleibt, ist später nicht auffindbar; so ging die ursprüngliche Fassung des
Preismodells und der Gaming-Ursprung verloren.

| Datum | Entscheidung | Quelle |
| --- | --- | --- |
| 10. Dezember 2026 | **Reine 2er-Release-Basis (`v1.1-clean`) & Start von `Parakeet-DACH v2` auf `levo-1..4`:** Für die spätere öffentliche/kommerzielle Auslieferung nutzt OpenDictate ausschließlich eine 100 % eigenständige Basis ohne fremde Fine-Tunes (`40 % nvidia/parakeet-tdt-0.6b-v3 + 60 % eigenes Parakeet-DACH`, `11,38 %` Gesamt- / `3,71 %` Hochdeutsch-WER, `0 ⁇`, echtes `ß`, exportiert als MatMul-INT8 ONNX und 8-Bit-Core-ML). Direkt anschließend startet `Parakeet-DACH v2` (~700 h) mit Parakeet-Sonderzeichen-Filter (`0 <unk>`), `Common Voice 22 DE` (`CC0-1.0`, inkl. Österreich & Schweiz), deutlich mehr `i4ds/spc_r_segmented`, `TUDA-De`, reduziertem `VoxPopuli DE` und Englisch-Replay (strikt ohne `MLS-DE`, da kleingeschrieben ohne Satzzeichen) sowie Lhotse-Dynamic-Bucketing und festem CUDA-Cache auf den 4 DGX Sparks. | [training/dach-parakeet/](training/dach-parakeet/README.md); Bastis Freigabe am 10. Dezember 2026 |
| 9. Dezember 2026 | **DACH-Fortschritte aus iOS/Android auf macOS, Windows und Linux übertragen:** Alle fünf Plattformen nutzen künftig dasselbe lokale DACH-Fundament als klares Alleinstellungsmerkmal: (1) unser eigenes `Parakeet-DACH` (Apple Core ML für macOS/iOS, 4-Datei-ONNX für Linux/Windows/Android); (2) unser `OpenDictate-DE-38M`-Modell (~52–67 MB, ~10 ms) als stiller Rechtschreib-Prüfer bei akustisch gleichen deutschen Stolperstellen (*das/dass*, *seid/seit*, *wieder/wider*) — streng im Rahmen der „treuen Abschrift“ (kein ungefragtes Umformulieren); (3) Ein-Klick-Start ohne API-Schlüssel oder Terminal-Server auch auf macOS und Windows; (4) gemeinsame DACH-Alltagsregeln (Zahlen/Uhrzeiten, Schutzregeln) sowie lokales, sicht- und löschbares Nutzer-Wörterbuch nach dem „Tippen lernen“-Prinzip. | [ROADMAP](ROADMAP.md#plattformübergreifend); Bastis Freigabe am 9. Dezember 2026 |
| 9. Dezember 2026 | **Parakeet-DACH startet von `nvidia/parakeet-tdt-0.6b-v3` (nicht Primeline):** Der Vergleichslauf auf `levo-1` (220 reale Clips, 33 Min. Audio) zeigte, dass `primeline/parakeet-primeline` zwar die normalisierte deutsche Wortfehlerrate senkt (`2,97 %` vs. `3,86 %` auf FLEURS DE; `4,12 %` vs. `4,96 %` auf TUDA-De), dabei aber Satzpunkte durch Kommas ersetzt und `ß` in `ss` verwandelt (`8,17 %` vs. `6,39 %` wörtliche Fehler). Schritt 4 trainiert deshalb direkt auf `nvidia/parakeet-tdt-0.6b-v3` (`CC-BY-4.0`) mit sauberer Zeichensetzung, bereinigtem `TUDA-De`, max. 10 % Schweizerdeutsch (`i4ds/SPC` MIT, dort größtes Potenzial: `40,66 %` Basis-Fehler) und 14 % Englisch-Anteil — ohne kleingeschriebene Korpora wie `MLS-DE`, damit Großschreibung, Punkte und `ß` erhalten bleiben. | [training/dach-parakeet/](training/dach-parakeet/README.md); Vergleichslauf und Freigabe am 9. Dezember 2026 |
| 9. Dezember 2026 | **DACH-Modell-Ausbauplan (Tastatur-LM v2 + eigenes Parakeet-DACH + Offline-Teamplay):** Nach dem laufenden Ersttraining von `OpenDictate-DE-38M v1` folgen in dieser Reihenfolge auf Bastis 4× DGX Sparks (`levo-1..4`): (1) v1 auswerten & für iOS (Core ML) + Android (ONNX) exportieren; (2) Tastatur-LM v2 mit gezieltem Stolperstellen-Feintuning (*das/dass*, *seid/seit*, Groß/Klein) und lokal erzeugtem DACH-Chat-Feinschliff; (3) Parakeet-Benchmark (`v3` vs. `primeline-parakeet`, `CC-BY-4.0`); (4) eigenes `Parakeet-DACH`-Fine-Tuning ausschließlich mit kommerziell sauberen Sprachkorpora (`Common Voice DE` CC0, `MLS DE` CC-BY-4.0, `VoxPopuli DE` CC0, `TUDA-De` CC-BY-4.0, `Swiss Parliaments Corpus` MIT + EN-Replay; Non-Commercial-Korpora wie `STT4SG-350`/`Emilia` bleiben gesperrt) mit Drop-in-Export für Apple FluidAudio (Core ML) und Linux/Windows/Android (`onnx-asr` Per-Channel INT8); (5) Offline-Zweitmeinung des 38M-Tastatur-Modells bei unsicheren Homophonen beim Diktieren + lokales Nutzer-Wörterbuch auf dem Gerät. | [ROADMAP](ROADMAP.md#plattformübergreifend), [training/dach-typing-lm/](training/dach-typing-lm/README.md); Bastis Freigabe des Ausbauplans am 9. Dezember 2026 („starker plan“) |
| 8. Dezember 2026 | **Eigenes DACH-Tippmodell (iOS + Android) & Android-Start auf Pixel 11 Pro XL:** OpenDictate übernimmt für iOS und Android die Schutzregeln und rückwirkende Satzkorrektur nach Vorbild von Hex 1.0.6 (MIT) und trainiert ein eigenes reines DACH-Sprachmodell (~38M Parameter, 32k-DACH-Tokenizer, rein permissive Daten ohne `CC-BY-SA`, lokal auf Bastis 4× DGX Spark `levo-1..4` im Ring). Export aus einem Training für iOS (Core ML fp16) und Android (ONNX int8). Weil Bastis Pixel 11 Pro XL da ist, startet der Android-Tastatur-Track ab sofort. | [ROADMAP](ROADMAP.md#track-android), [training/dach-typing-lm/](training/dach-typing-lm/README.md); Bastis Nachrichten vom 8. Dezember 2026 |
| 2. Dezember 2026 | **DACH-Fokus & Lokal-first ohne Cloud als Hauptweg (Option 1):** OpenDictate richtet sich primär an deutschsprachige Nutzer im DACH-Raum und startet künftig rein lokal (Spracherkennung **und** Übersetzung offline auf dem Gerät, ohne API-Schlüssel oder Cloud-Konto). Neue Plattformen (Android, Windows, Linux-Ausbau) und das Onboarding werden rein lokal gebaut; bestehende OpenAI-/Eigener-Server-Pfade in macOS und Linux bleiben vorerst unauffällig unter *Erweitert* erhalten, werden aber weder beworben noch weiter ausgebaut. Modellwahl (z. B. Parakeet für STT, Firefox Translations/Bergamot als leichter Offline-Übersetzer, optional später größeres Modell nach DACH-Qualitäts- und Lizenzprüfung) richtet sich zuerst nach Deutsch/DACH. | [ROADMAP](ROADMAP.md#grundsätze); Bastis Nachrichten vom 2. Dezember 2026 |
| 2. Dezember 2026 | Reihenfolge vor dem Verkauf umgedreht: Erst echtes Beta-Feedback fremder Nutzer einholen und prüfen, ob Nachfrage da ist; erst danach neuen Namen, Markenanwalt, Firmengründung und Bezahlweg klären. Der Start der öffentlichen Beta-Ankündigung selbst bleibt wegen Entscheidungsmüdigkeit vorerst zurückgestellt. | [ROADMAP](ROADMAP.md#plattformübergreifend); Bastis Nachricht vom 2. Dezember 2026 |
| 2. Dezember 2026 | Alle fünf Plattformen laufen weiter parallel. Der persönliche Fokus verschiebt sich stärker auf Linux und Android (weil Basti im Alltag darauf wechselt), sodass diese Tracks aktiv vorangetrieben werden; das Apple-Ökosystem (macOS und iOS) bleibt wegen der großen Nutzerbasis gleichwertig relevant. | [ROADMAP](ROADMAP.md#grundsätze); Bastis Nachrichten vom 2. Dezember 2026 |
| 2. Dezember 2026 | Doku-Diät: `PROJECT.md` auf den echten Stand gezogen (iOS-Tastatur, Android, Preismodell-Reihenfolge) und `ROADMAP.md` spürbar entschlackt (nur aktueller Stand und nächste konkrete Schritte je Track); keine neuen langen Planungsdokumente mehr anlegen. | [ROADMAP](ROADMAP.md); Bastis Nachricht vom 2. Dezember 2026 |
| 26. November 2026 | Jedes Dokument, das Nutzer lesen (README, Datenschutz, Sicherheit, Marke, Installations- und Hilfeanleitungen), beginnt unter dem Titel mit einem **TL;DR** aus drei bis vier kurzen Punkten in der Sprache des Dokuments. Entwickler-Dokumente brauchen keins. Die Regel steht in [AGENTS.md](AGENTS.md#code-and-ui-conventions). | Bastis Nachricht vom 26. November 2026 |
| 25. November 2026 | Die iPhone-Tastatur bekommt eine Häufigkeitsliste mit Nachbarwörtern aus Wortschatz Leipzig (Universität Leipzig, CC BY, Quelle wird genannt), gekürzt auf rund 50.000 Wörter, damit Vorschläge häufige Wörter vorziehen und seltene bekannte Wörter („wes“ statt „was“) korrigiert werden können. Die Untertitel-Liste FrequencyWords (CC BY-SA) wurde wegen der Lizenz nicht gewählt. | Bastis Wahl auf der Karte im Thread „iOS-Beta“, 25. November 2026, 10:24 |
| 24. November 2026 | „Tippen lernen“ ist standardmäßig an (abschaltbar): Das Lernen unterscheidet die Tastatur von Apples, sonst könnte man gleich diese nutzen. | Bastis Nachricht vom 24. November 2026, 11:21 |
| 24. November 2026 | Was „Tippen lernen“ gelernt hat, kommt standardmäßig nicht ins Geräte-Backup; ein Schalter „Gelerntes im Backup sichern“ (Standard aus) nimmt es auf Wunsch auf. Bei warmem Mikro läuft Ton anderer Apps über den Lautsprecher statt die Hörmuschel. | [ios/README.md](ios/README.md#tastatur); Bastis Nachrichten vom 23. und 24. November 2026 |
| 23. November 2026 | Die iPhone-Tastatur bekommt Autokorrektur (Deutsch zuerst, Apples Rechtschreibprüfung, austauschbar; Vorbild Hex), Leertaste als Cursor und eine Emoji-Tafel; die Punkt-Taste liegt links der Leertaste, Halten setzt ein Komma. Danach „Tippen lernen“: ein persönliches Tippmodell (Trefferpunkte je Taste, nur auf dem Gerät, Schalter standardmäßig aus, löschbar). Das Leiserwerden anderer Audio bei der Aufnahme bleibt vorerst. | [ios/README.md](ios/README.md#tastatur); Bastis Nachrichten vom 23. November 2026 |
| 22. November 2026 | Auf dem iPhone kommt doch eine eigene Tastatur, nach dem Vorbild von Hex (MIT): Die App hält das Mikro auf Wunsch warm („Mikro warm halten“: Aus, 5, 15 oder 60 Minuten), die Tastatur startet und stoppt das Diktat, Parakeet schreibt den Text auf dem iPhone, und die Tastatur setzt ihn direkt ins Feld. Ohne warmes Mikro öffnet die Diktiertaste die App, die es startet. Kein Diktat in der Tastatur selbst und kein OpenAI-Weg über die Tastatur. Tippen geht ohne „Vollen Zugriff“, Diktieren braucht ihn. Hebt die Ablehnung vom 30. Oktober auf; Kurzbefehl, Aktionstaste und Rückseite bleiben. | [ios/README.md](ios/README.md#tastatur); Bastis Nachricht vom 22. November 2026 |
| 22. November 2026 | Zahlen als Ziffern auch in der Mac-App: Deutsche Uhrzeiten und Zahlen ab 13 schreibt die Mac-App wie die iPhone-App als Ziffern, vor einer Übersetzung. Linux und Windows folgen später in ihren Tracks. | [ROADMAP](ROADMAP.md#plattformübergreifend), [docs/mac-details.md](docs/mac-details.md); Bastis Antwort im Projektchat vom 22. November |
| 30. Oktober 2026 | Auf dem iPhone kommt keine eigene Tastatur, die zum Aufnehmen kurz in die App springt (wie andere Diktier-Apps): Basti findet diesen Weg schlecht. Die Aktionstaste bleibt der Auslöser; für iPhones ohne sie wird ein verlässlicherer Weg als das Doppeltippen auf die Rückseite gesucht, das sich im Alltag als unzuverlässig gezeigt hat; die Anleitung empfiehlt darum dreimal Tippen als Standard und AssistiveTouch als zweiten Weg. Android braucht ein Gegenstück. Deutsche Uhrzeiten und Zahlen ab 13 schreibt die iPhone-App als Ziffern. | [ios/README.md](ios/README.md); Bastis Nachrichten vom 30. Oktober 11:44, 12:08 und 12:14 |
| 18. Oktober 2026 | Blink bleibt grün, auch auf hellem Grund: Das helle Theme Papier nimmt statt Blau ein dunkles Grün (`signal` `#2D6A0C`), für Figur, Hauptknopf und Fortschritt. Jede geänderte Oberfläche wird vor dem Merge hell und dunkel per Bildschirmfoto geprüft; Tests halten das Grün und den Kontrast fest. Anlass: Blink war im hellen Mac-Menü blau, und keine Prüfung hatte es bemerkt. | [design/brand.md](design/brand.md#farben-und-themes), [CHECKS.md](CHECKS.md#visual-check-of-a-changed-surface); Bastis Nachricht im Thread „Projektübersicht und offene Punkte“, 18. Oktober 09:54 |
| 18. Oktober 2026 | Support-Mails mit Ticketnummer im Betreff, aber ohne gültige private Marke, werden nicht mehr abgewiesen, sondern als neue Anfrage erfasst; an ein bestehendes Ticket hängt nur eine Antwort mit gültiger Marke aus der Kundenmailbox. | [support-desk PR #11](https://github.com/HerrStolzier/support-desk/pull/11) (privates Repo, Umsetzung und README); Bastis Antwort „Annehmen“ im Thread „Support für die App“, 18. Oktober |
| 16. Oktober 2026 | Die lokale Übersetzung am Mac wird sofort gebaut und kommt mit dem nächsten Mac-Kandidaten zusammen mit „Dienst“: „Übersetzen mit: Auf dem Mac“ nutzt Apples Übersetzung auf dem Gerät, offline und kostenlos, wie „Auf dem iPhone“. Ohne eigenes Fenster bietet Apple das erst ab macOS 26 an; davor übersetzt weiter der Dienst. Fehlen die Sprachen, sagt die App das möglichst schon vor der Aufnahme; scheitert das Übersetzen später, bleibt die Aufnahme gesichert, und die App wechselt nie still zum Dienst. | [mac-details](docs/mac-details.md), [PRIVACY.md](PRIVACY.md), [ROADMAP](ROADMAP.md#track-macos); Bastis Nachricht, 16. Oktober 14:36 („direkt nachziehen“) |
| 16. Oktober 2026 | Der Spielchat im Vollbild bleibt ein offener Windows-Test, hält aber nichts auf: Paket und Signatur gehen schon jetzt weiter. | [Windows-Plan](docs/windows-plan.md#weg-zur-windows-beta-stand-11-oktober-2026); Bastis Nachrichten im Thread „Windows-Version starten“, 16. Oktober 14:08 und 14:09 |
| 16. Oktober 2026 | Die Windows-App wird über den Microsoft Store verteilt (MSIX): Microsoft signiert und liefert Updates. | [Windows-Plan](docs/windows-plan.md#weg-zur-windows-beta-stand-11-oktober-2026); Bastis Antwort „Store“ im Thread „Windows-Version starten“, 16. Oktober |
| 16. Oktober 2026 | Das Windows-Einstellungsfenster wird im Designsystem neu gestaltet (dunkles Theme Nacht, Blink, Umschalter statt Häkchen). | [Windows-README](windows/README.md#beta-app-11-oktober-2026); Bastis Nachricht im Thread „Windows-Version starten“, 16. Oktober |
| 16. Oktober 2026 | Die Apps bekommen zwei Auswahlen: „Dienst“ wechselt zwischen OpenAI und dem eigenen Server, ohne die Adresse zu verlieren, und „So nimmst du auf“ wechselt beim Kürzel zwischen gedrückt halten und antippen (einmal starten, einmal stoppen). Zuerst in der Windows-App; Claude testet auf xmg selbst, Basti nimmt am Ende ab. Der Mac hat „Dienst“ schon, aber keine Wahl beim Kürzel; Linux hat beides noch nicht. | [Windows-README](windows/README.md#einstellungen-übersetzung-und-eigener-server-11-oktober-2026); Bastis Nachricht im Thread „Projektübersicht und offene Punkte“, 16. Oktober 09:20 |
| 16. Oktober 2026 | OpenDictate bekommt vor der bezahlten App einen neuen Namen; das ersetzt das „Behalten“ vom 15. Oktober. Grund: Der Name beschreibt nur, was die App tut, ist als Marke schwach, und mehrere andere Projekte heißen schon so; ein Wechsel ist vor iPhone-App, Microsoft Store und Ankündigung am günstigsten. Gesucht werden Namen, die als Marke, Domain und App-Store-Name frei sind; der Favorit wird vor der Anmeldung anwaltlich geprüft. Blink bleibt. Außerdem: Das Vokabular darf auf Wunsch selbst lernen. Die Nutzer wählen offen, ob die App wie bisher nur ihr eingetragenes Vokabular nutzt oder lokal aus ihren Diktaten und Korrekturen lernt; aus ist der Standard, das Gelernte bleibt auf dem Gerät, ist sichtbar und löschbar. | [TRADEMARKS.md](TRADEMARKS.md), [ROADMAP](ROADMAP.md#plattformübergreifend); Bastis Nachricht im Thread zur Monetarisierung, 16. Oktober 08:30 |
| 16. Oktober 2026 | Die fertige App kostet einmalig 9 Euro für alle Desktop-Plattformen; die iPhone-App wird einzeln im App Store verkauft. Verkauft wird in der Reihenfolge macOS, iOS, Windows, Linux, Android. Vokabular und Verbrauchsanzeige werden auf allen Plattformen gebaut. Ein sichtbarer Schalter zum Glätten (Zeichensetzung, Füllwörter) darf kommen; Standard bleibt die treue Abschrift. Angekündigt wird mit dem Verkaufsstart der Mac-App; bis dahin gilt weiter „nirgends ankündigen“. | [ROADMAP](ROADMAP.md#plattformübergreifend); Bastis Antworten im Thread zur Monetarisierung, 16. Oktober 08:21 |
| 16. Oktober 2026 | Die Website gibt es in den gängigsten Sprachen. Deutsch bleibt Hauptsprache unter `opendictate.app/`, dazu kommen Englisch, Französisch, Spanisch, Italienisch, Portugiesisch, Niederländisch und Polnisch (die europäischen unter den 13 Zielsprachen der App) mit Sprachwahl und `hreflang`. Videos, Impressum, Datenschutzerklärung und die Anleitung zum lokalen Modell bleiben deutsch und sind so gekennzeichnet. Weil Basti einen neuen Produktnamen suchen lässt, steht der Name nur an einer Stelle (`website/i18n/site.json`). | [website/README.md](website/README.md#sprachen); Bastis Nachricht im Projektchat, 16. Oktober 06:42 |
| 16. Oktober 2026 | Windows wird wie iOS weitgehend ohne Basti getestet: Claude spielt Testfassungen selbst auf seinen Windows-PC xmg, startet sie und testet dort Schutzprüfungen, Kürzel, echte Diktate über Mikrofon und OpenAI (je Lauf wenige Anfragen) und das Einfügen. xmg bleibt dafür angemeldet, geht nicht in den Ruhezustand und hat ein Mikrofon. Basti wird nur für Schritte geholt, die Hände brauchen, etwa den Schlüssel eintragen, und macht am Ende die finale Abnahme mit einem echten Diktat. CI-Änderungen, Signatur und Veröffentlichen bleiben bei seinem Wort. | [CHECKS](CHECKS.md#windows-snapshot-checks); Gespräch im privaten Projektchat, 16. Oktober |
| 16. Oktober 2026 | Mehr Kontrast auf allen Oberflächen und Plattformen: Karten heben sich sichtbar vom Grund ab, und Grenzen und Zustände von Bedienelementen erreichen mindestens 3 : 1. Im Designsystem sind dafür `surface` und `line` in Nacht und Bernstein heller (Nacht `#1F242C` und `#394046`), neu ist `edge` für Kachelrahmen, Feldkanten und Schalterspuren (Nacht `#6C746E`). Anlass: Im Windows-Einstellungsfenster lagen Karte und Grund bei 1,11 : 1 und Kachelrahmen bei 1,29 : 1. | [design/brand.md](design/brand.md#zugänglichkeit); Bastis Nachrichten im Thread „Windows-Version starten“, 16. Oktober 15:45 und 15:46 |
| 15. Oktober 2026 | Der Name „OpenDictate“ bleibt vorerst. Weil weitere Projekte so heißen (unter anderem ein Linux-Programm mit dem Snap „opendictate“) und keine Marke eingetragen ist, sagen die READMEs kurz, welches Projekt dieses ist. Kein Snap; ein Linux-Paket außerhalb dieses Repos käme ins AUR unter `opendictate`. Ob die Wortmarke angemeldet (vorher anwaltlich prüfen) oder der Name gewechselt wird, entscheidet Basti vor der bezahlten App. | [README.md](README.md#good-to-know), [linux/README.md](linux/README.md#install), [linux/README.de.md](linux/README.de.md#installieren), [TRADEMARKS.md](TRADEMARKS.md); Bastis Karte „Namen ‚OpenDictate‘ vorerst behalten?“ im Thread „Projektübersicht und offene Punkte“, 15. Oktober 10:21 („Behalten“) |
| 14. Oktober 2026 | Liegengebliebene Original-Aufnahmen (App endete vor dem Sichern oder die gesicherte Kopie ließ sich nicht anlegen) löschen Mac, Linux und Windows beim Start, sobald sie 24 Stunden alt sind, nie früher und ohne Obergrenze von fünf. Die Grenze von fünf gilt weiter nur für die gesicherten Kopien, damit kein Diktat vor Ablauf der 24 Stunden verloren geht. | [PRIVACY.md](PRIVACY.md); Bastis Entscheidung im Thread „Sicherheits-PRs aus dem Bundle“, 14. Oktober 15:17 („So lassen“) |
| 14. Oktober 2026 | Auf allen Plattformen geht der gespeicherte API-Schlüssel weiter an jeden eigenen Server außerhalb dieses Geräts (über HTTPS), auch wenn er für OpenAI angelegt wurde; am Mac liegt die Server-Adresse weiter in den UserDefaults. Das Verhalten bleibt, die Dokumentation sagt es deutlich – ebenso, dass `OPENAI_BASE_URL` Aufnahmen und Schlüssel umleitet und ein Server auf `localhost` nur auf einem Rechner mit einem einzigen Nutzer privat ist. | [PRIVACY.md](PRIVACY.md), [linux/README.md](linux/README.md#custom-server), [linux/README.de.md](linux/README.de.md), [docs/mac-details.md](docs/mac-details.md), [ios/README.md](ios/README.md), [windows/README.md](windows/README.md); Chat 14. Oktober 2026 (Sicherheitsdurchsicht) |
| 14. Oktober 2026 | Am Mac wechselt „Dienst“ zwischen OpenAI und dem eigenen Server, ohne die Server-Adresse zu löschen; beide Seiten behalten eigene Modellnamen, ältere Einstellungen werden einmal umgezogen. Die App wechselt nie von selbst, damit keine Aufnahme ungefragt zu OpenAI geht: Nimmt der eigene Server ein Diktat nicht an, bleibt die Aufnahme gesichert und die Anzeige bietet „Mit OpenAI senden“ für genau diese Aufnahme an, nach der üblichen Rückfrage; danach schreibt wieder der eigene Server. Anlass: Nach einem Neustart des Mac mini lief Bastis lokaler Server nicht, und er kam nicht zu OpenAI zurück. | [mac-details](docs/mac-details.md#using-your-own-server), [PRIVACY.md](PRIVACY.md); Bastis Nachricht im Thread „iOS-Beta“, 14. Oktober 09:46, Antwort im Thread „macOS-Releases“ |
| 14. Oktober 2026 | Die iOS-App bekommt ein eigenes Sprachmodell auf dem iPhone als dritte Erkennung neben OpenAI (oder eigenem Server) und Apple: NVIDIAs Parakeet TDT 0.6B v3 über die Bibliothek FluidAudio in der festen Version 0.15.5 (Code Apache 2.0, Modell CC BY 4.0, etwa 500 MB). Grund: Basti fand Apples Erkennung spürbar schwächer als OpenAI. Für die Probe lädt die App das Modell einmal von Hugging Face; woher alle Nutzer es bei einer Veröffentlichung laden, wird vorher entschieden. Danach werden die drei Erkennungen am iPhone verglichen; das Ergebnis gilt nur für die dabei benutzte Stimme. | [ROADMAP](ROADMAP.md#track-ios), [ios/README.md](ios/README.md); Bastis Nachrichten im Thread „iOS-Beta“, 14. Oktober 07:43 und 08:12 („Parakeet ja“) |
| 13. Oktober 2026 | Der Support führt keine Protokolle mehr bei Cloudflare: Workers Logs hängten an jede Zeile aus dem Mail-Weg die Absenderadresse. Fehler kommen nur noch als kurze Mail an Basti (Schritt und Art des Fehlers, ohne Inhalte, Mail- oder IP-Adressen). Ersetzt den Satz „mit einem Protokoll ohne IP-Adressen“ aus der Zeile zu „Fehler melden“. Dazu begrenzt der Support die Größe von Anfragen und neue Anfragen per Mail pro Tag und bildet die Prüfsummen mit einem geheimen Zusatz; die Datenschutzerklärung des Supports nennt das. | [PRIVACY.md](PRIVACY.md); Bastis Deploy-Sätze im Thread „Support für die App“, 13. Oktober 19:06 und 20:03, und Karte „Alles beheben“ im Thread „Projektübersicht und offene Punkte“, 19:49 |
| 13. Oktober 2026 | Die Website sagt deutlich, dass es kein Abo gibt: Der Kosten-Abschnitt heißt „Einmal zahlen, nicht jeden Monat“ und nennt die Einmalzahlung (Beta kostenlos, fertige App später einmal ein paar Euro, wie im Preismodell). Der Datenschutz-Abschnitt nennt kein Gerät mehr, weil langfristig alle gängigen Geräte dazukommen; er heißt jetzt „Deine Stimme bleibt bei dir.“ | [website/README.md](website/README.md); Bastis Kommentar im Thread „Designsystem in alle Oberflächen“, 13. Oktober 18:52 |
| 13. Oktober 2026 | Die Erklärvideos stehen auf der Startseite nicht mehr als vier gleiche Kästen neben den Abschnitten, sondern in einem Player mit fünf Kapiteln, in dem immer nur ein Clip läuft und der von selbst weiterschaltet. Damit ändert sich die Entscheidung vom 12. Oktober („Schleife neben dem passenden Abschnitt“). Die Seite „Anleitungen“ bleibt. Basti fand die Kästen generisch und störte sich daran, dass alle Clips gleichzeitig starteten. | [website/README.md](website/README.md); Bastis Nachricht im Thread „Designsystem in alle Oberflächen“, 13. Oktober 18:29 |
| 13. Oktober 2026 | Nach dem Preis ist das zweite Argument auf der Website, dass die Daten das Gerät nicht verlassen: Der Abschnitt Datenschutz steht direkt nach den Kosten und heißt „Deine Stimme bleibt auf deinem Rechner.“ Belegt ist das für Mac und Linux mit einem lokalen Modell (Übersetzen geht dabei noch nicht); mit OpenAI geht die Aufnahme weiter an OpenAI, das sagt die Seite auch. Das iPhone kommt dazu, sobald die iOS-App mit Erkennung auf dem Gerät veröffentlicht ist, die lokale Übersetzung am Mac mit dem nächsten Mac-Kandidaten. | [website/README.md](website/README.md); Bastis Nachricht im Thread „Designsystem in alle Oberflächen“, 13. Oktober 16:29 |
| 13. Oktober 2026 | Am Mac zeigen Menü und Einstellungen künftig sichtbar, ob OpenAI oder der eigene Server transkribiert, mit einer Wahl „OpenAI / Eigener Server“, und die Übersetzung läuft auch lokal, ohne OpenAI, mit Apples Übersetzung auf dem Gerät (ab macOS 15; unter macOS 14 bleibt der bisherige Dienst). Beides kommt in den nächsten Mac-Kandidaten. | [ROADMAP](ROADMAP.md#track-macos); Bastis Nachricht im iOS-Thread, 13. Oktober 14:26 |
| 13. Oktober 2026 | Aufnahmen, deren Text nicht ankam, gelten 24 Stunden (höchstens die fünf neuesten) und werden danach gelöscht, auch wenn sie nie zugestellt wurden. Die Repo-Regel „die einzige Aufnahme nie löschen“ wird daran angepasst; die Apps verhalten sich schon so. | [AGENTS.md](AGENTS.md#behavioral-invariants), [PRIVACY.md](PRIVACY.md); Thread „Projektübersicht und offene Punkte“, 13. Oktober 11:04 |
| 13. Oktober 2026 | Die CI zieht vor dem Ende des macOS-14-Runners (2. November) um: Der Kompatibilitätsjob prüft die älteste Xcode-16-Toolchain auf macOS 15, und die CI baut die iPhone-App auf macOS 26 statt des alten Tastatur-Prototyps. Die offenen Dependabot-Updates (Rust-Bibliotheken für Linux, GitHub-Aktionen) werden geprüft und übernommen, und Altlasten im Repo (alte Zweige, Entwürfe) werden aufgeräumt, nachdem gesichert ist, dass keine ungemergte Arbeit verloren geht. | [CHECKS.md](CHECKS.md); Thread „Projektübersicht und offene Punkte“, 13. Oktober 11:04 |
| 13. Oktober 2026 | Fehler aus den Apps kommen nur über „Fehler melden …“ zu uns: Die App öffnet das Kontaktformular des Supports mit einem kurzen Bericht (Version, System, letzter Fehler, Auszug aus dem lokalen Protokoll, nie Text, Audio oder Schlüssel), den die Person sieht, ändern kann und selbst abschickt. Kein automatisches Fehlersammeln, keine zentrale Fehlerdatenbank, „kein Tracking“ bleibt. Das Support-Backend zeigt die Berichte gruppiert nach Fehler und meldet seine eigenen Fehler per Mail an Basti, mit einem Protokoll ohne IP-Adressen. | [Fehler melden](docs/fehler-melden.md); Thread „Support für die App“, 13. Oktober 09:19 |
| 13. Oktober 2026 | Übersetzen soll auch lokal gehen und in den Einstellungen soll sichtbar sein, ob OpenAI oder der eigene Server arbeitet (Bastis Wunsch). Auf dem iPhone übersetzt dafür Apples Übersetzung auf dem Gerät (offline, kostenlos, ab iOS 26), wählbar wie die Erkennung; die Einstellungen nennen den Dienst „OpenAI“ oder „Eigener Server“. Die Mac-App bekommt dasselbe im Track macOS. | [ROADMAP](ROADMAP.md#track-ios); Bastis Nachricht im Thread „iOS-Beta“, 13. Oktober 14:26 |
| 13. Oktober 2026 | iOS-Tests am iPhone brauchen kein „Go“ mehr: Claude spielt Testfassungen selbst auf Bastis iPhone und testet dort automatisch, auch mit echten Diktaten über Mikrofon und OpenAI (je Lauf wenige Anfragen, rund 0,1 Cent pro Diktat). Vorher prüft der Mac jede Fassung im Simulator mit Screenshots. Basti schaut nur noch kurz auf das Doppeltippen auf die Rückseite, das sich nicht fernsteuern lässt. Veröffentlichen, TestFlight, Signatur-Änderungen und Schlüssel bleiben bei seinem Wort. | [CHECKS](CHECKS.md#ios-app); Karte „Ja, selbst“ im Thread „iOS-Beta“, 13. Oktober 14:25 |
| 13. Oktober 2026 | Die Erklärvideos werden 3D-Animationen in Pixel-Optik statt Folien: Blink macht jeden Schritt in einer durchgehenden Szene aus Pixelwürfeln selbst vor, unten steht der Schritt in wenigen Worten. Basti fand die bisherigen Clips zu sehr wie schnell wechselnde Folien und hat den 3D-Probeclip zur iPhone-Rückseite abgenommen („das war killer, passt“); alle sechs Clips werden so gebaut. Sobald er mit dem Ergebnis zufrieden ist, kommen sie auf die Website. | [ROADMAP](ROADMAP.md#plattformübergreifend); Thread „Erklärvideos mit Blink“, 13. Oktober 11:06 und 14:10 |
| 13. Oktober 2026 | Blinks Stimme ist eine winzige, helle, freche Kunststimme: OpenAI-Stimme „nova“ mit der Anweisung, wie eine kleine Figur zu sprechen, danach höher und schneller gestellt (Probe L). Basti hat natürliche Stimmen verworfen („Blink ist ja kein Mensch“) und aus drei Runden mit 21 Proben L gewählt. | [ROADMAP](ROADMAP.md#plattformübergreifend); Thread „Erklärvideos mit Blink“, 13. Oktober 08:01 |
| 13. Oktober 2026 | Apples Spracherkennung auf dem iPhone (SpeechAnalyzer, ab iOS 26, auf dem Gerät, ohne Schlüssel und ohne Kosten) wird als Option der iOS-App ausprobiert und am iPhone mit OpenAI verglichen. Veröffentlicht wird dabei nichts. Reicht die Qualität nicht, ist ein Whisper-Modell in der App (WhisperKit, rund 600 MB) der nächste Kandidat. | [ROADMAP](ROADMAP.md#track-ios); Karte „Testen“ im Projektchat 13. Oktober |
| 12. Oktober 2026 | Mac-Beta 12 veröffentlicht: Pre-Release `v0.1.0-beta.12` mit Build 12 aus `2d8d4ed` (eigener Server, neue Diktatanzeige, Sicherheitsprüfung); README, Anleitung und Website zeigen darauf. `v0.1.0-beta.10` bleibt als ältere Beta stehen. | [Nachweis](docs/release-plans/evidence/2026-10-12-build12.md#veröffentlichung-als-beta-12-oktober-2026); Bastis „Ja, bitte veröffentlichen“ im Projektchat |
| 12. Oktober 2026 | Blink bekommt schon jetzt eine richtige Stimme: OpenAI-Sprachausgabe mit Bastis eigenem Schlüssel, erzeugt am Mac Mini. Sie ist eine Übergangslösung für etwa sechs Wochen; danach ersetzt eine lokal auf dem Mac Studio erzeugte Stimme sie. Für diese Zeit bringen wir keinen Hinweis auf die KI-Stimme an. Basti hatte die Karte „Mac Studio“ als Grundsatzfrage verstanden und das am selben Tag korrigiert. Solche Aufgaben laufen später lokal auf dem Mac Mini oder Mac Studio. | [ROADMAP](ROADMAP.md#plattformübergreifend); Thread „Erklärvideos mit Blink“, 12. Oktober 15:08 |
| 12. Oktober 2026 | Kurze Erklärvideos mit Blink: je Funktion ein Clip von 10 bis 15 Sekunden, der beeindrucken soll, mit Text im Bild, einer Stimme für Blink und Hintergrundmusik, im Stil des Designsystems (Blink, Tastenkappe und Pegel direkt aus `design/`, gerendert mit dem quelloffenen HyperFrames statt mit HeyGens Gratis-Tarif). Sie kommen an zwei Stellen auf die Website: als kurze Schleife mit Pause-Knopf neben dem passenden Abschnitt der Startseite und gesammelt auf einer eigenen Seite „Anleitungen“. Musik und Effekte werden als Code komponiert und gehören uns. Online nur auf Bastis Wort. Für Gesten (etwa mit drei Fingern wischen zum Einfügen) folgen später hochwertige 3D-Videos, die ab Ende November lokal entstehen, damit alle Rechte bei uns liegen. Blinks Stimme kommt schon jetzt von OpenAI (Eintrag darüber). | [ROADMAP](ROADMAP.md#plattformübergreifend); Karte „Beides“ im Projektchat 12. Oktober |
| 12. Oktober 2026 | Die kurze Startseite (rund 370 Wörter, 0,1 Cent pro Diktat vorn, SEO-Grundlagen) geht mit Bastis Satz unter „Probier es aus“ live, sobald sie und die Anleitung zum lokalen Modell (docs/lokales-modell.md) auf `main` sind. | [website/README.md](website/README.md); Karte „Mit Satz live“ im Projektchat 12. Oktober |
| 12. Oktober 2026 | Die Startseite wird kurz (rund 400 Wörter, fünf Abschnitte) und führt mit 0,1 Cent pro Diktat, weil „lokal kostenlos“ allein OpenDictate nicht mehr unterscheidet. Dazu kommen die SEO-Grundlagen (Titel, Vorschaubild, strukturierte Daten, Sitemap). Live nur auf Bastis Wort. | Karte „Bauen“ im Projektchat 12. Oktober |
| 12. Oktober 2026 | Die umgebaute Website („Diktieren ohne Abo“, Preis vorn) geht sofort live, nicht erst mit Build 11. Bis die Mac-Beta mit eigenem Server veröffentlicht ist, sagt die 0-€-Karte „Unter Linux schon jetzt, am Mac ab der nächsten Version“. Bastis „Jetzt live“ (10:41) ersetzt sein „Mit Build 11“ (10:27). | [website/README.md](website/README.md); Karte „Jetzt live“ im Projektchat 12. Oktober |
| 12. Oktober 2026 | Die nach dem Preis umgebaute Website geht erst live, wenn die Mac-Beta mit eigenem Server (Build 11 oder später) veröffentlicht ist; gebaut wird sie schon jetzt. Bis dahin wäre „lokal kostenlos“ am Mac nicht einlösbar. (Ersetzt durch „Jetzt live“, 10:41.) | [Anleitung lokales Modell](docs/lokales-modell.md); Karte „Mit Build 11“ im Projektchat 12. Oktober |
| 12. Oktober 2026 | Hauptargument nach außen ist der Preis: mit einem Modell auf dem eigenen Rechner kostenlos, mit OpenAI wenige Cent im Monat. Website, README und Release-Texte führen damit; die Website wird darum umgebaut. | [README](README.md); Projektchat 12. Oktober |
| 12. Oktober 2026 | Alle öffentlichen Texte (Website, GitHub, App-Texte) werden überarbeitet, damit sie sich lesen, als hätte ein Mensch sie geschrieben. Maßstab für den Ton: Die App soll Spaß machen und ein gutes Gefühl geben, ohne albern zu sein. Auf allen Plattformen gelten dieselben Begriffe (Tastenkürzel, Nochmal senden, Gesicherte Aufnahmen, du). | Karte „Alles“ im Projektchat 12. Oktober |
| 11. Oktober 2026 | Nach der Sicherheitsprüfung (Code aller Plattformen, support-desk, Cloudflare-Konto, nur lesend) erzwingt die Cloudflare-Zone opendictate.app HTTPS: „Always Use HTTPS“ an, HSTS mit allen Subdomains, Mindest-TLS 1.2; http-Aufrufe auf Website und Support leiten per 301 um. Der Bericht mit Angriffsdetails liegt nur in der Projektbibliothek, nicht im Repo; offene Code-Befunde (Zeilenumbrüche vor dem Einfügen in Terminals, Zwischenablage-Kennzeichen, Schlüsselbund-Details) werden als eigene PRs behoben. | [ROADMAP](ROADMAP.md#plattformübergreifend), Zeile „Sicherheitsprüfung vom 11. Oktober“; Karte „HTTPS-Zwang“ im privaten Projektchat, 11. Oktober |
| 11. Oktober 2026 | Die nächste Beta ist iOS, danach Windows. Beide Tracks laufen parallel weiter, aber iOS geht zuerst an Tester (TestFlight). Vorgaben des iOS-Threads für die erste iOS-Beta, Basti mitgeteilt: Erkennung über OpenAI mit eigenem Schlüssel oder einen eigenen Server (Apples Erkennung auf dem Gerät folgt später); Start über „Auf Rückseite tippen“ oder die Aktionstaste, das Kontrollzentrum folgt später; der alte Tastatur-Prototyp (PR #40) ist geschlossen, sein Zweig bleibt. Hochladen zu TestFlight und das Einladen von Testern brauchen Bastis eigenes Go. | [ROADMAP](ROADMAP.md#track-ios); Projektchat 11. Oktober |
| 11. Oktober 2026 | Die Live-Abnahme der Windows-Beta (Installation, ein Diktat in Editor und Spielchat, beide Kürzel) läuft auf Bastis Windows-PC, wenn die Beta-App fertig ist, und nur mit seinem Go. | [Windows-Plan](docs/windows-plan.md#weg-zur-windows-beta-stand-11-oktober-2026); Karte im Projektchat 11. Oktober |
| 11. Oktober 2026 | Windows läuft ab jetzt parallel zu iOS weiter. Reihenfolge der nächsten Betas: zuerst iOS, danach Windows. Was ohne Windows-Gerät geht, wird jetzt gebaut und offline geprüft; die Live-Abnahme kommt am Ende. | [Windows-Plan](docs/windows-plan.md#weg-zur-windows-beta-stand-11-oktober-2026); Projektchat 11. Oktober |
| 11. Oktober 2026 | Die Website geht live unter opendictate.app, als Cloudflare Worker mit den Dateien eines festen Commits. Cloudflare Web Analytics, das Cloudflare bei kostenlosen Domains von selbst einschaltet, ist für die ganze Domain aus, weil Website und Support „kein Tracking“ zusagen. | [website/README.md](website/README.md#auslieferung); Bastis „website live“ im privaten Projektchat |
| 11. Oktober 2026 | Linux-Beta veröffentlicht: Pre-Release `linux-v0.1.0-beta.1` auf Commit `afa3506` nach Bastis „go release“, ohne vorherigen Durchlauf von `opendictate setup` auf Bastis Linux-Rechner (als bekannte Grenze im Release-Text). Angekündigt wird vorerst nirgends; Reddit-Posts erst, wenn Basti das Thema wieder aufmacht. | [Release](https://github.com/HerrStolzier/OpenDictate/releases/tag/linux-v0.1.0-beta.1); Projektchat 11. Oktober |
| 11. Oktober 2026 | Auf Macs ohne Notch ist die schwebende Pille unter der Menüleiste der Standard; die flache Pille in der Menüleiste und „Aus“ bleiben Einstellungen. Ersetzt den Standard aus der Zeile zu den parallelen Design-Punkten. Anlass: Basti hat beide Varianten live ausprobiert und „schwebend“ gewählt. | [docs/remaining-acceptance.md](docs/remaining-acceptance.md); Projektchat 11. Oktober |
| 11. Oktober 2026 | Name, Wortmarke, Blink und App-Icons sind von der MIT-Lizenz ausgenommen; der Quellcode bleibt MIT. Berichte, Links und unveränderte Kopien sind erlaubt, veränderte Versionen brauchen einen eigenen Namen und ein eigenes Icon. Anlass: Schutz der bezahlten, signierten App vor Nachbauten unter gleichem Namen. Keine eingetragene Marke; das wäre ein eigener späterer Schritt. | [TRADEMARKS.md](TRADEMARKS.md); Karte im privaten Projektchat |
| 11. Oktober 2026 | Die offenen Design-Punkte laufen parallel statt nacheinander: Mac-Diktatanzeige, Linux-Leiste mit englischen Markentexten und die Website auf Basis der Beta-Website. Für Macs ohne Notch ist die Anzeige mittig in der Menüleiste der Standard, weil sie dort nichts verdeckt; eine schwebende Anzeige unter der Menüleiste und „Aus“ sind Einstellungen. Im Live-Test am 11. Oktober hat Basti die Anzeige in der Menüleiste bestätigt („schön klein, aber groß genug, dass man sie sieht“); sie bleibt Standard. (Standard am selben Tag ersetzt, siehe die neuere Zeile zur schwebenden Pille.) Anlass: Bastis Sorge, eine schwebende Anzeige verdecke die Browserleiste. Build 9 und die Betas bleiben unverändert. | [ROADMAP](ROADMAP.md#track-macos); Gespräch im privaten Projektchat |
| 11. Oktober 2026 | Mac-Beta startet („Beta los“). Beta-Kandidat ist Build 10 aus `a1903a9` (Einzeltasten und Kürzel-Abfrage, Übersetzung), nicht mehr Build 9; der eigene Server folgt mit der nächsten Version. Jede Veröffentlichung und Ankündigung bekommt weiter ein eigenes Go; der Pre-Release `v0.1.0-beta.10` ist am 11. Oktober mit Bastis Go veröffentlicht. | [Build-10-Nachweis](docs/release-plans/evidence/2026-10-11-build10.md); Gespräch im privaten Projektchat |
| 11. Oktober 2026 | Der Support-Agent schreibt seine Antwortentwürfe weiter mit OpenAI. Cloudflare Workers AI wurde als Alternative recherchiert (kein zweiter Auftragsverarbeiter, günstiger) und nicht gewählt. Der Agent bleibt aus, bis der Auftragsverarbeitungsvertrag mit OpenAI abgeschlossen ist; Basti versendet jede Antwort weiterhin selbst. | [ROADMAP](ROADMAP.md#plattformübergreifend); Karte im privaten Projektchat |
| 11. Oktober 2026 | Basti liest und mergt keine PRs mehr. Fertige, von critic geprüfte PRs mit grüner CI mergt der Workflow „Auto-Merge“ selbst; PRs, die Workflow-Dateien ändern, mergt Claude. Als Entwurf bleibt ein PR nur, wenn er auf ein Ereignis wartet (Release, Livegang). | [CLAUDE.md](CLAUDE.md); Karte im privaten Projektchat |
| 11. Oktober 2026 | Die Linux-Beta bekommt vor ihrem Pre-Release zwei offene Punkte: eigener Server als Stufe 1 für ein lokales Modell (kostenlos, gleiche Begriffe und Regeln wie auf dem Mac) und die geführte Einrichtung `opendictate setup` mit Kürzel-Abfrage (Super+D, F9, rechte Alt nur bei US-Layout). Anlass: Bastis Auftrag „Mach alle offenen To-Dos parallel fertig“; die Abfrage aus der Entscheidung vom 9. Oktober kommt damit für Linux in das kostenlose CLI. Pre-Release und Ankündigungen warten weiter auf Bastis eigenes Go. | [ROADMAP](ROADMAP.md#track-linux); Projektchat 11. Oktober |
| 11. Oktober 2026 | Diktier-Ablauf der iOS-App für die erste Beta: Auslösen per Aktionstaste, Rückseite oder Kontrollzentrum nimmt im Hintergrund auf, das Ergebnis kommt in die Zwischenablage, der Nutzer fügt selbst ein. Keine eigene Tastatur mit Vollzugriff und kein Diktieren nur in der App. Löst den Wunsch vom 29. September 2026 ab, direkt in das Feld anderer Apps einzufügen. | [iOS-Konzept](docs/ios-konzept.md); Karte im privaten Projektchat |
| 11. Oktober 2026 | Der Support geht live: Kontaktformular, Impressum und Datenschutz unter support.opendictate.app, Mails an support@opendictate.app landen als Ticket im Dashboard, das nur nach Cloudflare-Anmeldung erreichbar ist. Der KI-Agent bleibt aus. | [PR #66](https://github.com/HerrStolzier/OpenDictate/pull/66); Bastis Freigabe im privaten Projektchat |
| 11. Oktober 2026 | Cloudflare-Einstellungen (DNS, Zugangsschutz, Speicher) richtet Claude über Cloudflares offiziellen API-Connector selbst ein; Änderungen fragen vorher nach, Deploys weiterhin nur mit ausdrücklichem OK. | [PR #66](https://github.com/HerrStolzier/OpenDictate/pull/66); Karte im privaten Projektchat |
| 11. Oktober 2026 | Support-Mails laufen nur über Cloudflare: Empfang mit Email Routing, Antworten direkt aus dem Support-Dashboard über Cloudflare Email Service (braucht Workers Paid, 5 $ im Monat). Kein zusätzlicher Mail-Anbieter, keine Kopie der Anfragen in ein Postfach. | [PR #66](https://github.com/HerrStolzier/OpenDictate/pull/66); Karte im privaten Projektchat |
| 11. Oktober 2026 | Die Domain für Website und Support wird opendictate.app (bei Cloudflare, wo Worker und Email Routing liegen); opendictate.com ist anderweitig registriert. | [PR #66](https://github.com/HerrStolzier/OpenDictate/pull/66); Gespräch im privaten Projektchat |
| 10. Oktober 2026 | Die Empfehlung in der Mac-Kürzel-Abfrage hängt von der Tastatur ab: Fn halten bei MacBook- oder kompakter Apple-Tastatur, rechte Wahltaste bei Apple-Tastatur mit Ziffernblock (Fn liegt dort weit rechts) oder Tastatur eines anderen Herstellers. Anlass: Bastis Live-Test mit der großen Apple-Tastatur. | [ROADMAP](ROADMAP.md#plattformübergreifend); Gespräch im privaten Projektchat |
| 9. Oktober 2026 | Die neue Diktatanzeige der Mac-App wird vorgezogen: Statt des heutigen Fensters zeigt eine kleine Anzeige an der Notch mit Blink den Stand des Diktats und schließt sich bei Erfolg von selbst; „Beenden“ kommt ins Menü der Menüleiste. Entwurf sofort, Bau gleich nach dem Start der Mac-Beta und vor der Linux-Leiste. Anlass: Bastis Test, im heutigen Fenster stehen zu viele gleich starke Elemente und „Beenden“ ist versteckt. Build 9 und die Beta bleiben unverändert. | [design/README.md](design/README.md), [ROADMAP](ROADMAP.md#track-macos); Karte im privaten Projektchat |
| 9. Oktober 2026 | Der Entwurf der Startseite im neuen Design ist abgenommen. Er übernimmt die Beta-Texte der Website; Notch-Anzeige und Blink sind als Vorschau gekennzeichnet. Eingebaut wird er nach dem Merge der Beta-Website; vor der Veröffentlichung fehlt noch ein Impressum. | [design/README.md](design/README.md); Gespräch im privaten Projektchat |
| 9. Oktober 2026 | Ein lokales Modell statt OpenAI wird eine kostenlose Funktion, keine bezahlte. Umsetzung als „Eigener Server“: Ein Server auf demselben Rechner bekommt keinen API-Schlüssel und braucht keinen; andere Server nur über `https://` und mit dem gespeicherten Schlüssel; eine ungültige Adresse fällt nie auf OpenAI zurück. Zuerst die Adresse (Mac und Linux), ein mitgeliefertes Modell erst später. Build 9 bleibt der Beta-Kandidat. | [ROADMAP](ROADMAP.md#plattformübergreifend), [PR #70](https://github.com/HerrStolzier/OpenDictate/pull/70); Gespräch im privaten Projektchat |
| 9. Oktober 2026 | Das Designsystem „OpenDictate“ aus Claude Design wird die gemeinsame Quelle für das Aussehen aller Oberflächen (Kopie und Generator unter `design/`). Reihenfolge der Umstellung: Website (nach dem Merge der Beta-Website), Linux-Leiste, Support-Formular und Dashboard beim Livegang, Mac-App nach dem Start der Mac-Beta, iOS mit seinem Track, Windows zuletzt. Die Betas bleiben in der heutigen Optik. | [design/README.md](design/README.md); Karte im privaten Projektchat |
| 9. Oktober 2026 | Kürzel-Abfrage nach der Installation wird Funktion der fertigen, bezahlten App: zwei bis drei recherchierte Vorschläge je Plattform, die Empfehlung vorausgewählt, eigenes Kürzel möglich. Alle empfohlenen Vorschläge übernommen (macOS Fn halten, Linux Super+D, Windows Strg+Win halten, iOS Aktionstaste, Android Mikrofon-Taste der Tastatur; Liste in der ROADMAP). Die dafür nötige Technik für Einzeltasten und Halten-zum-Sprechen wird gebaut, zuerst auf macOS. Die laufenden Betas bleiben unverändert. | [ROADMAP](ROADMAP.md#plattformübergreifend); Gespräch im privaten Projektchat |
| 8. Oktober 2026 | Die Linux-Beta erscheint auf Englisch: Das Programm spricht die Systemsprache (Deutsch oder Englisch), die Anleitung gibt es auf Englisch und Deutsch, angekündigt wird in englischsprachigen Communities (r/omarchy, r/hyprland). Veröffentlichung und Ankündigung nur nach Bastis Go. | [Linux-Anleitung](linux/README.md); Gespräch im privaten Projektchat |
| 8. Oktober 2026 | Reihenfolge der Betas: Linux und macOS werden jetzt zur Beta gebracht, iOS danach. Linux beginnt mit Anleitung und installierbarem Arch-Paket. | [ROADMAP](ROADMAP.md#track-linux); Gespräch im privaten Projektchat |
| 8. Oktober 2026 | Der Livegang des Supports wartet auf die neue Marke: Domain und Supportadresse kommen von dort. Bis dahin wird nichts eingerichtet oder veröffentlicht; die erste Version bleibt ein Entwurf. | [PR #56](https://github.com/HerrStolzier/OpenDictate/pull/56), [ROADMAP](ROADMAP.md#plattformübergreifend); Gespräch im privaten Projektchat |
| 8. Oktober 2026 | Support: eigenes kleines Backend statt fertiger Ticketsoftware. Kontaktformular und Supportadresse werden Tickets, Dashboard nur für Basti, ein Agent sortiert und schreibt nur Entwürfe, Basti entscheidet und versendet; KI-Chatbot später als weiterer Eingang. Produktneutral für spätere Apps, eigenes privates Repository; die Website bleibt statisch, das Formular schickt nur an das Backend. Grundlage: Support-Richtung seit dem 12. September (E-Mail zuerst, später gemeinsamer KI-Support). | [ROADMAP](ROADMAP.md#plattformübergreifend); Notizen nur lokal bei Basti |
| 8. Oktober 2026 | Alle fünf Plattformen laufen parallel als eigene Tracks; jeder Track endet in einer Beta; Einzelfall-Live-Tests übernehmen Beta-Nutzer. Preismodell: offener Code, CLI gratis, fertige App einmalig bezahlt. Gaming ist ein Anwendungsfall. Die Regel „eine Plattform zur Zeit“ und die Mac-Stufen 3 und 4 im alten Umfang entfallen. Verbrauchsanzeige in der App als plattformübergreifender Wunsch aufgenommen, nicht beauftragt ([ROADMAP](ROADMAP.md#plattformübergreifend)). | [Neuordnung 8. Oktober](docs/roadmap-neuordnung-2026-10-08.md) |
| 5. Oktober 2026 | Linux wird aktive Plattform mit Schwerpunkt Übersetzung nach dem Sprechen; Echtzeit erst als möglicher zweiter Schritt. Aus `rescue/grok-clone-2026-09` nur drei Härtungen übernommen (PR #46). | [Übersetzungsplan](docs/linux-live-translation-plan.md) |
| 2. Oktober 2026 | Eine Plattform zur Zeit, Stufe 6 „Launch & Zuhören“, iOS zurückgestellt (alle drei am 8. Oktober abgelöst). Go-Regel für Live-Tests; APPROVALS.md ins Archiv. Zielgruppe und Kostenargument; konfigurierbarer Endpunkt; Provider-Vertrag. Plan 3 als Eigennutzung, Plan 5 als Beta-Release. | [Neuordnung 2. Oktober](docs/roadmap-neuordnung-2026-10-02.md), [Plan-4-Notiz](docs/plan4-aenderungen-2026-10-02.md) |
| 29. September 2026 | Eigenständige, spielerische Markenidentität als langfristiges Ziel. | oben, Abschnitt Marke |
| 28. September 2026 | Windows: öffentliche Verteilung vorbereiten (Ziel B). | [Windows-Plan](docs/windows-plan.md) |
| 26. September 2026 | Streaming als gewünschte spätere Erweiterung; Gaming-Shortcut mit höchstens zwei Tasten (Textchat in World of Warcraft). | [ROADMAP](ROADMAP.md#plattformübergreifend) |
| 25. September 2026 | Erster Mac-Release nur für Apple Silicon. | [Plan 2](docs/release-plans/02-verteilbares-mac-paket.md) |
| 16. September 2026 | Abnahme nach Feldtypen und Situationen, nicht nach Lieblings-Apps. | [Kompatibilitätsmatrix](docs/compatibility-matrix.md) |
| 12. September 2026 | Reihenfolge Mac → Windows → Linux → iOS → Android (am 2. Oktober aufgehoben). Geschäftsmodell-Notiz außerhalb des Repositorys: offener Code, fertige App einmalig, keine Basis/Pro-Aufteilung (am 8. Oktober hier übernommen). | [Windows-Plan](docs/windows-plan.md); Notiz nur lokal bei Basti |

Frühere Freigaben liegen im [Archiv](docs/archive/APPROVALS.md) und werden
nicht mehr gepflegt.

## Zuständige Quellen

[AGENTS](AGENTS.md) enthält technische Invarianten, [CHECKS](CHECKS.md) die
Prüfwege, [ROADMAP](ROADMAP.md) die Tracks mit den nächsten Schritten,
[remaining-acceptance](docs/remaining-acceptance.md) den belegten Stand je
Plattform. Produktentscheidungen hier nur bei geänderter Entscheidung
aktualisieren; Testergebnisse und laufende Aufgaben gehören nicht hierher.

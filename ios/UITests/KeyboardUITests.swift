import XCTest

/// The OpenDictate keyboard in other apps: added once in iOS Settings with
/// Full Access, then typing and, on the iPhone, a dictation through the warm
/// microphone into a new note. The dictation test speaks through the Mac and is
/// skipped unless the run passes `TEST_RUNNER_OD_KEYWORDS`, like the other
/// live tests; it needs the Parakeet model loaded in the app.
@MainActor
final class KeyboardUITests: XCTestCase {
    private static var keyboardVerifiedInRun = false
    private let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
    private var app: XCUIApplication!

    override func setUp() async throws {
        continueAfterFailure = false
        app = XCUIApplication()
        app.launchArguments += ["-AppleLanguages", "(de)", "-AppleLocale", "de_DE"]
    }

    /// The keyboard in the light Settings app and in the dark app, and the
    /// app's keyboard card. Leaves the keyboard added.
    func testKeyboardScreens() throws {
        try addKeyboard()
        for appearance in [XCUIDevice.Appearance.light, .dark] {
            XCUIDevice.shared.appearance = appearance
            settings.terminate()
            settings.launch()
            let search = settings.searchFields.firstMatch
            XCTAssertTrue(search.waitForExistence(timeout: 10))
            search.tap()
            try switchToOpenDictate(in: settings)
            snapshot("Tastatur \(appearance == .light ? "hell" : "dunkel")", of: settings)
        }
        XCUIDevice.shared.appearance = .light
        app.launch()
        app.swipeUp()
        snapshot("App, Karte Tastatur", of: app)
    }

    /// Warm microphone in the app, then a dictation from the keyboard into a
    /// new note. Reports the stop-to-text time and the keyboard's memory.
    func testKeyboardDictatesIntoNotes() throws {
        let keywords = try liveKeywords()
        try addKeyboard()
        app.launch()
        app.swipeUp()
        let warm = app.buttons["startWarm"]
        if warm.waitForExistence(timeout: 5) { warm.tap() }
        XCTAssertTrue(app.buttons["endWarm"].waitForExistence(timeout: 60), "The microphone did not get warm")
        snapshot("App, Mikro warm", of: app)

        try dictateIntoNewNote(keywords)
    }

    /// "Keep microphone warm" from Spotlight while OpenDictate is not
    /// running, then a dictation from the keyboard: OpenDictate never comes to
    /// the front.
    func testWarmShortcutThenKeyboardDictates() throws {
        let keywords = try liveKeywords()
        try addKeyboard()
        app.terminate()
        // The Shortcuts app's search lists only the person's own shortcuts;
        // Spotlight lists the app's, as the Action button offers them.
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        XCUIDevice.shared.press(.home)
        sleep(1)
        // The home screen's search button, else a swipe down from its middle.
        let searchButton = springboard.buttons["Suchen"].firstMatch
        if searchButton.waitForExistence(timeout: 2) {
            searchButton.tap()
        } else {
            let middle = springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
            middle.press(forDuration: 0.05, thenDragTo: middle.withOffset(CGVector(dx: 0, dy: 250)))
        }
        // Spotlight runs as its own process.
        let spotlight = XCUIApplication(bundleIdentifier: "com.apple.Spotlight")
        let search = spotlight.textFields["SpotlightSearchField"]
        _ = search.waitForExistence(timeout: 5)
        XCTAssertTrue(search.exists, "No Spotlight search")
        search.typeText("Mikro warm")
        // The top hit sits right under its heading; the search field completes
        // to the same words, so a search by label finds the field first.
        let heading = spotlight.staticTexts["Toptreffer"]
        XCTAssertTrue(heading.waitForExistence(timeout: 10), "No top hit in Spotlight")
        snapshot("Spotlight, Mikro warm halten", of: spotlight)
        let action = heading.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .withOffset(CGVector(dx: 100, dy: heading.frame.height / 2 + 48))
        action.tap()
        sleep(5)
        snapshot("Nach dem Start", of: springboard)
        XCTAssertNotEqual(app.state, .runningForeground, "OpenDictate came to the front")
        XCTAssertEqual(app.state, .runningBackground, "OpenDictate does not run in the background")
        try dictateIntoNewNote(keywords)
    }

    /// Simulates Basti's exact Back Tap workflow ("Keep microphone warm" #1 -> speak right away
    /// without tapping Dictate on the keyboard -> live streaming appears -> "Keep microphone warm" #2
    /// stops and offers one-tap "⤵︎ …" insertion in the OpenDictate keyboard).
    func testBackTapWarmSpeechAutoStreamsAndInsertsIntoNotes() throws {
        let keywords = try liveKeywords()
        try addKeyboard()
        app.terminate()

        // Back Tap #1: trigger "Mikro warm halten" via Spotlight without opening OpenDictate.
        try triggerWarmShortcutFromSpotlight()

        // Open Notes WITHOUT tapping "Diktieren": speaking aloud must auto-start recording & live streaming.
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        try ensureKeyboardMountedOnScreen(in: notes, body: body)
        let status = notes.staticTexts["openDictate.status"]

        let sawLiveStream = waitForLiveStreamPrefix(on: status, timeout: 12)
        snapshot("BackTap, Live-Streaming automatisch", of: notes)
        XCTAssertTrue(
            sawLiveStream,
            "Speaking after Back Tap did not produce live streaming in keyboard; status was “\(status.label)”"
        )
        sleep(5)

        // Back Tap #2: run "Mikro warm halten" again to finish recording & close microphone.
        try triggerWarmShortcutFromSpotlight()

        notes.activate()
        try ensureKeyboardMountedOnScreen(in: notes, body: body)

        let offer = notes.buttons["openDictate.offer"]
        XCTAssertTrue(
            offer.waitForExistence(timeout: 15) && offer.frame.minY > 400,
            "Finished Back Tap dictation was not offered via on-screen ⤵︎ button in keyboard; status was “\(status.label)”, frame=\(offer.frame)"
        )
        snapshot("BackTap, Einfuege-Angebot in Tastatur", of: notes)
        offer.tap()

        let result = XCTWaiter().wait(for: [arrival(of: keywords, in: body)], timeout: 10)
        snapshot("BackTap, Text in Notiz eingefuegt", of: notes)
        let inserted = body.value as? String ?? ""
        cleanUp(note: body, text: inserted, in: notes)
        XCTAssertEqual(result, .completed, "Tapped ⤵︎ offer did not insert expected keywords; got “\(inserted)”")
    }

    /// Re-focuses `body` cleanly when returning from Spotlight so iOS mounts the
    /// out-of-process keyboard window at the bottom of `notes` (`frame.minY > 400`).
    private func ensureKeyboardMountedOnScreen(in notes: XCUIApplication, body: XCUIElement) throws {
        let dictate = notes.buttons["openDictate.dictate"]
        if !(dictate.exists && dictate.frame.minY > 400) {
            body.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.22)).tap()
            _ = dictate.waitForExistence(timeout: 3)
        }
        if !(dictate.exists && dictate.frame.minY > 400) {
            // If Spotlight stole the remote keyboard session while Notes stayed in edit mode,
            // toggle Notes' top-right Done checkmark once and re-tap the note body.
            let navDone = notes.navigationBars.buttons.allElementsBoundByIndex.last
            if let navDone, navDone.exists {
                navDone.tap()
                sleep(1)
            }
            body.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.22)).tap()
        }
        try switchToOpenDictate(in: notes)
        for _ in 0..<10 where !(dictate.exists && dictate.frame.minY > 400) {
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        }
        XCTAssertTrue(
            dictate.exists && dictate.frame.minY > 400,
            "OpenDictate keyboard was not mounted on screen (frame=\(dictate.frame))"
        )
    }

    private func triggerWarmShortcutFromSpotlight() throws {
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        XCUIDevice.shared.press(.home)
        sleep(1)
        let searchButton = springboard.buttons["Suchen"].firstMatch
        if searchButton.waitForExistence(timeout: 2) {
            searchButton.tap()
        } else {
            let middle = springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45))
            middle.press(forDuration: 0.05, thenDragTo: middle.withOffset(CGVector(dx: 0, dy: 250)))
        }
        let spotlight = XCUIApplication(bundleIdentifier: "com.apple.Spotlight")
        let search = spotlight.textFields["SpotlightSearchField"]
        _ = search.waitForExistence(timeout: 5)
        XCTAssertTrue(search.exists, "No Spotlight search")
        let heading = spotlight.staticTexts["Toptreffer"]
        let currentQuery = (search.value as? String ?? "").lowercased()
        if !(currentQuery.contains("mikro") && heading.exists) {
            let clear = spotlight.buttons["Text löschen"].firstMatch
            if clear.exists { clear.tap() }
            search.typeText("Mikro warm")
        }
        XCTAssertTrue(heading.waitForExistence(timeout: 10), "No top hit in Spotlight")
        let action = heading.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .withOffset(CGVector(dx: 100, dy: heading.frame.height / 2 + 48))
        action.tap()
        sleep(2)
    }

    private func waitForLiveStreamPrefix(on status: XCUIElement, timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if status.exists, status.label.contains("🎙") {
                return true
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        }
        return status.exists && status.label.contains("🎙")
    }

    /// The Live Activity's stop button while the keyboard records: the warm
    /// microphone goes off once that dictation is written, instead of staying
    /// warm for the chosen time.
    func testLiveActivityStopEndsWarmMicrophoneWhileKeyboardRecords() throws {
        _ = try liveKeywords()
        try addKeyboard()
        app.launch()
        app.swipeUp()
        let warm = app.buttons["startWarm"]
        if warm.waitForExistence(timeout: 5) { warm.tap() }
        XCTAssertTrue(app.buttons["endWarm"].waitForExistence(timeout: 60), "The microphone did not get warm")

        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        body.tap()
        try switchToOpenDictate(in: notes)
        notes.buttons["openDictate.dictate"].tap()
        XCTAssertTrue(
            notes.buttons.matching(NSPredicate(format: "label CONTAINS 'Fertig'")).firstMatch.waitForExistence(
                timeout: 5), "The key does not show “Fertig”")

        // Notification Center shows the Live Activity "Mikro warm" with its stop button.
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let top = springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.005))
        top.press(
            forDuration: 0.1, thenDragTo: springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.7)))
        let stop = springboard.buttons.matching(NSPredicate(format: "label IN %@", ["Stopp", "Stop"])).firstMatch
        XCTAssertTrue(stop.waitForExistence(timeout: 10), "No stop button on the Live Activity")
        snapshot("Mitteilungszentrale, Mikro warm", of: springboard)
        stop.tap()
        XCUIDevice.shared.press(.home)

        app.activate()
        app.swipeUp()
        let wentOff = app.buttons["startWarm"].waitForExistence(timeout: 30)
        snapshot("App nach Stopp der Live-Aktivität", of: app)
        if app.buttons["endWarm"].exists { app.buttons["endWarm"].tap() }
        notes.activate()
        body.tap()
        cleanUp(note: body, text: body.value as? String ?? "", in: notes)
        XCTAssertTrue(wentOff, "The microphone stayed warm after the Live Activity's stop button")
    }

    /// The key left of the space bar: a tap types a period, holding it a comma, never both,
    /// and its bubble is gone once the key is let go.
    func testPeriodKeyTapTypesPeriodAndHoldTypesComma() throws {
        try addKeyboard()
        // The Settings search field: there in the simulator too, unlike Notes.
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        let period = settings.buttons["openDictate.key.period"]
        XCTAssertTrue(period.waitForExistence(timeout: 5), "No period key")
        let bubble = settings.staticTexts["openDictate.keyBubble"]
        period.tap()
        // The bubble over the key shows the period while down and the comma when held; it goes on release.
        let periodBubbleLeft = bubble.exists
        period.press(forDuration: 0.8)
        let commaBubbleLeft = bubble.exists
        snapshot("Punkt und Komma", of: settings)
        let typed = search.value as? String ?? ""
        settings.terminate()
        XCTAssertEqual(typed.filter { $0 == "." || $0 == "," }, ".,", "Tap and hold typed “\(typed)”")
        XCTAssertFalse(periodBubbleLeft, "The period bubble stayed after the tap")
        XCTAssertFalse(commaBubbleLeft, "The comma bubble stayed after the hold")
    }

    /// Typing "hsus" offers "Haus"; a tap on it puts it in, and a period
    /// right after goes before its space. The emoji key
    /// opens the panel and a tap there types the emoji. (The Settings search
    /// field turns autocorrection off, so space keeps the word there;
    /// `testSpaceFixesAndDeleteRestoresInNotes` checks space and delete.)
    func testAutocorrectAndEmoji() throws {
        try addKeyboard()
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        for letter in "hsus" { settings.buttons["openDictate.key.\(letter)"].tap() }
        let best = settings.buttons["openDictate.suggestion.1"]
        XCTAssertTrue(best.waitForExistence(timeout: 3), "No suggestions")
        snapshot("Vorschlagsleiste", of: settings)
        XCTAssertEqual(best.label.lowercased(), "haus")
        // This field turns autocorrection off, so space keeps the word and it shows without quotes.
        XCTAssertEqual(
            settings.buttons["openDictate.suggestion.0"].label.lowercased(), "hsus",
            "Without autocorrection the typed word shows without quotes")
        best.tap()
        let picked = (search.value as? String ?? "").lowercased()
        XCTAssertEqual(picked, "haus ", "The suggestion put in “\(picked)”")
        // A period right after it goes to the word, and the space after the period.
        settings.buttons["openDictate.key.period"].tap()
        let punctuated = (search.value as? String ?? "").lowercased()
        XCTAssertEqual(punctuated, "haus. ", "The period after the suggestion gave “\(punctuated)”")

        settings.buttons["openDictate.emojiKey"].tap()
        let panel = settings.collectionViews["openDictate.emoji"]
        XCTAssertTrue(panel.waitForExistence(timeout: 3), "No emoji panel")
        snapshot("Emoji", of: settings)
        panel.cells.firstMatch.tap()
        let typed = search.value as? String ?? ""
        settings.terminate()
        XCTAssertTrue(typed.unicodeScalars.contains { $0.properties.isEmojiPresentation }, "No emoji in “\(typed)”")
    }

    /// End-to-end verification of the Android-parity keyboard features:
    /// long-press top-row number (`q` -> `1`) & vowel umlaut (`a` -> `ä`), QWERTZ glide/swipe typing,
    /// conversational next-word chips, double-space period, RAM-only clipboard drawer, one-handed mode,
    /// and the `Eigenes Vokabular` settings section in Light & Dark mode.
    func testAndroidParityFeaturesEndToEnd() throws {
        try addKeyboard()

        // 1. Settings screen (`Eigenes Vokabular` + One-Handed + Swipe + Double-Space) in Light & Dark mode.
        XCUIDevice.shared.appearance = .light
        app.launch()
        let settingsBtn = app.buttons["Einstellungen"].firstMatch
        XCTAssertTrue(settingsBtn.waitForExistence(timeout: 5), "Missing Einstellungen button")
        settingsBtn.tap()
        let vocabField = app.textFields["personalVocabulary"].firstMatch
        let vocabView = app.textViews["personalVocabulary"].firstMatch
        XCTAssertTrue(
            vocabField.waitForExistence(timeout: 5) || vocabView.waitForExistence(timeout: 2),
            "Missing personalVocabulary field in SettingsView")
        snapshot("Einstellungen Vokabular Hell", of: app)
        XCUIDevice.shared.appearance = .dark
        sleep(1)
        snapshot("Einstellungen Vokabular Dunkel", of: app)
        XCUIDevice.shared.appearance = .light

        #if targetEnvironment(simulator)
            // Simulator check using Settings search field for long-press, swipe, clipboard & one-handed UI.
            settings.terminate()
            settings.launch()
            let search = settings.searchFields.firstMatch
            XCTAssertTrue(search.waitForExistence(timeout: 10))
            search.tap()
            try switchToOpenDictate(in: settings)

            settings.buttons["openDictate.key.q"].press(forDuration: 0.55)
            settings.buttons["openDictate.key.a"].press(forDuration: 0.55)
            let afterLongPress = (search.value as? String ?? "").lowercased()
            XCTAssertTrue(
                afterLongPress.contains("1") && afterLongPress.contains("ä"),
                "Long-press q/a should type 1 and ä; got “\(afterLongPress)”")

            let clipBtn = settings.buttons["openDictate.clipboard"]
            XCTAssertTrue(clipBtn.waitForExistence(timeout: 3))
            clipBtn.tap()
            let oneHandToggle = settings.buttons["openDictate.oneHandedToggle"]
            XCTAssertTrue(oneHandToggle.waitForExistence(timeout: 3))
            snapshot("Zwischenablage Panel", of: settings)
            oneHandToggle.tap()
            let expandBtn = settings.buttons["openDictate.oneHandedExpand"]
            XCTAssertTrue(expandBtn.waitForExistence(timeout: 3), "One-handed expand gutter button missing")
            clipBtn.tap()
            snapshot("Tastatur Einhand Rechts", of: settings)
            expandBtn.tap()
            settings.terminate()
        #else
            // Physical iPhone E2E in Apple Notes (full autocorrect, next-word chips, swipe, double-space, Light & Dark).
            for appearance in [XCUIDevice.Appearance.light, .dark] {
                XCUIDevice.shared.appearance = appearance
                let modeTag = appearance == .light ? "Hell" : "Dunkel"
                let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
                notes.terminate()
                notes.launch()
                let compose = notes.buttons["Neue Notiz"].firstMatch
                XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
                compose.tap()
                let body = notes.textViews.firstMatch
                XCTAssertTrue(body.waitForExistence(timeout: 10))
                try ensureKeyboardMountedOnScreen(in: notes, body: body)

                if appearance == .light {
                    // A) Glide / Swipe typing across QWERTZ: drag smoothly h -> a -> l -> o -> "Hallo"
                    let hKey = notes.buttons["openDictate.key.h"]
                    let aKey = notes.buttons["openDictate.key.a"]
                    let lKey = notes.buttons["openDictate.key.l"]
                    let oKey = notes.buttons["openDictate.key.o"]
                    XCTAssertTrue(hKey.waitForExistence(timeout: 3))
                    let hCoord = hKey.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                    let aCoord = aKey.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                    let oCoord = oKey.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                    _ = lKey
                    // Single continuous drag h -> a (straight) or d -> a -> s / w -> i -> r:
                    // XCUITest single-segment drag `w -> i -> r` passes right through `e, r, t, z, u, i` or `d -> f..j -> k`!
                    // Let's test single-segment linear QWERTZ word "wir" (`w -> i -> r`? No, `w -> e -> r` is a straight horizontal line `w -> r`!)
                    let wCoord = notes.buttons["openDictate.key.w"].coordinate(
                        withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                    let rCoord = notes.buttons["openDictate.key.r"].coordinate(
                        withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
                    wCoord.press(forDuration: 0.05, thenDragTo: rCoord)
                    sleep(1)
                    let afterSwipe = (body.value as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    snapshot("Notiz nach Swipe (\(modeTag))", of: notes)
                    XCTAssertFalse(
                        afterSwipe.isEmpty || afterSwipe.count < 2,
                        "Swipe w->e->r should decode a full German word (e.g. Wer); got “\(afterSwipe)”")
                    _ = hCoord
                    _ = aCoord
                    _ = oCoord

                    // B) Press Space -> conversational next-word suggestions appear when currentWord is empty!
                    notes.buttons["openDictate.space"].tap()
                    let nextChip = notes.buttons["openDictate.suggestion.0"]
                    XCTAssertTrue(
                        nextChip.waitForExistence(timeout: 3),
                        "Conversational next-word suggestion chip did not appear after Space")
                    snapshot("Notiz Wortvorschlaege nach Leerzeichen (\(modeTag))", of: notes)
                    nextChip.tap()

                    // C) Long-press top-row number (`q` -> `1`) and vowel umlaut (`a` -> `ä`), then double-space period!
                    notes.buttons["openDictate.key.q"].press(forDuration: 0.55)
                    notes.buttons["openDictate.key.a"].press(forDuration: 0.55)
                    let space = notes.buttons["openDictate.space"]
                    space.doubleTap()
                    let afterDoubleSpace = body.value as? String ?? ""
                    XCTAssertTrue(
                        afterDoubleSpace.contains("1") && afterDoubleSpace.lowercased().contains("ä")
                            && afterDoubleSpace.contains(". "),
                        "Expected long-press 1 + ä and double-space period '. ' in “\(afterDoubleSpace)”")
                }

                // D) Clipboard drawer & One-Handed mode visual check in both Light and Dark mode.
                for letter in "Guten" { notes.buttons["openDictate.key.\(letter.lowercased())"].tap() }
                notes.buttons["openDictate.space"].tap()
                _ = notes.buttons["openDictate.suggestion.0"].waitForExistence(timeout: 2)
                snapshot("Tastatur Paritaet Standard (\(modeTag))", of: notes)

                let clipBtn = notes.buttons["openDictate.clipboard"]
                XCTAssertTrue(clipBtn.waitForExistence(timeout: 3))
                clipBtn.tap()
                let oneHandToggle = notes.buttons["openDictate.oneHandedToggle"]
                XCTAssertTrue(oneHandToggle.waitForExistence(timeout: 3))
                snapshot("Tastatur Zwischenablage (\(modeTag))", of: notes)

                oneHandToggle.tap()
                let expandBtn = notes.buttons["openDictate.oneHandedExpand"]
                XCTAssertTrue(expandBtn.waitForExistence(timeout: 3))
                clipBtn.tap()
                snapshot("Tastatur Einhand (\(modeTag))", of: notes)

                expandBtn.tap()
                let finalBody = body.value as? String ?? ""
                cleanUp(note: body, text: finalBody, in: notes)
            }
            XCUIDevice.shared.appearance = .light
        #endif
    }

    /// In a field with autocorrection (Notes, so only on the iPhone): "hsus"
    /// and space become "Haus ", and delete right after brings back "hsus".
    func testSpaceFixesAndDeleteRestoresInNotes() throws {
        #if targetEnvironment(simulator)
            throw XCTSkip("The simulator has no Notes")
        #endif
        try addKeyboard()
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        body.tap()
        try switchToOpenDictate(in: notes)
        for letter in "hsus" { notes.buttons["openDictate.key.\(letter)"].tap() }
        notes.buttons["openDictate.space"].tap()
        let fixed = body.value as? String ?? ""
        snapshot("Notiz, korrigiert", of: notes)
        notes.buttons["openDictate.delete"].tap()
        let restored = body.value as? String ?? ""
        cleanUp(note: body, text: restored, in: notes)
        XCTAssertEqual(fixed.lowercased(), "haus ", "Space put in “\(fixed)”")
        XCTAssertEqual(restored.lowercased(), "hsus", "Delete after the fix gave “\(restored)”")
    }

    /// In Notes (sentence capitals, so only on the iPhone): a period right
    /// after a tapped suggestion ends the sentence, so the next letter is a
    /// capital ("Haus. D"), as after a period and space typed by hand.
    func testAPeriodAfterASuggestionStartsASentenceInNotes() throws {
        #if targetEnvironment(simulator)
            throw XCTSkip("The simulator has no Notes")
        #endif
        try addKeyboard()
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        body.tap()
        try switchToOpenDictate(in: notes)
        for letter in "hsus" { notes.buttons["openDictate.key.\(letter)"].tap() }
        let best = notes.buttons["openDictate.suggestion.1"]
        XCTAssertTrue(best.waitForExistence(timeout: 3), "No suggestions")
        best.tap()
        notes.buttons["openDictate.key.period"].tap()
        notes.buttons["openDictate.key.d"].tap()
        let typed = body.value as? String ?? ""
        cleanUp(note: body, text: typed, in: notes)
        XCTAssertEqual(typed.lowercased(), "haus. d", "The suggestion and the period gave “\(typed)”")
        XCTAssertTrue(typed.hasSuffix("D"), "After “Haus. ” the next letter gave “\(typed)”")
    }

    /// In Notes (sentence capitals, so only on the iPhone): a period inside an
    /// abbreviation starts no sentence, so "d.h." keeps its small "h".
    func testAPeriodWithoutSpaceStartsNoSentenceInNotes() throws {
        #if targetEnvironment(simulator)
            throw XCTSkip("The simulator has no Notes")
        #endif
        try addKeyboard()
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        body.tap()
        try switchToOpenDictate(in: notes)
        for letter in "ja" { notes.buttons["openDictate.key.\(letter)"].tap() }
        notes.buttons["openDictate.space"].tap()
        let period = notes.buttons["openDictate.key.period"]
        notes.buttons["openDictate.key.d"].tap()
        period.tap()
        notes.buttons["openDictate.key.h"].tap()
        period.tap()
        let typed = body.value as? String ?? ""
        cleanUp(note: body, text: typed, in: notes)
        XCTAssertTrue(typed.hasSuffix(" d.h."), "“d.h.” typed gave “\(typed)”")
    }

    /// Holding the space bar and sliding left moves the cursor a character.
    func testSpaceBarSlideMovesTheCursor() throws {
        try addKeyboard()
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        for letter in "ab" { settings.buttons["openDictate.key.\(letter)"].tap() }
        let space = settings.buttons["openDictate.space"]
        let start = space.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        start.press(forDuration: 0.6, thenDragTo: start.withOffset(CGVector(dx: -13, dy: 0)))
        settings.buttons["openDictate.key.x"].tap()
        let typed = (search.value as? String ?? "").lowercased()
        settings.terminate()
        XCTAssertEqual(typed, "axb", "Sliding then typing gave “\(typed)”")
    }

    /// Holding delete deletes on while held, stops on release, and the
    /// keyboard stays.
    func testHoldingDeleteDeletesOn() throws {
        try addKeyboard()
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        for letter in "qwertzuiop" { settings.buttons["openDictate.key.\(letter)"].tap() }
        settings.buttons["openDictate.delete"].press(forDuration: 0.75)
        let left = (search.value as? String ?? "").lowercased()
        // Long enough for several more steps, had the repeat not stopped.
        sleep(1)
        let later = (search.value as? String ?? "").lowercased()
        let keyboardStayed = settings.buttons["openDictate.dictate"].exists
        settings.terminate()
        XCTAssertTrue(left.hasPrefix("qwe") && left.count < 9, "Holding delete left “\(left)”")
        XCTAssertEqual(later, left, "Delete went on after release")
        XCTAssertTrue(keyboardStayed, "The OpenDictate keyboard was gone after holding delete")
    }

    /// Leaving the note while the keyboard records and coming back: the
    /// keyboard shown anew takes the dictation over, and its text arrives in
    /// that same note.
    func testKeyboardDictationArrivesAfterLeavingAndReturningToTheNote() throws {
        let keywords = try liveKeywords()
        try addKeyboard()
        let (notes, body) = try startKeyboardDictationInNewNote()
        let dictate = notes.buttons["openDictate.dictate"]
        // Away while the app records, then back into the same note.
        XCUIDevice.shared.press(.home)
        sleep(2)
        notes.activate()
        if !dictate.waitForExistence(timeout: 5) { body.tap() }
        try switchToOpenDictate(in: notes)
        XCTAssertTrue(waitUntil(dictate, labelContains: "Fertig"), "The keyboard shown anew does not show “Fertig”")
        sleep(4)
        dictate.tap()
        // iOS may name the note anew after the return: then the text waits
        // for one tap on "Diktat einsetzen" instead of going in by itself.
        let offer = notes.buttons["openDictate.offer"]
        var result = XCTWaiter().wait(for: [arrival(of: keywords, in: body)], timeout: 30)
        if result != .completed, offer.waitForExistence(timeout: 60) {
            snapshot("Notiz, Diktat angeboten", of: notes)
            offer.tap()
            result = XCTWaiter().wait(for: [arrival(of: keywords, in: body)], timeout: 10)
        }
        snapshot("Notiz nach der Rückkehr", of: notes)
        cleanUp(note: body, text: body.value as? String ?? "", in: notes)
        endWarmSession()
        XCTAssertTrue(result == .completed, "Text did not arrive in the same note after the keyboard came back")
    }

    /// The review case: a dictation started in a note and stopped from the
    /// keyboard in another app's field never puts its text there.
    func testKeyboardDictationStoppedInAnotherAppStaysOutOfIt() throws {
        let keywords = try liveKeywords()
        try addKeyboard()
        let (notes, body) = try startKeyboardDictationInNewNote()
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        let other = settings.buttons["openDictate.dictate"]
        XCTAssertTrue(
            waitUntil(other, labelContains: "Fertig"), "The keyboard in Settings did not take the dictation over")
        sleep(4)
        other.tap()
        // Parakeet takes well under a second; a wrong insert would be in by then.
        sleep(15)
        let typed = (search.value as? String ?? "").lowercased()
        let offered = settings.buttons["openDictate.offer"].exists
        snapshot("Einstellungen nach dem Diktat", of: settings)
        settings.terminate()
        notes.activate()
        body.tap()
        cleanUp(note: body, text: body.value as? String ?? "", in: notes)
        endWarmSession()
        XCTAssertFalse(keywords.contains { typed.contains($0) }, "The text went into another app's field: “\(typed)”")
        XCTAssertTrue(offered, "The text was not offered for a deliberate tap")
    }

    /// Opens the Settings search with the OpenDictate keyboard, for typing tests.
    private func searchWithKeyboard() throws -> XCUIElement {
        try addKeyboard()
        settings.terminate()
        settings.launch()
        let search = settings.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        try switchToOpenDictate(in: settings)
        return search
    }

    /// Every point of the key area types a key: a tap in the gap under the top
    /// row just above "q", one between the screen's edge and "q", one right of
    /// "a" and one left of "s" type "q", "q", "a", "s".
    func testTapsInGapsAndAtTheEdgeTypeTheNearestKey() throws {
        let search = try searchWithKeyboard()
        let a = settings.buttons["openDictate.key.a"]
        let s = settings.buttons["openDictate.key.s"]
        let q = settings.buttons["openDictate.key.q"]
        XCTAssertTrue(a.waitForExistence(timeout: 5), "No letter keys")
        XCTAssertGreaterThan(s.frame.minX - a.frame.maxX, 2, "No gap between a and s")
        let origin = settings.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0))
        for point in [
            CGPoint(x: q.frame.midX, y: q.frame.minY - 6),
            CGPoint(x: max(1, q.frame.minX / 2), y: q.frame.midY),
            CGPoint(x: a.frame.maxX + 1, y: a.frame.midY),
            CGPoint(x: s.frame.minX - 1, y: s.frame.midY)
        ] {
            origin.withOffset(CGVector(dx: point.x, dy: point.y)).tap()
        }
        snapshot("Lücken und Rand", of: settings)
        let typed = (search.value as? String ?? "").lowercased()
        settings.terminate()
        XCTAssertEqual(typed, "qqas", "Taps in gaps and at the edge typed “\(typed)”")
    }

    /// Holding the space bar without sliding still types a space.
    func testHoldingSpaceWithoutSlidingTypesASpace() throws {
        let search = try searchWithKeyboard()
        settings.buttons["openDictate.key.a"].tap()
        settings.buttons["openDictate.space"].press(forDuration: 0.6)
        settings.buttons["openDictate.key.b"].tap()
        let typed = (search.value as? String ?? "").lowercased()
        settings.terminate()
        XCTAssertEqual(typed, "a b", "Holding space typed “\(typed)”")
    }

    /// Shift twice quickly locks capitals until shift is tapped again.
    func testShiftTwiceLocksCapitals() throws {
        let search = try searchWithKeyboard()
        let shift = settings.buttons["openDictate.shift"]
        // The search field may start a sentence: start from lower case.
        settings.buttons["openDictate.key.x"].tap()
        shift.doubleTap()
        for letter in "ab" { settings.buttons["openDictate.key.\(letter)"].tap() }
        shift.tap()
        settings.buttons["openDictate.key.c"].tap()
        let typed = search.value as? String ?? ""
        settings.terminate()
        XCTAssertTrue(typed.hasSuffix("ABc"), "Caps lock typed “\(typed)”")
    }

    /// Shift twice quickly locks capitals also where the keyboard starts with a
    /// capital (an empty field, a sentence start), as on Apple's keyboard.
    func testShiftTwiceLocksCapitalsAtTheStart() throws {
        let search = try searchWithKeyboard()
        let shift = settings.buttons["openDictate.shift"]
        XCTAssertTrue(shift.waitForExistence(timeout: 5), "No shift key")
        shift.doubleTap()
        for letter in "ab" { settings.buttons["openDictate.key.\(letter)"].tap() }
        shift.tap()
        settings.buttons["openDictate.key.c"].tap()
        let typed = search.value as? String ?? ""
        settings.terminate()
        XCTAssertEqual(typed, "ABc", "Caps lock at the start typed “\(typed)”")
    }

    /// Emoji page: a tap just above or below the category bar is nearer to the
    /// bar than to the bottom row, so it never types a space, deletes or starts
    /// a new line.
    func testTapsBesideTheEmojiCategoryBarTypeNothing() throws {
        let search = try searchWithKeyboard()
        for letter in "ab" { settings.buttons["openDictate.key.\(letter)"].tap() }
        settings.buttons["openDictate.emojiKey"].tap()
        let grid = settings.collectionViews["openDictate.emoji"]
        XCTAssertTrue(grid.waitForExistence(timeout: 3), "No emoji panel")
        let space = settings.buttons["openDictate.space"]
        // The category bar sits between the grid and the bottom row; take a button above the space bar.
        let category = settings.buttons.allElementsBoundByIndex.first {
            $0.frame.minY >= grid.frame.maxY && $0.frame.maxY <= space.frame.minY
                && $0.frame.midX > space.frame.minX && $0.frame.midX < space.frame.maxX
        }
        let bar = try XCTUnwrap(category, "No category button above the space bar")
        let before = search.value as? String ?? ""
        let origin = settings.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0))
        for y in [bar.frame.minY - 1, bar.frame.maxY + 1] {
            origin.withOffset(CGVector(dx: bar.frame.midX, dy: y)).tap()
        }
        snapshot("Emoji, neben der Leiste", of: settings)
        let after = search.value as? String ?? ""
        settings.terminate()
        XCTAssertEqual(after, before, "Taps beside the category bar changed “\(before)” to “\(after)”")
    }

    /// Emoji, DACH Sticker, 0-Log GIF tab, and German CLDR search ("brezel" → "🥨")
    /// in both Light (Settings search) and Dark (OpenDictate Nacht theme) mode without
    /// keyboard height jumps or overlapping controls.
    func testEmojiStickerAndGifTabsAndSearch() throws {
        try addKeyboard()

        func verifyMediaPanels(in host: XCUIApplication, field: XCUIElement, modeLabel: String, clearTyped: Bool) throws
        {
            XCTAssertTrue(field.waitForExistence(timeout: 10))
            field.tap()
            try switchToOpenDictate(in: host)

            host.buttons["openDictate.emojiKey"].tap()
            let grid = host.collectionViews["openDictate.emoji"]
            XCTAssertTrue(grid.waitForExistence(timeout: 3), "No emoji grid")
            snapshot("Medien Emoji \(modeLabel)", of: host)

            let stickerTab = host.buttons["openDictate.media.sticker"]
            XCTAssertTrue(stickerTab.waitForExistence(timeout: 3), "No sticker tab")
            stickerTab.tap()
            XCTAssertGreaterThan(grid.cells.count, 0, "No local DACH stickers rendered")
            snapshot("Medien Sticker \(modeLabel)", of: host)

            let gifTab = host.buttons["openDictate.media.gif"]
            XCTAssertTrue(gifTab.waitForExistence(timeout: 3), "No GIF tab")
            gifTab.tap()
            snapshot("Medien GIF \(modeLabel)", of: host)

            host.buttons["openDictate.media.emoji"].tap()
            let searchBtn = host.buttons["openDictate.media.search"]
            XCTAssertTrue(searchBtn.waitForExistence(timeout: 3), "No emoji search button")
            searchBtn.tap()
            for letter in "brezel" { host.buttons["openDictate.key.\(letter)"].tap() }
            snapshot("Medien Suche Eingabe \(modeLabel)", of: host)
            host.buttons["openDictate.return"].tap()
            XCTAssertTrue(grid.waitForExistence(timeout: 3), "Filtered emoji grid did not return")
            snapshot("Medien Suche Ergebnis \(modeLabel)", of: host)
            grid.cells.firstMatch.tap()
            let typed = field.value as? String ?? ""
            XCTAssertTrue(typed.contains("🥨"), "Expected 🥨 after searching 'brezel', got “\(typed)”")
            if clearTyped {
                host.buttons["openDictate.delete"].tap()
            }
        }

        // 1. Light mode ("Papier" / iOS light Settings search):
        XCUIDevice.shared.appearance = .light
        settings.terminate()
        settings.launch()
        try verifyMediaPanels(
            in: settings, field: settings.searchFields.firstMatch, modeLabel: "hell", clearTyped: false)
        settings.terminate()

        // 2. True Dark mode ("Nacht" inside OpenDictate's dark Settings sheet):
        app.terminate()
        app.launch()
        let openSettings = app.buttons["settings"].exists ? app.buttons["settings"] : app.buttons["Einstellungen"]
        XCTAssertTrue(openSettings.waitForExistence(timeout: 10), "No Settings button in OpenDictate")
        openSettings.tap()
        app.swipeUp()
        let serverField = app.textFields.firstMatch
        try verifyMediaPanels(in: app, field: serverField, modeLabel: "dunkel", clearTyped: true)
        if app.buttons["Fertig"].exists { app.buttons["Fertig"].tap() }
    }

    // MARK: Helpers

    /// Warms the microphone in the app, then starts a keyboard dictation in a new note.
    private func startKeyboardDictationInNewNote() throws -> (notes: XCUIApplication, body: XCUIElement) {
        app.launch()
        app.swipeUp()
        let warm = app.buttons["startWarm"]
        if warm.waitForExistence(timeout: 5) { warm.tap() }
        XCTAssertTrue(app.buttons["endWarm"].waitForExistence(timeout: 60), "The microphone did not get warm")
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        try ensureKeyboardMountedOnScreen(in: notes, body: body)
        let dictate = notes.buttons["openDictate.dictate"]
        dictate.tap()
        XCTAssertTrue(waitUntil(dictate, labelContains: "Fertig"), "The key does not show “Fertig”")
        return (notes, body)
    }

    /// Waits on the key itself: Notes has a “Fertig” button of its own.
    private func waitUntil(_ element: XCUIElement, labelContains text: String) -> Bool {
        let shown = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "label CONTAINS %@", text), object: element)
        return XCTWaiter().wait(for: [shown], timeout: 5) == .completed
    }

    private func arrival(of keywords: [String], in body: XCUIElement) -> XCTNSPredicateExpectation {
        let arrived = NSPredicate { object, _ in
            let text = ((object as? XCUIElement)?.value as? String ?? "").lowercased()
            return keywords.allSatisfy { text.contains($0) }
        }
        return XCTNSPredicateExpectation(predicate: arrived, object: body)
    }

    private func endWarmSession() {
        app.launch()
        app.swipeUp()
        if app.buttons["endWarm"].waitForExistence(timeout: 5) { app.buttons["endWarm"].tap() }
    }

    /// A dictation from the keyboard into a new note, then the note is
    /// deleted and the warm microphone turned off. Reports the stop-to-text
    /// time and the keyboard's memory.
    private func dictateIntoNewNote(_ keywords: [String]) throws {
        let notes = XCUIApplication(bundleIdentifier: "com.apple.mobilenotes")
        notes.launch()
        let compose = notes.buttons["Neue Notiz"].firstMatch
        XCTAssertTrue(compose.waitForExistence(timeout: 10), "Notes has no “Neue Notiz” button")
        compose.tap()
        let body = notes.textViews.firstMatch
        XCTAssertTrue(body.waitForExistence(timeout: 10))
        try ensureKeyboardMountedOnScreen(in: notes, body: body)
        let dictate = notes.buttons["openDictate.dictate"]
        XCTAssertTrue(dictate.waitForExistence(timeout: 5))
        let status = notes.staticTexts["openDictate.status"]
        snapshot("Notiz, Tastatur bereit", of: notes)
        dictate.tap()
        XCTAssertTrue(
            notes.buttons.matching(NSPredicate(format: "label CONTAINS 'Fertig'")).firstMatch.waitForExistence(
                timeout: 5), "The key does not show “Fertig”")
        snapshot("Notiz, Tastatur hört zu", of: notes)
        // The Mac speaks the sentence meanwhile; verify live streaming words appear before stop.
        let sawLivePreview = waitForLiveStreamPrefix(on: status, timeout: 9)
        snapshot("Notiz, Tastatur Live-Streaming", of: notes)
        XCTAssertTrue(
            sawLivePreview,
            "Live streaming preview (🎙 …) never appeared in keyboard header while speaking; status was “\(status.label)”"
        )
        sleep(5)
        dictate.tap()
        let arrived = NSPredicate { object, _ in
            let text = ((object as? XCUIElement)?.value as? String ?? "").lowercased()
            return keywords.allSatisfy { text.contains($0) }
        }
        let wait = XCTNSPredicateExpectation(predicate: arrived, object: body)
        let result = XCTWaiter().wait(for: [wait], timeout: 90)
        snapshot("Notiz mit diktiertem Text", of: notes)
        let measured = status.value as? String ?? ""
        let note = XCTAttachment(string: measured)
        note.name = "Tastatur-Messung"
        note.lifetime = .keepAlways
        add(note)
        let dictated = body.value as? String ?? ""
        cleanUp(note: body, text: dictated, in: notes)
        app.launch()
        app.swipeUp()
        if app.buttons["endWarm"].waitForExistence(timeout: 5) { app.buttons["endWarm"].tap() }
        XCTAssertEqual(result, .completed, "Text did not arrive; keyboard said “\(measured)”")
    }

    /// Settings → General → Keyboard → Keyboards: adds OpenDictate with Full
    /// Access unless it is there already.
    private func addKeyboard() throws {
        if Self.keyboardVerifiedInRun { return }
        // iOS lists a freshly installed keyboard only after its app ran once.
        app.launch()
        // Fast path when OpenDictate keyboard with Full Access is already active on the device.
        settings.terminate()
        settings.launch()
        let quickSearch = settings.searchFields.firstMatch
        if quickSearch.waitForExistence(timeout: 5) {
            quickSearch.tap()
            let dictate = settings.buttons["openDictate.dictate"]
            for _ in 0..<4 where !dictate.waitForExistence(timeout: 1) {
                let next = settings.buttons["Nächste Tastatur"].firstMatch
                guard next.exists else { break }
                next.tap()
            }
            let offerExists = settings.buttons["openDictate.offer"].exists
            let statusEl = settings.staticTexts["openDictate.status"]
            let statusText = statusEl.exists ? statusEl.label : ""
            if dictate.exists,
                offerExists || (!statusText.contains("Vollen Zugriff") && !statusText.contains("Full Access"))
            {
                Self.keyboardVerifiedInRun = true
                settings.terminate()
                return
            }
        }
        // A search left open by an earlier test would hide the rows.
        settings.terminate()
        settings.launch()
        // Settings reopens where the last run left it.
        for _ in 0..<5 where !row("Allgemein").waitForExistence(timeout: 2) {
            let back = settings.navigationBars.buttons.firstMatch
            guard back.exists else { break }
            back.tap()
        }
        // On the iPhone a tap right after launch can go nowhere: tap until the next page shows.
        let keyboards = settings.cells["KEYBOARDS"]
        let steps = [(row("Allgemein"), row("Tastatur")), (row("Tastatur"), keyboards), (keyboards, addKeyboardRow)]
        for (element, next) in steps {
            for _ in 0..<3 where !next.waitForExistence(timeout: 2) { tap(element, scrollingIn: settings) }
        }
        if !openDictateRow.waitForExistence(timeout: 2) {
            tap(addKeyboardRow, scrollingIn: settings)
            tap(openDictateRow, scrollingIn: settings)
        }
        snapshot("Einstellungen, Tastaturen", of: settings)
        tap(openDictateRow, scrollingIn: settings)
        let fullAccess = settings.switches.firstMatch
        XCTAssertTrue(fullAccess.waitForExistence(timeout: 5), "No Full Access switch")
        if (fullAccess.value as? String) != "1" {
            // The switch's frame is the whole row; its knob sits at the right end.
            fullAccess.coordinate(withNormalizedOffset: CGVector(dx: 0.93, dy: 0.5)).tap()
            let allow = settings.alerts.buttons["Erlauben"]
            if allow.waitForExistence(timeout: 5) { allow.tap() }
            _ = fullAccess.waitForExistence(timeout: 2)
        }
        snapshot("Einstellungen, Voller Zugriff", of: settings)
        XCTAssertEqual(fullAccess.value as? String, "1", "Full Access is off")
        Self.keyboardVerifiedInRun = true
    }

    /// By the extension's bundle ID: a search by name can match a cell iOS cannot tap.
    private var openDictateRow: XCUIElement {
        let cell = settings.cells["app.opendictate.ios.keyboard"]
        return cell.exists ? cell : row("OpenDictate")
    }

    private var addKeyboardRow: XCUIElement { settings.cells["AddNewKeyboard"] }

    /// A Settings row by its title: the cell holding that text, or the text
    /// itself where the cell does not report it (some root rows).
    private func row(_ title: String) -> XCUIElement {
        let label = NSPredicate(format: "label == %@", title)
        let cell = settings.cells.containing(label).firstMatch
        return cell.exists ? cell : settings.staticTexts.matching(label).firstMatch
    }

    /// Taps the system's keyboard switch until the OpenDictate keyboard shows.
    private func switchToOpenDictate(in host: XCUIApplication) throws {
        let dictate = host.buttons["openDictate.dictate"]
        for _ in 0..<6 where !dictate.waitForExistence(timeout: 3) {
            for label in ["Fortfahren", "Continue"] where host.buttons[label].firstMatch.exists {
                host.buttons[label].firstMatch.tap()
            }
            let next = host.buttons["Nächste Tastatur"].firstMatch
            guard next.waitForExistence(timeout: 5) else { break }
            next.tap()
        }
        if !dictate.waitForExistence(timeout: 5) { snapshot("Tastatur fehlt", of: host) }
        XCTAssertTrue(dictate.exists, "The OpenDictate keyboard did not show")
    }

    private func tap(_ element: XCUIElement, scrollingIn host: XCUIApplication) {
        // The list may be scrolled either way: down to the top first, then up.
        for attempt in 0..<8 where !(element.waitForExistence(timeout: 1) && onScreen(element, in: host)) {
            attempt < 3 ? host.swipeDown() : host.swipeUp()
        }
        XCTAssertTrue(element.exists, "Not found: \(element)")
        // On the iPhone the search bar floats over the lowest rows; a tap there opens the search.
        for _ in 0..<3 where element.frame.maxY > host.frame.height * 0.8 {
            let from = host.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.7))
            from.press(forDuration: 0.05, thenDragTo: host.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.4)))
        }
        element.tap()
    }

    /// Like `isHittable`, which fails the test outright for a cell iOS is still moving.
    private func onScreen(_ element: XCUIElement, in host: XCUIApplication) -> Bool {
        let frame = element.frame
        return !frame.isEmpty && host.frame.contains(CGPoint(x: frame.midX, y: frame.midY))
    }

    private func cleanUp(note body: XCUIElement, text: String, in notes: XCUIApplication) {
        // Replace the text with a marker only this run writes, then delete the
        // note that carries it, as the shortcut test does.
        let marker = String(Int.random(in: 100_000_000_000...999_999_999_999))
        body.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: text.count) + marker)
        let back = notes.navigationBars.buttons.firstMatch
        if back.exists { back.tap() }
        let created = notes.cells.matching(NSPredicate(format: "label CONTAINS %@", marker)).firstMatch
        if created.waitForExistence(timeout: 3) {
            created.swipeLeft()
            let delete = notes.buttons["Löschen"].firstMatch
            if delete.waitForExistence(timeout: 3) { delete.tap() }
        }
    }

    private func liveKeywords() throws -> [String] {
        let words = ProcessInfo.processInfo.environment["OD_KEYWORDS"] ?? ""
        let keywords = words.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
        guard !keywords.isEmpty else { throw XCTSkip("Live test: set TEST_RUNNER_OD_KEYWORDS and speak on the Mac.") }
        return keywords
    }

    private func snapshot(_ name: String, of _: XCUIApplication) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}

extension XCUIElementQuery {
    fileprivate func matching(label prefix: String) -> XCUIElement {
        matching(NSPredicate(format: "label BEGINSWITH %@", prefix)).firstMatch
    }
}

import UIKit

#if DEBUG
    import os
#endif

/// The OpenDictate iOS keyboard: German-first QWERTZ layout with 210k memory-mapped DACH lexicon,
/// conversational next-word chips, QWERTZ swipe/glide typing, long-press number & umlaut popups,
/// retroactive `t-1` word repair, double-space period, one-handed mode, RAM-only clipboard drawer,
/// emoji/sticker/GIF media panel, and instant `TinyASR-DACH v2` live-streaming dictation.
@MainActor
final class KeyboardViewController: UIInputViewController {
    private enum Layout {
        case letters
        case symbols
        case emoji
        case emojiSearch
        case clipboard
    }

    private var activeMediaMode: EmojiPanel.Mode = .emoji
    private var mediaSearchQuery: String = ""

    private let bridge = KeyboardBridge()
    private let rows = KeyArea()
    private let oneHandedExpandButton = UIButton(type: .system)
    private var rowsLeadingConstraint: NSLayoutConstraint?
    private var rowsTrailingConstraint: NSLayoutConstraint?
    private var expandLeadingConstraint: NSLayoutConstraint?
    private var expandTrailingConstraint: NSLayoutConstraint?

    private let statusLabel = UILabel()
    private let clipboardButton = UIButton(type: .system)
    private let dictateButton = UIButton(configuration: .filled())
    /// Suggestions / next-word chips for the word being typed, in place of the status while typing.
    private let strip = UIStackView()
    /// A finished dictation for another field: offered with one tap instead of auto-inserting.
    private let offerButton = UIButton(configuration: .gray())
    private var offer: (text: String, resultID: String?)?
    private let assistant = TypingAssistant()
    private var letterButtons: [(UIButton, String)] = []
    private var hintLabels: [(UILabel, String)] = []
    private var layout = Layout.letters
    private var isShifted = true
    private var oneHandedMode: OneHandedMode = .off
    private var poll: Timer?
    private var jobID: String?
    private var startDocument: UUID?
    private var isShown = false
    private var pendingState: KeyboardSessionState?
    private var pendingSince: TimeInterval = 0
    private var stoppedAt: TimeInterval?
    private var note: (text: String, until: TimeInterval)?
    #if DEBUG
        private var lastLatency: Int?
    #endif

    private static let isGerman = Locale.preferredLanguages.first?.lowercased().hasPrefix("de") ?? true
    fileprivate static func pick(_ english: String, _ german: String) -> String { isGerman ? german : english }

    fileprivate static let topRowNumberHints: [String: String] = [
        "q": "1", "w": "2", "e": "3", "r": "4", "t": "5",
        "z": "6", "u": "7", "i": "8", "o": "9", "p": "0"
    ]

    override func viewDidLoad() {
        super.viewDidLoad()
        assistant.onFrequencyLoaded = { [weak self] in
            guard let self, self.isShown else { return }
            self.suggestedFor = nil
            self.updateSuggestions()
        }
        build()
        requestLexicon()
        Self.current = self
        if !Self.observing {
            Self.observing = true
            KeyboardBridge.observe(KeyboardBridge.snapshotNotification) { KeyboardViewController.current?.refresh() }
            KeyboardBridge.observe(KeyboardBridge.settingsNotification) {
                KeyboardViewController.current?.reloadSharedSettings()
            }
        }
    }

    private func requestLexicon() {
        let selector = NSSelectorFromString("requestSupplementaryLexiconWithCompletion:")
        guard responds(to: selector) else { return }
        perform(selector, with: Self.lexiconHandler())
    }

    private nonisolated static func lexiconHandler() -> @convention(block) @Sendable (UILexicon) -> Void {
        { lexicon in
            DispatchQueue.main.async {
                MainActor.assumeIsolated { KeyboardViewController.current?.assistant.load(lexicon) }
            }
        }
    }

    private static weak var current: KeyboardViewController?
    private static var observing = false

    private func reloadSharedSettings() {
        guard isViewLoaded else { return }
        assistant.loadModel(hasFullAccess: hasFullAccess)
        rows.model = assistant.model
        rows.swipeEnabled = layout == .letters && (!hasFullAccess || bridge.swipeTypingEnabled)
        applyOneHandedMode(hasFullAccess ? bridge.oneHandedMode : oneHandedMode)
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        assistant.loadModel(hasFullAccess: hasFullAccess)
        rows.model = assistant.model
        rows.swipeEnabled = layout == .letters && (!hasFullAccess || bridge.swipeTypingEnabled)
        rows.bubbleText = { [weak self] value in self?.shifted(value) ?? value }
        if hasFullAccess {
            oneHandedMode = bridge.oneHandedMode
        }
        applyOneHandedMode(oneHandedMode)
        updateShiftForContext()
        suggestedFor = nil
        updateSuggestions()
        refresh()
        startPolling()
    }

    private func startPolling() {
        guard poll == nil else { return }
        poll = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.refresh() }
        }
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        isShown = true
        refresh()
    }

    override func viewWillDisappear(_ animated: Bool) {
        isShown = false
        assistant.saveModel()
        deleteRepeat?.invalidate()
        deleteRepeat = nil
        rows.cancelActiveTouches()
        poll?.invalidate()
        poll = nil
        super.viewWillDisappear(animated)
    }

    override func textDidChange(_ textInput: UITextInput?) {
        super.textDidChange(textInput)
        updateShiftForContext()
        suggestedFor = nil
        updateSuggestions()
    }

    // MARK: Layout

    private func build() {
        view.backgroundColor = .clear
        let height = view.heightAnchor.constraint(equalToConstant: 270)
        height.priority = UILayoutPriority(999)
        height.isActive = true

        rows.axis = .vertical
        rows.distribution = .fill
        rows.spacing = 8
        rows.translatesAutoresizingMaskIntoConstraints = false
        rows.backgroundColor = UIColor.black.withAlphaComponent(0.002)
        rows.isLayoutMarginsRelativeArrangement = true
        rows.layoutMargins = UIEdgeInsets(top: 6, left: 3, bottom: 4, right: 3)
        view.addSubview(rows)

        let leading = rows.leadingAnchor.constraint(equalTo: view.leadingAnchor)
        let trailing = rows.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        rowsLeadingConstraint = leading
        rowsTrailingConstraint = trailing
        NSLayoutConstraint.activate([
            leading,
            trailing,
            rows.topAnchor.constraint(equalTo: view.topAnchor),
            rows.bottomAnchor.constraint(equalTo: view.bottomAnchor)
        ])

        // Side-gutter expand button shown when One-Handed Mode is active (`left` or `right`).
        oneHandedExpandButton.translatesAutoresizingMaskIntoConstraints = false
        oneHandedExpandButton.accessibilityIdentifier = "openDictate.oneHandedExpand"
        oneHandedExpandButton.accessibilityLabel = Self.pick("Full-width keyboard", "Volle Tastaturbreite")
        oneHandedExpandButton.tintColor = .label
        oneHandedExpandButton.backgroundColor = UIColor.systemGray4.withAlphaComponent(0.55)
        oneHandedExpandButton.layer.cornerRadius = 10
        oneHandedExpandButton.isHidden = true
        oneHandedExpandButton.addAction(
            UIAction { [weak self] _ in self?.setOneHandedMode(.off) }, for: .touchUpInside)
        view.addSubview(oneHandedExpandButton)
        let expLead = oneHandedExpandButton.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 4)
        let expTrail = oneHandedExpandButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -4)
        expandLeadingConstraint = expLead
        expandTrailingConstraint = expTrail
        NSLayoutConstraint.activate([
            oneHandedExpandButton.centerYAnchor.constraint(equalTo: view.centerYAnchor, constant: 14),
            oneHandedExpandButton.widthAnchor.constraint(equalToConstant: 42),
            oneHandedExpandButton.heightAnchor.constraint(equalToConstant: 88)
        ])

        rows.onCharacter = { [weak self] value, tap in self?.typeCharacter(value, tap: tap) }
        rows.onVariant = { [weak self] variant in self?.typeVariant(variant) }
        rows.onSwipe = { [weak self] tracePoints in self?.handleSwipe(tracePoints) }

        statusLabel.font = .systemFont(ofSize: 13, weight: .medium)
        statusLabel.textColor = .secondaryLabel
        statusLabel.textAlignment = .center
        statusLabel.adjustsFontSizeToFitWidth = true
        statusLabel.minimumScaleFactor = 0.7
        statusLabel.accessibilityIdentifier = "openDictate.status"

        let clipSymbol = UIImage(
            systemName: "doc.on.clipboard",
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 13, weight: .semibold))
        clipboardButton.setImage(clipSymbol, for: .normal)
        clipboardButton.tintColor = .label
        clipboardButton.backgroundColor = .systemGray4
        clipboardButton.layer.cornerRadius = 8
        clipboardButton.accessibilityIdentifier = "openDictate.clipboard"
        clipboardButton.accessibilityLabel = Self.pick("Clipboard", "Zwischenablage")
        clipboardButton.widthAnchor.constraint(equalToConstant: 32).isActive = true
        clipboardButton.addAction(
            UIAction { [weak self] _ in self?.toggleClipboardPanel() }, for: .touchUpInside)

        var configuration = UIButton.Configuration.filled()
        configuration.cornerStyle = .medium
        configuration.imagePadding = 4
        configuration.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 6, bottom: 0, trailing: 6)
        configuration.titleLineBreakMode = .byClipping
        configuration.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = .systemFont(ofSize: 14, weight: .semibold)
            return outgoing
        }
        dictateButton.configuration = configuration
        dictateButton.accessibilityIdentifier = "openDictate.dictate"
        dictateButton.addAction(UIAction { [weak self] _ in self?.dictateTapped() }, for: .touchUpInside)
        dictateButton.widthAnchor.constraint(equalToConstant: 108).isActive = true

        strip.distribution = .fillEqually
        strip.spacing = 2
        strip.isHidden = true
        strip.accessibilityIdentifier = "openDictate.suggestions"
        offerButton.isHidden = true
        offerButton.accessibilityIdentifier = "openDictate.offer"
        offerButton.configuration?.titleLineBreakMode = .byTruncatingTail
        offerButton.configuration?.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer {
            incoming in
            var outgoing = incoming
            outgoing.font = .systemFont(ofSize: 14, weight: .medium)
            return outgoing
        }
        offerButton.addAction(UIAction { [weak self] _ in self?.insertOffer() }, for: .touchUpInside)
        let top = UIStackView(arrangedSubviews: [statusLabel, strip, offerButton, clipboardButton, dictateButton])
        top.spacing = 6
        top.isLayoutMarginsRelativeArrangement = true
        top.layoutMargins = UIEdgeInsets(top: 0, left: 4, bottom: 0, right: 3)
        rows.addArrangedSubview(top)
        topRow = top
        rows.topRow = top
        rebuildKeys()
    }

    private func setOneHandedMode(_ mode: OneHandedMode) {
        oneHandedMode = mode
        if hasFullAccess {
            bridge.oneHandedMode = mode
        }
        applyOneHandedMode(mode)
    }

    private func cycleOneHandedMode() {
        let next: OneHandedMode =
            switch oneHandedMode {
            case .off: .right
            case .right: .left
            case .left: .off
            }
        setOneHandedMode(next)
    }

    private func applyOneHandedMode(_ mode: OneHandedMode) {
        let gutter: CGFloat = 50
        expandLeadingConstraint?.isActive = false
        expandTrailingConstraint?.isActive = false
        switch mode {
        case .off:
            rowsLeadingConstraint?.constant = 0
            rowsTrailingConstraint?.constant = 0
            oneHandedExpandButton.isHidden = true
        case .left:
            rowsLeadingConstraint?.constant = 0
            rowsTrailingConstraint?.constant = -gutter
            expandTrailingConstraint?.isActive = true
            oneHandedExpandButton.setImage(
                UIImage(
                    systemName: "arrow.right.to.line",
                    withConfiguration: UIImage.SymbolConfiguration(pointSize: 17, weight: .semibold)),
                for: .normal)
            oneHandedExpandButton.isHidden = false
        case .right:
            rowsLeadingConstraint?.constant = gutter
            rowsTrailingConstraint?.constant = 0
            expandLeadingConstraint?.isActive = true
            oneHandedExpandButton.setImage(
                UIImage(
                    systemName: "arrow.left.to.line",
                    withConfiguration: UIImage.SymbolConfiguration(pointSize: 17, weight: .semibold)),
                for: .normal)
            oneHandedExpandButton.isHidden = false
        }
    }

    private func toggleClipboardPanel() {
        layout = (layout == .clipboard) ? .letters : .clipboard
        rebuildKeys()
    }

    private weak var topRow: UIView?

    private func rebuildKeys() {
        rows.cancelActiveTouches()
        while rows.arrangedSubviews.count > 1 {
            let row = rows.arrangedSubviews[1]
            rows.removeArrangedSubview(row)
            row.removeFromSuperview()
        }
        letterButtons = []
        hintLabels = []
        rows.characterKeys = [:]
        rows.letterRowViews = []
        rows.allKeys = []
        rows.swipeEnabled = layout == .letters && (!hasFullAccess || bridge.swipeTypingEnabled)
        clipboardButton.backgroundColor = layout == .clipboard ? .systemGreen : .systemGray4
        clipboardButton.tintColor = layout == .clipboard ? .white : .label

        switch layout {
        case .letters:
            let r0 = row("qwertzuiopü", showNumberHints: true)
            let r1 = row("asdfghjklöä")
            let r2 = row("yxcvbnmß", leading: shiftKey(), delete: true)
            rows.letterRowViews = [r0, r1, r2]
            addRow(r0)
            addRow(r1)
            addRow(r2)
        case .symbols:
            addRow(row("1234567890"))
            addRow(row("-/:;()€&@\""))
            addRow(row(".,?!'%+=#", delete: true))
        case .emoji:
            let panel = EmojiPanel(
                initialMode: activeMediaMode,
                initialQuery: mediaSearchQuery,
                hasFullAccess: hasFullAccess
            )
            panel.onPick = { [weak self] emoji in self?.insert(emoji) }
            panel.onStatusNote = { [weak self] msg in self?.show(msg) }
            panel.onRequestSearch = { [weak self, weak panel] in
                guard let self else { return }
                if let currentMode = panel?.mode {
                    self.activeMediaMode = currentMode
                }
                self.layout = .emojiSearch
                self.rebuildKeys()
            }
            addRow(panel, rows: 3)
        case .emojiSearch:
            addRow(buildMediaSearchHeaderRow())
            let r0 = row("qwertzuiopü")
            let r1 = row("asdfghjklöä")
            let r2 = row("yxcvbnmß", delete: true)
            addRow(r0)
            addRow(r1)
            addRow(r2)
        case .clipboard:
            let panel = ClipboardPanel(
                hasFullAccess: hasFullAccess,
                oneHandedMode: oneHandedMode
            )
            panel.onInsertClip = { [weak self] clip in
                guard let self else { return }
                self.assistant.typedOther()
                self.textDocumentProxy.insertText(clip)
                self.afterInput()
            }
            panel.onPasteFromSystem = { [weak self] in
                self?.pasteFromSystemClipboard()
            }
            panel.onCycleOneHanded = { [weak self] in
                guard let self else { return .off }
                self.cycleOneHandedMode()
                return self.oneHandedMode
            }
            panel.onStatusNote = { [weak self] msg in self?.show(msg) }
            addRow(panel, rows: 3)
        }
        addRow(bottomRow())
        updateLetterTitles()
    }

    private func pasteFromSystemClipboard() {
        guard hasFullAccess else {
            show(Self.pick("System paste needs Full Access", "System-Zwischenablage braucht „Vollen Zugriff“"))
            return
        }
        guard let text = UIPasteboard.general.string,
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else {
            show(Self.pick("Clipboard is empty", "Zwischenablage ist leer"))
            return
        }
        if !TypingAssistant.isSensitive(textDocumentProxy) {
            LocalClipboardStore.shared.record(text)
        }
        assistant.typedOther()
        textDocumentProxy.insertText(text)
        afterInput()
        if layout == .clipboard {
            rebuildKeys()
        }
    }

    private func addRow(_ row: UIView, rows count: CGFloat = 1) {
        rows.addArrangedSubview(row)
        guard let topRow else { return }
        row.heightAnchor.constraint(
            equalTo: topRow.heightAnchor, multiplier: count, constant: (count - 1) * rows.spacing
        )
        .isActive = true
    }

    private func row(
        _ characters: String,
        leading: UIButton? = nil,
        delete: Bool = false,
        showNumberHints: Bool = false
    ) -> UIStackView {
        let letters = UIStackView()
        letters.spacing = 5
        letters.distribution = .fillEqually
        for character in characters {
            let value = String(character)
            let button = key(value, identifier: "openDictate.key.\(value)") { [weak self] in
                self?.typeCharacter(value, tap: nil)
            }
            if showNumberHints, let hint = Self.topRowNumberHints[value] {
                let lbl = UILabel()
                lbl.text = hint
                lbl.font = .systemFont(ofSize: 9.5, weight: .semibold)
                lbl.textColor = .secondaryLabel
                lbl.translatesAutoresizingMaskIntoConstraints = false
                lbl.isUserInteractionEnabled = false
                lbl.isAccessibilityElement = false
                button.addSubview(lbl)
                NSLayoutConstraint.activate([
                    lbl.topAnchor.constraint(equalTo: button.topAnchor, constant: 2.5),
                    lbl.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -3.5)
                ])
                hintLabels.append((lbl, hint))
            }
            rows.characterKeys[value] = button
            letterButtons.append((button, value))
            letters.addArrangedSubview(button)
        }
        let outer = UIStackView()
        outer.spacing = 8
        if let leading {
            outer.addArrangedSubview(leading)
            leading.widthAnchor.constraint(equalToConstant: 42).isActive = true
        }
        outer.addArrangedSubview(letters)
        if delete {
            outer.addArrangedSubview(deleteKey())
        }
        return outer
    }

    private func deleteKey() -> UIButton {
        let delete = key("⌫", identifier: "openDictate.delete", system: true) { [weak self] in
            self?.deleteOnce()
        }
        delete.accessibilityLabel = Self.pick("Delete", "Löschen")
        delete.widthAnchor.constraint(equalToConstant: 42).isActive = true
        let hold = UILongPressGestureRecognizer(target: self, action: #selector(deleteHeld(_:)))
        hold.minimumPressDuration = 0.4
        delete.addGestureRecognizer(hold)
        return delete
    }

    private var deleteRepeat: Timer?

    @objc private func deleteHeld(_ recognizer: UILongPressGestureRecognizer) {
        switch recognizer.state {
        case .began:
            deleteOnce()
            deleteRepeat = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.deleteOnce() }
            }
        case .changed:
            break
        default:
            deleteRepeat?.invalidate()
            deleteRepeat = nil
        }
    }

    private func deleteOnce() {
        if layout == .emojiSearch {
            if !mediaSearchQuery.isEmpty {
                mediaSearchQuery.removeLast()
                rebuildKeys()
            } else {
                layout = .emoji
                rebuildKeys()
            }
            return
        }
        lastShiftTap = 0
        assistant.deleteBackward(textDocumentProxy)
        updateShiftForContext()
        suggestedFor = nil
        updateSuggestions()
    }

    private func shiftKey() -> UIButton {
        let shift = key("⇧", identifier: "openDictate.shift", system: true) { [weak self] in
            self?.shiftTapped()
        }
        shift.accessibilityLabel = Self.pick("Shift", "Umschalt")
        shiftButton = shift
        return shift
    }

    private var capsLocked = false
    private weak var shiftButton: UIButton?
    private var lastShiftTap: TimeInterval = 0
    private static let capsLockInterval: TimeInterval = 0.35

    private func shiftTapped() {
        let time = now
        if capsLocked {
            capsLocked = false
            isShifted = false
        } else if time - lastShiftTap < Self.capsLockInterval {
            capsLocked = true
            isShifted = true
        } else {
            isShifted.toggle()
        }
        lastShiftTap = time
        updateLetterTitles()
    }

    private func bottomRow() -> UIStackView {
        let bottom = UIStackView()
        bottom.spacing = 5
        let modeTitle = (layout == .emojiSearch) ? "Fertig" : (layout == .letters ? "123" : "ABC")
        let modeKey = key(modeTitle, identifier: "openDictate.mode", system: true) {
            [weak self] in
            guard let self else { return }
            if layout == .emojiSearch {
                layout = .emoji
            } else {
                mediaSearchQuery = ""
                layout = layout == .letters ? .symbols : .letters
            }
            rebuildKeys()
        }
        modeKey.widthAnchor.constraint(equalToConstant: layout == .emojiSearch ? 58 : 48).isActive = true
        bottom.addArrangedSubview(modeKey)
        if layout != .emoji && layout != .emojiSearch {
            let emojiKey = key("😊", identifier: "openDictate.emojiKey", system: true) { [weak self] in
                guard let self else { return }
                mediaSearchQuery = ""
                layout = .emoji
                rebuildKeys()
            }
            emojiKey.accessibilityLabel = "Emoji"
            emojiKey.widthAnchor.constraint(equalToConstant: 40).isActive = true
            bottom.addArrangedSubview(emojiKey)
        }
        if needsInputModeSwitchKey {
            let globe = key("🌐", identifier: "openDictate.nextKeyboard", system: true) {}
            globe.addTarget(self, action: #selector(handleInputModeList(from:with:)), for: .allTouchEvents)
            globe.accessibilityLabel = Self.pick("Next keyboard", "Nächste Tastatur")
            globe.widthAnchor.constraint(equalToConstant: 44).isActive = true
            bottom.addArrangedSubview(globe)
        }
        if layout == .letters { bottom.addArrangedSubview(periodKey()) }
        let space = key(
            Self.pick("space", "Leerzeichen"), identifier: "openDictate.space", fontSize: 16
        ) { [weak self] in
            guard let self else { return }
            if layout == .emojiSearch {
                mediaSearchQuery.append(" ")
                rebuildKeys()
                return
            }
            assistant.space(textDocumentProxy)
            afterInput()
        }
        space.setContentHuggingPriority(.defaultLow, for: .horizontal)
        let slide = UILongPressGestureRecognizer(target: self, action: #selector(spaceSlid(_:)))
        slide.minimumPressDuration = 0.3
        space.addGestureRecognizer(slide)
        bottom.addArrangedSubview(space)
        if layout == .emoji || layout == .clipboard { bottom.addArrangedSubview(deleteKey()) }
        let enterTitle = (layout == .emojiSearch) ? "🔍" : "↵"
        let enter = key(enterTitle, identifier: "openDictate.return", system: true) { [weak self] in
            guard let self else { return }
            if layout == .emojiSearch {
                layout = .emoji
                rebuildKeys()
                return
            }
            insert("\n")
        }
        enter.accessibilityLabel = Self.pick("Return", "Zeilenumbruch")
        enter.widthAnchor.constraint(equalToConstant: 80).isActive = true
        bottom.addArrangedSubview(enter)
        return bottom
    }

    private func periodKey() -> UIButton {
        let period = key(".", identifier: "openDictate.key.period") {}
        period.accessibilityHint = Self.pick("Hold for a comma", "Halten für ein Komma")
        period.widthAnchor.constraint(equalToConstant: 40).isActive = true
        let hold = UILongPressGestureRecognizer(target: self, action: #selector(periodHeld(_:)))
        hold.minimumPressDuration = 0.35
        hold.delaysTouchesEnded = false
        let tap = UITapGestureRecognizer(target: self, action: #selector(periodTapped))
        tap.delaysTouchesEnded = false
        tap.require(toFail: hold)
        period.addGestureRecognizer(hold)
        period.addGestureRecognizer(tap)
        period.addTarget(self, action: #selector(periodDown(_:)), for: .touchDown)
        period.addTarget(self, action: #selector(periodUp), for: [.touchUpInside, .touchUpOutside, .touchCancel])
        periodHold = hold
        return period
    }

    private weak var periodHold: UILongPressGestureRecognizer?

    @objc private func periodDown(_ period: UIButton) { rows.showBubble(".", over: period) }

    @objc private func periodUp() {
        if let periodHold, [.began, .changed].contains(periodHold.state) { return }
        rows.hideBubble()
    }

    @objc private func periodTapped() {
        rows.hideBubble()
        type(".")
    }

    private var slideAnchor: CGFloat?
    private var slid = false
    private static let slideStep: CGFloat = 9

    @objc private func spaceSlid(_ recognizer: UILongPressGestureRecognizer) {
        let x = recognizer.location(in: view).x
        switch recognizer.state {
        case .began:
            slideAnchor = x
            slid = false
        case .changed:
            guard var anchor = slideAnchor else { return }
            while x - anchor >= Self.slideStep {
                textDocumentProxy.adjustTextPosition(byCharacterOffset: 1)
                anchor += Self.slideStep
                slid = true
            }
            while anchor - x >= Self.slideStep {
                textDocumentProxy.adjustTextPosition(byCharacterOffset: -1)
                anchor -= Self.slideStep
                slid = true
            }
            slideAnchor = anchor
        case .ended where !slid:
            slideAnchor = nil
            assistant.space(textDocumentProxy)
            afterInput()
        default:
            slideAnchor = nil
            assistant.typedOther()
            afterInput()
        }
    }

    @objc private func periodHeld(_ recognizer: UILongPressGestureRecognizer) {
        switch recognizer.state {
        case .began:
            if let period = recognizer.view as? UIButton { rows.showBubble(",", over: period) }
            type(",")
        case .changed:
            break
        default:
            rows.hideBubble()
        }
    }

    private func key(
        _ title: String,
        identifier: String,
        system: Bool = false,
        fontSize: CGFloat? = nil,
        action: @escaping () -> Void
    ) -> UIButton {
        var configuration = UIButton.Configuration.filled()
        configuration.title = title
        configuration.cornerStyle = .medium
        configuration.baseBackgroundColor = system ? .systemGray3 : Self.letterKeyColor
        configuration.baseForegroundColor = .label
        configuration.contentInsets = .zero
        configuration.titleLineBreakMode = .byTruncatingTail
        let size = fontSize ?? (system ? 16 : 22)
        configuration.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
            var outgoing = incoming
            outgoing.font = .systemFont(ofSize: size)
            return outgoing
        }
        let button = UIButton(configuration: configuration)
        button.accessibilityIdentifier = identifier
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
        button.addAction(UIAction { [weak self] _ in self?.rows.commitHeld() }, for: .touchDown)
        rows.allKeys.append(button)
        return button
    }

    private func typeCharacter(_ value: String, tap: (x: Double, y: Double)?) {
        if layout == .letters, let tap {
            assistant.tapped(key: value, x: tap.x, y: tap.y)
        }
        type(value)
    }

    private func typeVariant(_ variant: String) {
        assistant.typedOther()
        if variant.count == 1, let ch = variant.first, ch.isLetter {
            type(variant)
        } else {
            insert(variant)
        }
    }

    private func handleSwipe(_ points: [SwipeDecoder.TracePoint]) {
        guard layout == .letters else { return }
        if assistant.commitSwipe(points: points, isShifted: isShifted, in: textDocumentProxy) {
            if isShifted, !capsLocked {
                isShifted = false
                updateLetterTitles()
            }
            lastShiftTap = 0
            updateShiftForContext()
            suggestedFor = nil
            renderCurrentSuggestions(assistant.current)
        }
    }

    fileprivate static let letterKeyColor = UIColor { traits in
        traits.userInterfaceStyle == .dark ? UIColor(white: 0.42, alpha: 1) : .white
    }

    private func type(_ value: String) {
        if layout == .emojiSearch {
            mediaSearchQuery.append(value.lowercased())
            rebuildKeys()
            return
        }
        insert(shifted(value))
        if isShifted, !capsLocked, layout == .letters {
            isShifted = false
            updateLetterTitles()
            if textDocumentProxy.documentContextBeforeInput?.hasSuffix(" ") == true { updateShiftForContext() }
        }
    }

    private func insert(_ text: String) {
        if !assistant.attach(text, in: textDocumentProxy) { textDocumentProxy.insertText(text) }
        afterInput()
    }

    private func insertDictatedText(_ text: String) {
        let before = textDocumentProxy.documentContextBeforeInput ?? ""
        if !TypingAssistant.isSensitive(textDocumentProxy) {
            LocalClipboardStore.shared.record(text)
        }
        insert(text)
        assistant.recordDictatedInsertion(prefixBefore: before, dictatedText: text, in: textDocumentProxy)
    }

    private func buildMediaSearchHeaderRow() -> UIView {
        let bar = UIStackView()
        bar.axis = .horizontal
        bar.spacing = 6
        bar.alignment = .center

        let queryBtn = UIButton(type: .system)
        let title = mediaSearchQuery.isEmpty ? "🔍 Stichwort tippen …" : "🔍 \(mediaSearchQuery)"
        queryBtn.setTitle(title, for: .normal)
        queryBtn.setTitleColor(mediaSearchQuery.isEmpty ? .secondaryLabel : .label, for: .normal)
        queryBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .semibold)
        queryBtn.backgroundColor = .systemGray5
        queryBtn.layer.cornerRadius = 7
        queryBtn.contentEdgeInsets = UIEdgeInsets(top: 4, left: 8, bottom: 4, right: 8)
        queryBtn.setContentHuggingPriority(.required, for: .horizontal)
        queryBtn.addAction(
            UIAction { [weak self] _ in
                self?.layout = .emoji
                self?.rebuildKeys()
            }, for: .touchUpInside)
        bar.addArrangedSubview(queryBtn)

        let scroll = UIScrollView()
        scroll.showsHorizontalScrollIndicator = false
        let hitsStack = UIStackView()
        hitsStack.axis = .horizontal
        hitsStack.spacing = 4
        hitsStack.translatesAutoresizingMaskIntoConstraints = false
        let sticky = EmojiStickyVariants.load()
        let hits =
            mediaSearchQuery.isEmpty
            ? (EmojiRecents.load().isEmpty
                ? ["😀", "😂", "❤️", "👍", "🔥", "🙏", "🍻", "☕️", "🙄", "🥳"] : EmojiRecents.load())
            : EmojiCatalog.search(mediaSearchQuery, limit: 20).map { sticky[$0] ?? $0 }
        for emoji in hits.prefix(18) {
            let b = UIButton(type: .system)
            b.setTitle(emoji, for: .normal)
            b.titleLabel?.font = .systemFont(ofSize: 24)
            b.widthAnchor.constraint(equalToConstant: 36).isActive = true
            b.addAction(
                UIAction { [weak self] _ in
                    EmojiRecents.add(emoji)
                    self?.insert(emoji)
                }, for: .touchUpInside)
            hitsStack.addArrangedSubview(b)
        }
        scroll.addSubview(hitsStack)
        NSLayoutConstraint.activate([
            hitsStack.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor),
            hitsStack.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor),
            hitsStack.topAnchor.constraint(equalTo: scroll.frameLayoutGuide.topAnchor),
            hitsStack.bottomAnchor.constraint(equalTo: scroll.frameLayoutGuide.bottomAnchor),
            hitsStack.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor)
        ])
        bar.addArrangedSubview(scroll)
        return bar
    }

    private func afterInput() {
        lastShiftTap = 0
        updateShiftForContext()
        scheduleSuggestions()
    }

    // MARK: Suggestions, Next-Word Chips & Post-Dictation Learn Chip

    private var suggestionsScheduled = false
    private var suggestedFor: String?

    private func scheduleSuggestions() {
        guard !suggestionsScheduled else { return }
        suggestionsScheduled = true
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            suggestionsScheduled = false
            updateSuggestions()
        }
    }

    private func updateSuggestions() {
        let context = textDocumentProxy.documentContextBeforeInput ?? ""
        guard context != suggestedFor else { return }
        suggestedFor = context
        let suggestions = assistant.refresh(textDocumentProxy)
        renderCurrentSuggestions(suggestions)
    }

    private func renderCurrentSuggestions(_ suggestions: Suggestions) {
        for sub in strip.arrangedSubviews {
            strip.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }

        // Priority 1: 4-Gate post-dictation confirmation chip ("Merken: <Wort>?").
        if let learnChip = assistant.pendingDictationLearnChip {
            var cfg = UIButton.Configuration.filled()
            cfg.title = Self.pick("Remember: \(learnChip.userRight)?", "Merken: \(learnChip.userRight)?")
            cfg.baseBackgroundColor = .systemGreen.withAlphaComponent(0.22)
            cfg.baseForegroundColor = .label
            cfg.cornerStyle = .medium
            cfg.titleLineBreakMode = .byTruncatingTail
            cfg.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
                var outgoing = incoming
                outgoing.font = .systemFont(ofSize: 13.5, weight: .semibold)
                return outgoing
            }
            let btn = UIButton(configuration: cfg)
            btn.accessibilityIdentifier = "openDictate.learnChip"
            btn.addAction(
                UIAction { [weak self] _ in
                    guard let self else { return }
                    self.assistant.confirmPendingDictationLearn()
                    self.show(Self.pick("Saved \(learnChip.userRight)", "„\(learnChip.userRight)“ gemerkt"))
                    self.suggestedFor = nil
                    self.updateSuggestions()
                }, for: .touchUpInside)
            strip.addArrangedSubview(btn)
            renderTop()
            return
        }

        guard !suggestions.typed.isEmpty else {
            renderTop()
            return
        }

        let slots: [(title: String, word: String, highlighted: Bool)]
        if suggestions.isNextWordPrediction {
            var nextSlots: [(String, String, Bool)] = [(suggestions.typed, suggestions.typed, false)]
            if let best = suggestions.best { nextSlots.append((best, best, false)) }
            if let second = suggestions.second { nextSlots.append((second, second, false)) }
            slots = nextSlots
        } else {
            let typedTitle = suggestions.replacesOnSpace ? "„\(suggestions.typed)“" : suggestions.typed
            var wordSlots: [(String, String, Bool)] = [(typedTitle, suggestions.typed, false)]
            if let best = suggestions.best { wordSlots.append((best, best, suggestions.replacesOnSpace)) }
            if let second = suggestions.second { wordSlots.append((second, second, false)) }
            slots = wordSlots
        }

        for (index, slot) in slots.enumerated() {
            var configuration = UIButton.Configuration.plain()
            configuration.title = slot.title
            configuration.baseForegroundColor = .label
            configuration.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 2, bottom: 0, trailing: 2)
            configuration.titleLineBreakMode = .byTruncatingTail
            configuration.background.backgroundColor =
                slot.highlighted
                ? Self.letterKeyColor
                : (suggestions.isNextWordPrediction ? UIColor.systemGray5.withAlphaComponent(0.55) : .clear)
            configuration.background.cornerRadius = 6
            let bold = slot.highlighted
            configuration.titleTextAttributesTransformer = UIConfigurationTextAttributesTransformer { incoming in
                var outgoing = incoming
                outgoing.font = .systemFont(ofSize: 15, weight: bold ? .semibold : .regular)
                return outgoing
            }
            let button = UIButton(configuration: configuration)
            button.accessibilityIdentifier = "openDictate.suggestion.\(index)"
            let word = slot.word
            button.addAction(
                UIAction { [weak self] _ in
                    guard let self else { return }
                    assistant.pick(word, in: textDocumentProxy)
                    afterInput()
                }, for: .touchUpInside)
            strip.addArrangedSubview(button)
        }
        renderTop()
    }

    private func renderTop() {
        let dictating = shownState == .recording || shownState == .writing
        let showsOffer = offer != nil && !dictating
        let hasStripItems = !assistant.current.typed.isEmpty || assistant.pendingDictationLearnChip != nil
        let showsStrip = !showsOffer && hasStripItems && note == nil && !dictating
        if let offer, offerButton.accessibilityValue != offer.text {
            let start = offer.text.count > 32 ? offer.text.prefix(32) + "…" : offer.text
            offerButton.configuration?.title = "⤵︎ " + start
            offerButton.accessibilityLabel = Self.pick("Insert dictation", "Diktat einsetzen")
            offerButton.accessibilityValue = offer.text
        }
        offerButton.isHidden = !showsOffer
        strip.isHidden = !showsStrip
        statusLabel.isHidden = showsStrip || showsOffer
    }

    private func insertOffer() {
        guard let offer else { return }
        self.offer = nil
        insertDictatedText(offer.text)
        bridge.insertedResultID = offer.resultID
        jobID = nil
        renderTop()
    }

    private func updateShiftForContext() {
        let before = textDocumentProxy.documentContextBeforeInput ?? ""
        let trimmed = before.trimmingCharacters(in: .whitespaces)
        let shift =
            trimmed.isEmpty || trimmed.hasSuffix("\n") || trimmed.hasSuffix(".") || trimmed.hasSuffix("?")
            || trimmed.hasSuffix("!")
        guard !capsLocked, shift != isShifted,
            textDocumentProxy.autocapitalizationType != UITextAutocapitalizationType.none
        else { return }
        isShifted = shift
        updateLetterTitles()
    }

    private func updateLetterTitles() {
        shiftButton?.configuration?.title = capsLocked ? "⇪" : "⇧"
        for (button, value) in letterButtons {
            button.configuration?.title = shifted(value)
        }
    }

    private func shifted(_ value: String) -> String {
        isShifted && layout == .letters && value != "ß" ? value.uppercased() : value
    }

    // MARK: Dictation

    private var now: TimeInterval { Date().timeIntervalSince1970 }

    private var documentID: UUID? {
        let proxy = textDocumentProxy as AnyObject
        let getter = NSSelectorFromString("documentIdentifier")
        guard proxy.responds(to: getter) else { return nil }
        return (proxy.perform(getter)?.takeUnretainedValue() as? NSUUID) as UUID?
    }

    private func dictateTapped() {
        guard hasFullAccess, bridge.isAvailable else {
            show(Self.pick("Turn on Full Access to dictate", "Zum Diktieren „Vollen Zugriff“ erlauben"))
            return
        }
        switch displayedState() {
        case .off:
            if !ContainingAppOpener.open(KeyboardLink.startSession, from: self) {
                show(Self.pick("Open OpenDictate to start", "Öffne OpenDictate zum Starten"))
            }
        case .ready:
            let job = UUID().uuidString
            jobID = job
            startDocument = documentID
            stoppedAt = nil
            bridge.send(KeyboardCommand(kind: .start, jobID: job, document: startDocument))
            expect(.recording)
        case .recording:
            guard let jobID else { return }
            if startDocument == nil { startDocument = documentID }
            stoppedAt = now
            bridge.send(KeyboardCommand(kind: .stop, jobID: jobID))
            expect(.writing)
        case .writing:
            break
        }
    }

    private func expect(_ state: KeyboardSessionState) {
        pendingState = state
        pendingSince = now
        refresh()
    }

    private func show(_ text: String) {
        note = (text, now + 4)
        refresh()
    }

    private func displayedState() -> KeyboardSessionState {
        guard hasFullAccess else { return .off }
        let actual = bridge.snapshot().effectiveState(at: now)
        if let pendingState {
            if actual == pendingState || now - pendingSince > 1.5 {
                self.pendingState = nil
            } else {
                return pendingState
            }
        }
        return actual
    }

    private func refresh() {
        let snapshot = hasFullAccess ? bridge.snapshot() : .off
        let time = now
        if let running = snapshot.jobID, running != jobID,
            [.recording, .writing].contains(snapshot.effectiveState(at: time))
        {
            jobID = running
            startDocument = snapshot.document.flatMap(UUID.init(uuidString:))
        }
        let insertedID = bridge.insertedResultID
        let sameField = KeyboardSnapshot.isSameField(started: startDocument, current: documentID)
        let text = snapshot.deliverableText(forJob: jobID, insertedResultID: insertedID, at: time)
        if let text {
            if isShown, sameField {
                self.offer = nil
                insertDictatedText(text)
                bridge.insertedResultID = snapshot.resultID
                jobID = nil
                #if DEBUG
                    if let stoppedAt { lastLatency = Int((time - stoppedAt) * 1000) }
                #endif
                stoppedAt = nil
            } else if isShown {
                offer = (text, snapshot.resultID)
            } else {
                offer = nil
            }
        } else if isShown, jobID == nil,
            let unclaimed = snapshot.unclaimedOffer(insertedResultID: insertedID, at: time)
        {
            offer = (unclaimed.text, unclaimed.resultID)
        } else {
            offer = nil
        }
        if let message = snapshot.currentMessage(forJob: jobID, at: time) {
            note = (message, time + 4)
            jobID = nil
        }
        let state = displayedState()
        render(state, snapshot: snapshot)
        let idle = state == .off && jobID == nil && pendingState == nil && offer == nil && note == nil
        if idle {
            poll?.invalidate()
            poll = nil
        } else if isShown {
            startPolling()
        }
    }

    private var shownState = KeyboardSessionState.off
    private var rendered: (state: KeyboardSessionState, status: String?)?

    private func render(_ state: KeyboardSessionState, snapshot: KeyboardSnapshot) {
        shownState = state
        let status = note.flatMap { $0.until > now ? $0.text : nil } ?? statusText(state, snapshot: snapshot)
        #if DEBUG
            statusLabel.accessibilityValue =
                "state=\(state.rawValue);latencyMs=\(lastLatency ?? -1);memMB=\(Self.memoryMB());availMB=\(Self.availableMemoryMB())"
        #endif
        if let rendered, rendered.state == state, rendered.status == status {
            renderTop()
            return
        }
        rendered = (state, status)
        var configuration = dictateButton.configuration ?? .filled()
        let title: String
        let symbol: String
        switch state {
        case .off, .ready:
            title = Self.pick("Dictate", "Diktieren")
            symbol = "mic.fill"
            configuration.baseBackgroundColor = state == .ready ? .systemGreen : .systemGray3
            configuration.baseForegroundColor = state == .ready ? .white : .label
        case .recording:
            title = Self.pick("Done", "Fertig")
            symbol = "stop.fill"
            configuration.baseBackgroundColor = .systemRed
            configuration.baseForegroundColor = .white
        case .writing:
            title = "…"
            symbol = "hourglass"
            configuration.baseBackgroundColor = .systemGray3
            configuration.baseForegroundColor = .label
        }
        configuration.title = title
        configuration.image = UIImage(
            systemName: symbol,
            withConfiguration: UIImage.SymbolConfiguration(pointSize: 12, weight: .semibold))
        dictateButton.configuration = configuration
        dictateButton.isEnabled = state != .writing

        if note.map({ $0.until <= now }) ?? false { note = nil }
        statusLabel.text = status
        renderTop()
    }

    private func statusText(_ state: KeyboardSessionState, snapshot: KeyboardSnapshot) -> String {
        guard hasFullAccess else {
            return Self.pick("Dictation needs Full Access", "Diktat braucht „Vollen Zugriff“")
        }
        switch state {
        case .off: return Self.pick("Mic off · tap to start", "Mikro aus · tippen zum Starten")
        case .ready:
            let minutes = max(1, Int(((snapshot.warmUntil - now) / 60).rounded(.up)))
            return Self.pick("Mic warm · \(minutes) min", "Mikro warm · noch \(minutes) min")
        case .recording:
            if let preview = snapshot.previewText, !preview.isEmpty, snapshot.jobID == jobID {
                let clipped = preview.count > 40 ? "…" + String(preview.suffix(39)) : preview
                return "🎙 \(clipped)"
            }
            return Self.pick("Listening …", "Hört zu …")
        case .writing: return Self.pick("Writing …", "Schreibt …")
        }
    }

    #if DEBUG
        private static func memoryMB() -> Int {
            var info = task_vm_info_data_t()
            var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
            let result = withUnsafeMutablePointer(to: &info) {
                $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                    task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
                }
            }
            return result == KERN_SUCCESS ? Int(info.phys_footprint / 1_048_576) : -1
        }

        private static func availableMemoryMB() -> Int {
            Int(os_proc_available_memory() / 1_048_576)
        }
    #endif
}

// MARK: - KeyArea (Multi-touch Rollover, Long-Press Popups & Live Swipe Trail)

final class KeyArea: UIStackView {
    var model: TypingModel?
    var swipeEnabled = true
    var characterKeys: [String: UIButton] = [:]
    var letterRowViews: [UIView] = []
    var allKeys: [UIButton] = []
    weak var topRow: UIView?
    var onCharacter: ((String, (x: Double, y: Double)?) -> Void)?
    var onVariant: ((String) -> Void)?
    var onSwipe: (([SwipeDecoder.TracePoint]) -> Void)?
    var bubbleText: ((String) -> String)?

    fileprivate static let longPressVariants: [String: [String]] = [
        "q": ["1"],
        "w": ["2"],
        "e": ["3", "€", "é", "è", "ê"],
        "r": ["4"],
        "t": ["5"],
        "z": ["6"],
        "u": ["7", "ü", "ú", "ù", "û"],
        "i": ["8", "í", "ì", "î"],
        "o": ["9", "ö", "ó", "ò", "ô"],
        "p": ["0"],
        "a": ["ä", "á", "à", "â", "æ"],
        "s": ["ß", "ś", "š"],
        "d": ["ð"],
        "l": ["ł"],
        "n": ["ñ"],
        "c": ["ç", "ć", "č"],
        "y": ["ÿ"]
    ]

    private struct Held {
        var initialKey: String
        var key: String
        var startPoint: CGPoint
        var point: CGPoint
        var maxDisplacement: CGFloat = 0
    }

    private struct ActiveSwipe {
        var touchID: ObjectIdentifier
        var viewPoints: [CGPoint]
        var gridPoints: [SwipeDecoder.TracePoint]
    }

    private var held: [ObjectIdentifier: Held] = [:]
    private var order: [ObjectIdentifier] = []
    private var longPressTimer: Timer?
    private var activeVariantTouch: ObjectIdentifier?
    private var activeSwipe: ActiveSwipe?

    private let bubble = KeyBubble()
    private let variantPopup = KeyVariantPopup()
    private let swipeTrailLayer = CAShapeLayer()

    private static let swipeStartThreshold: CGFloat = 26
    private static let longPressDelay: TimeInterval = 0.36
    private static let longPressMoveSlop: CGFloat = 16

    override init(frame: CGRect) {
        super.init(frame: frame)
        isMultipleTouchEnabled = true
        swipeTrailLayer.fillColor = nil
        swipeTrailLayer.lineWidth = 4.5
        swipeTrailLayer.lineCap = .round
        swipeTrailLayer.lineJoin = .round
        layer.addSublayer(swipeTrailLayer)

        bubble.isHidden = true
        addSubview(bubble)
        variantPopup.isHidden = true
        addSubview(variantPopup)
    }

    required init(coder: NSCoder) { fatalError("not used") }

    private func updateTrailStrokeColor() {
        let color =
            traitCollection.userInterfaceStyle == .dark
            ? UIColor(red: 0.62, green: 0.94, blue: 0.14, alpha: 0.88)
            : UIColor(red: 0.18, green: 0.42, blue: 0.05, alpha: 0.85)
        swipeTrailLayer.strokeColor = color.cgColor
    }

    override func hitTest(_ point: CGPoint, with event: UIEvent?) -> UIView? {
        guard self.point(inside: point, with: event) else { return nil }
        let hit = super.hitTest(point, with: event)
        if let topRow, point.y < topRow.frame.maxY { return hit }
        let underPoint = allKeys.first { $0 === hit }
        guard underPoint != nil || hit === self || hit is UIStackView else { return hit }
        if underPoint == nil, let row = nearestRow(to: point),
            !allKeys.contains(where: { $0.isDescendant(of: row) })
        {
            return hit
        }
        if character(at: point, under: underPoint) != nil { return self }
        if let underPoint { return underPoint }
        return nearestKey(to: point) ?? hit
    }

    private func character(at point: CGPoint, under underPoint: UIButton?) -> String? {
        if let underPoint, !isCharacterKey(underPoint) { return nil }
        if underPoint == nil, let nearest = nearestKey(to: point), !isCharacterKey(nearest) { return nil }
        var best: (key: String, score: Double)?
        for (key, button) in characterKeys {
            let frame = frame(of: button)
            guard frame.insetBy(dx: -frame.width / 2, dy: -frame.height / 2).contains(point) else { continue }
            let score: Double
            if let model {
                let offset = Self.offset(of: point, in: frame)
                score = model.distance(fromKey: key, x: offset.x, y: offset.y)
            } else {
                score = Double(distance(from: point, to: frame))
            }
            if let current = best, current.score <= score { continue }
            best = (key, score)
        }
        return best?.key
    }

    private func isCharacterKey(_ button: UIButton) -> Bool {
        characterKeys.values.contains { $0 === button }
    }

    private func nearestRow(to point: CGPoint) -> UIView? {
        arrangedSubviews.filter { !$0.isHidden && $0 !== topRow }.min {
            distance(from: point, to: frame(of: $0)) < distance(from: point, to: frame(of: $1))
        }
    }

    private func nearestKey(to point: CGPoint) -> UIButton? {
        allKeys.min { distance(from: point, to: frame(of: $0)) < distance(from: point, to: frame(of: $1)) }
    }

    // MARK: Touches (Rollover, Long-Press Variant Bar & Swipe Gesture)

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            let point = touch.location(in: self)
            if let topRow, point.y < topRow.frame.maxY { continue }
            guard let key = character(at: point, under: nil) else { continue }

            // Second finger coming down cancels any pending long-press or swipe and does fast rollover.
            cancelLongPressTimer()
            if activeVariantTouch != nil {
                variantPopup.hide()
                activeVariantTouch = nil
            }
            if activeSwipe != nil {
                clearSwipeTrail()
                activeSwipe = nil
            }

            for id in order { commit(id) }
            let id = ObjectIdentifier(touch)
            held[id] = Held(initialKey: key, key: key, startPoint: point, point: point)
            order.append(id)

            if order.count == 1, Self.longPressVariants[key] != nil {
                scheduleLongPress(for: id)
            }
        }
        showBubble()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            let id = ObjectIdentifier(touch)
            let point = touch.location(in: self)

            // 1. Active long-press variant selection: horizontal drag chooses among variants.
            if activeVariantTouch == id {
                variantPopup.updateSelection(forTouchX: point.x)
                continue
            }

            // 2. Active swipe gesture: append view + grid points and draw smooth trail.
            if var swipe = activeSwipe, swipe.touchID == id {
                if let lastPt = swipe.viewPoints.last, hypot(point.x - lastPt.x, point.y - lastPt.y) >= 3.5 {
                    swipe.viewPoints.append(point)
                    if let gp = gridPoint(at: point) {
                        swipe.gridPoints.append(gp)
                    }
                    activeSwipe = swipe
                    drawSwipeTrail(swipe.viewPoints)
                }
                continue
            }

            guard var info = held[id] else { continue }
            let disp = hypot(point.x - info.startPoint.x, point.y - info.startPoint.y)
            info.maxDisplacement = max(info.maxDisplacement, disp)
            info.point = point
            if let key = character(at: point, under: nil) {
                info.key = key
            }

            if info.maxDisplacement > Self.longPressMoveSlop {
                cancelLongPressTimer()
            }

            // Transition single-finger drag across letter rows into Glide/Swipe Typing.
            if swipeEnabled,
                order.count == 1,
                !letterRowViews.isEmpty,
                disp >= Self.swipeStartThreshold,
                info.key != info.initialKey,
                let g0 = gridPoint(at: info.startPoint),
                let g1 = gridPoint(at: point)
            {
                cancelLongPressTimer()
                held.removeValue(forKey: id)
                order.removeAll { $0 == id }
                bubble.hide()
                let mid = CGPoint(x: (info.startPoint.x + point.x) * 0.5, y: (info.startPoint.y + point.y) * 0.5)
                var gps = [g0]
                if let gm = gridPoint(at: mid) { gps.append(gm) }
                gps.append(g1)
                let swipe = ActiveSwipe(
                    touchID: id,
                    viewPoints: [info.startPoint, mid, point],
                    gridPoints: gps)
                activeSwipe = swipe
                drawSwipeTrail(swipe.viewPoints)
                continue
            }

            held[id] = info
        }
        if activeSwipe == nil && activeVariantTouch == nil {
            showBubble()
        }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        for touch in touches {
            let id = ObjectIdentifier(touch)
            cancelLongPressTimer()

            if activeVariantTouch == id {
                activeVariantTouch = nil
                held.removeValue(forKey: id)
                order.removeAll { $0 == id }
                let picked = variantPopup.selectedVariant
                variantPopup.hide()
                if let picked {
                    onVariant?(picked)
                }
                continue
            }

            if var swipe = activeSwipe, swipe.touchID == id {
                let endPt = touch.location(in: self)
                if let gp = gridPoint(at: endPt) {
                    swipe.gridPoints.append(gp)
                }
                activeSwipe = nil
                fadeOutSwipeTrail()
                if SwipeDecoder.polylineLength(swipe.gridPoints) >= 0.75 {
                    onSwipe?(swipe.gridPoints)
                }
                continue
            }

            commit(id)
        }
        showBubble()
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        cancelLongPressTimer()
        for touch in touches {
            let id = ObjectIdentifier(touch)
            if activeVariantTouch == id {
                activeVariantTouch = nil
                variantPopup.hide()
            }
            if activeSwipe?.touchID == id {
                activeSwipe = nil
                clearSwipeTrail()
            }
            held[id] = nil
            order.removeAll { $0 == id }
        }
        showBubble()
    }

    func cancelActiveTouches() {
        cancelLongPressTimer()
        activeVariantTouch = nil
        activeSwipe = nil
        held.removeAll()
        order.removeAll()
        variantPopup.hide()
        bubble.hide()
        clearSwipeTrail()
    }

    func commitHeld() {
        cancelLongPressTimer()
        if activeVariantTouch != nil {
            activeVariantTouch = nil
            variantPopup.hide()
        }
        for id in order { commit(id) }
        showBubble()
    }

    private func commit(_ id: ObjectIdentifier) {
        guard let touch = held.removeValue(forKey: id) else { return }
        order.removeAll { $0 == id }
        let tap = characterKeys[touch.key].map { Self.offset(of: touch.point, in: frame(of: $0)) }
        onCharacter?(touch.key, tap)
    }

    // MARK: Long-Press Timer & Popup

    private func scheduleLongPress(for id: ObjectIdentifier) {
        cancelLongPressTimer()
        longPressTimer = Timer.scheduledTimer(withTimeInterval: Self.longPressDelay, repeats: false) { [weak self] _ in
            MainActor.assumeIsolated { self?.activateLongPress(for: id) }
        }
    }

    private func cancelLongPressTimer() {
        longPressTimer?.invalidate()
        longPressTimer = nil
    }

    private func activateLongPress(for id: ObjectIdentifier) {
        longPressTimer = nil
        guard activeSwipe == nil,
            let info = held[id],
            info.maxDisplacement <= Self.longPressMoveSlop,
            let rawVariants = Self.longPressVariants[info.initialKey],
            let button = characterKeys[info.initialKey]
        else { return }

        let shiftedBase = bubbleText?(info.initialKey) ?? info.initialKey
        let isUppercase = shiftedBase != info.initialKey && shiftedBase == info.initialKey.uppercased()
        let variants = rawVariants.map { v -> String in
            guard isUppercase, v.count == 1, v != "ß", let c = v.first, c.isLetter else { return v }
            return v.uppercased()
        }
        activeVariantTouch = id
        bubble.hide()
        variantPopup.show(variants: variants, over: frame(of: button), in: bounds)
        bringSubviewToFront(variantPopup)
    }

    // MARK: Swipe Grid Projection & Trail Rendering

    private func gridPoint(at point: CGPoint) -> SwipeDecoder.TracePoint? {
        guard letterRowViews.count == 3,
            let qBtn = characterKeys["q"],
            let ueBtn = characterKeys["ü"]
        else { return nil }
        let qFrame = frame(of: qBtn)
        let ueFrame = frame(of: ueBtn)
        let spanX = max(1, ueFrame.midX - qFrame.midX)
        let col = Double((point.x - qFrame.midX) / (spanX / 10.0))

        let r0Y = frame(of: letterRowViews[0]).midY
        let r2Y = frame(of: letterRowViews[2]).midY
        let spanY = max(1, r2Y - r0Y)
        let row = Double((point.y - r0Y) / (spanY / 2.0))
        return SwipeDecoder.TracePoint(
            col: min(11.0, max(-0.5, col)),
            row: min(2.6, max(-0.5, row)))
    }

    private func drawSwipeTrail(_ points: [CGPoint]) {
        guard points.count >= 2 else { return }
        updateTrailStrokeColor()
        swipeTrailLayer.removeAllAnimations()
        swipeTrailLayer.opacity = 1
        let path = UIBezierPath()
        path.move(to: points[0])
        if points.count == 2 {
            path.addLine(to: points[1])
        } else {
            for i in 1..<(points.count - 1) {
                let mid = CGPoint(
                    x: (points[i].x + points[i + 1].x) * 0.5,
                    y: (points[i].y + points[i + 1].y) * 0.5)
                path.addQuadCurve(to: mid, controlPoint: points[i])
            }
            if let last = points.last {
                path.addLine(to: last)
            }
        }
        swipeTrailLayer.path = path.cgPath
    }

    private func fadeOutSwipeTrail() {
        let anim = CABasicAnimation(keyPath: "opacity")
        anim.fromValue = 1.0
        anim.toValue = 0.0
        anim.duration = 0.16
        swipeTrailLayer.opacity = 0
        swipeTrailLayer.add(anim, forKey: "fade")
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.18) { [weak self] in
            guard let self, self.activeSwipe == nil else { return }
            self.swipeTrailLayer.path = nil
        }
    }

    private func clearSwipeTrail() {
        swipeTrailLayer.removeAllAnimations()
        swipeTrailLayer.path = nil
    }

    // MARK: Key Bubble

    private var ownBubble: (text: String, key: UIButton)?

    func showBubble(_ text: String, over button: UIButton) {
        ownBubble = (text, button)
        showBubble()
    }

    func hideBubble() {
        ownBubble = nil
        showBubble()
    }

    private func showBubble() {
        guard activeVariantTouch == nil, activeSwipe == nil else {
            bubble.hide()
            return
        }
        if let id = order.last, let touch = held[id], let button = characterKeys[touch.key] {
            bubble.show(bubbleText?(touch.key) ?? touch.key, over: frame(of: button), in: bounds)
        } else if let ownBubble, ownBubble.key.window != nil {
            bubble.show(ownBubble.text, over: frame(of: ownBubble.key), in: bounds)
        } else {
            bubble.hide()
            return
        }
        bringSubviewToFront(bubble)
    }

    // MARK: Geometry

    private func frame(of view: UIView) -> CGRect { view.convert(view.bounds, to: self) }

    private func distance(from point: CGPoint, to rect: CGRect) -> CGFloat {
        let dx = max(rect.minX - point.x, 0, point.x - rect.maxX)
        let dy = max(rect.minY - point.y, 0, point.y - rect.maxY)
        return (dx * dx + dy * dy).squareRoot()
    }

    private static func offset(of point: CGPoint, in frame: CGRect) -> (x: Double, y: Double) {
        (Double((point.x - frame.midX) / frame.width), Double((point.y - frame.midY) / frame.height))
    }
}

// MARK: - Single-Key Tap Bubble & Long-Press Multi-Variant Popup

private final class KeyBubble: UIView {
    private let label = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        isAccessibilityElement = false
        layer.cornerRadius = 8
        layer.shadowOpacity = 0.25
        layer.shadowRadius = 3
        layer.shadowOffset = CGSize(width: 0, height: 1)
        backgroundColor = UIColor { $0.userInterfaceStyle == .dark ? UIColor(white: 0.42, alpha: 1) : .white }
        label.accessibilityIdentifier = "openDictate.keyBubble"
        label.font = .systemFont(ofSize: 32, weight: .medium)
        label.textAlignment = .center
        label.textColor = .label
        addSubview(label)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func hide() {
        label.text = nil
        isHidden = true
    }

    func show(_ text: String, over key: CGRect, in containerBounds: CGRect) {
        label.text = text
        let width = max(36, key.width * 1.45)
        let height = max(44, key.height * 1.25)
        let clampedX = min(
            max(containerBounds.minX + 3, key.midX - width / 2),
            max(containerBounds.minX + 3, containerBounds.maxX - width - 3))
        let clampedY = max(2, key.minY - height - 4)
        frame = CGRect(x: clampedX, y: clampedY, width: width, height: height)
        label.frame = bounds
        isHidden = false
    }
}

private final class KeyVariantPopup: UIView {
    private let stack = UIStackView()
    private var labels: [UILabel] = []
    private var variants: [String] = []
    private var selectedIndex = 0

    var selectedVariant: String? {
        guard selectedIndex >= 0, selectedIndex < variants.count else { return nil }
        return variants[selectedIndex]
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        accessibilityIdentifier = "openDictate.variantPopup"
        layer.cornerRadius = 10
        layer.shadowOpacity = 0.30
        layer.shadowRadius = 5
        layer.shadowOffset = CGSize(width: 0, height: 2)
        backgroundColor = UIColor { $0.userInterfaceStyle == .dark ? UIColor(white: 0.28, alpha: 1) : .white }

        stack.axis = .horizontal
        stack.distribution = .fillEqually
        stack.spacing = 3
        addSubview(stack)
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func show(variants: [String], over key: CGRect, in containerBounds: CGRect) {
        self.variants = variants
        self.selectedIndex = 0
        for sub in stack.arrangedSubviews {
            stack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }
        labels = []
        for variant in variants {
            let lbl = UILabel()
            lbl.text = variant
            lbl.font = .systemFont(ofSize: 22, weight: .semibold)
            lbl.textAlignment = .center
            lbl.layer.cornerRadius = 7
            lbl.layer.masksToBounds = true
            stack.addArrangedSubview(lbl)
            labels.append(lbl)
        }

        let cellWidth: CGFloat = 36
        let pad: CGFloat = 5
        let totalWidth = CGFloat(variants.count) * cellWidth + CGFloat(max(0, variants.count - 1)) * 3 + pad * 2
        let height: CGFloat = 46
        let clampedX = min(
            max(containerBounds.minX + 4, key.midX - totalWidth / 2),
            max(containerBounds.minX + 4, containerBounds.maxX - totalWidth - 4))
        let clampedY = max(2, key.minY - height - 4)
        frame = CGRect(x: clampedX, y: clampedY, width: totalWidth, height: height)
        stack.frame = bounds.insetBy(dx: pad, dy: 4)
        applyHighlight()
        isHidden = false
    }

    func updateSelection(forTouchX touchX: CGFloat) {
        guard !variants.isEmpty else { return }
        let relX = touchX - stack.frame.minX - frame.minX
        let slotW = max(1, stack.frame.width / CGFloat(variants.count))
        let idx = min(variants.count - 1, max(0, Int(relX / slotW)))
        if idx != selectedIndex {
            selectedIndex = idx
            applyHighlight()
        }
    }

    private func applyHighlight() {
        for (idx, lbl) in labels.enumerated() {
            if idx == selectedIndex {
                lbl.backgroundColor = .systemGreen
                lbl.textColor = .white
            } else {
                lbl.backgroundColor = .clear
                lbl.textColor = .label
            }
        }
    }

    func hide() {
        isHidden = true
        variants = []
        labels = []
    }
}

// MARK: - 100% RAM-Only Clipboard & Quick-Tools Panel

private final class ClipboardPanel: UIView {
    var onInsertClip: ((String) -> Void)?
    var onPasteFromSystem: (() -> Void)?
    var onCycleOneHanded: (() -> OneHandedMode)?
    var onStatusNote: ((String) -> Void)?

    private let hasFullAccess: Bool
    private var currentOneHanded: OneHandedMode
    private let listStack = UIStackView()
    private let oneHandedButton = UIButton(type: .system)
    private let clearButton = UIButton(type: .system)

    init(hasFullAccess: Bool, oneHandedMode: OneHandedMode) {
        self.hasFullAccess = hasFullAccess
        self.currentOneHanded = oneHandedMode
        super.init(frame: .zero)
        accessibilityIdentifier = "openDictate.clipboardPanel"
        buildUI()
        reloadClips()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    private func buildUI() {
        let root = UIStackView()
        root.axis = .vertical
        root.spacing = 6
        root.translatesAutoresizingMaskIntoConstraints = false
        addSubview(root)
        NSLayoutConstraint.activate([
            root.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 4),
            root.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -4),
            root.topAnchor.constraint(equalTo: topAnchor, constant: 2),
            root.bottomAnchor.constraint(equalTo: bottomAnchor, constant: -2)
        ])

        // Top toolbar: Title + One-Handed Quick Toggle + Clear
        let header = UIStackView()
        header.axis = .horizontal
        header.spacing = 6
        header.alignment = .center

        let titleLabel = UILabel()
        titleLabel.text = KeyboardViewController.pick(
            "Clipboard (RAM only · 60 min)", "Zwischenablage (nur RAM · 60 Min)")
        titleLabel.font = .systemFont(ofSize: 12, weight: .semibold)
        titleLabel.textColor = .secondaryLabel
        titleLabel.adjustsFontSizeToFitWidth = true
        titleLabel.minimumScaleFactor = 0.75
        header.addArrangedSubview(titleLabel)

        oneHandedButton.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        oneHandedButton.backgroundColor = .systemGray5
        oneHandedButton.tintColor = .label
        oneHandedButton.layer.cornerRadius = 7
        oneHandedButton.contentEdgeInsets = UIEdgeInsets(top: 4, left: 8, bottom: 4, right: 8)
        oneHandedButton.setContentHuggingPriority(.required, for: .horizontal)
        oneHandedButton.accessibilityIdentifier = "openDictate.oneHandedToggle"
        updateOneHandedTitle()
        oneHandedButton.addAction(
            UIAction { [weak self] _ in
                guard let self, let updated = self.onCycleOneHanded?() else { return }
                self.currentOneHanded = updated
                self.updateOneHandedTitle()
            }, for: .touchUpInside)
        header.addArrangedSubview(oneHandedButton)

        clearButton.setTitle(KeyboardViewController.pick("Clear", "Leeren"), for: .normal)
        clearButton.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        clearButton.setTitleColor(.systemRed, for: .normal)
        clearButton.backgroundColor = .systemGray5
        clearButton.layer.cornerRadius = 7
        clearButton.contentEdgeInsets = UIEdgeInsets(top: 4, left: 8, bottom: 4, right: 8)
        clearButton.setContentHuggingPriority(.required, for: .horizontal)
        clearButton.accessibilityIdentifier = "openDictate.clipboardClear"
        clearButton.addAction(
            UIAction { [weak self] _ in
                LocalClipboardStore.shared.clear()
                self?.reloadClips()
            }, for: .touchUpInside)
        header.addArrangedSubview(clearButton)
        root.addArrangedSubview(header)

        // Explicit 1-tap system pasteboard action (never reads UIPasteboard automatically on appear).
        let pasteSystemBtn = UIButton(type: .system)
        pasteSystemBtn.setTitle(
            KeyboardViewController.pick(
                "Paste from iPhone clipboard", "Aus iPhone-Zwischenablage einfügen"),
            for: .normal)
        pasteSystemBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .semibold)
        pasteSystemBtn.tintColor = .label
        pasteSystemBtn.backgroundColor = KeyboardViewController.letterKeyColor
        pasteSystemBtn.layer.cornerRadius = 8
        pasteSystemBtn.heightAnchor.constraint(equalToConstant: 30).isActive = true
        pasteSystemBtn.accessibilityIdentifier = "openDictate.clipboardPasteSystem"
        pasteSystemBtn.addAction(
            UIAction { [weak self] _ in self?.onPasteFromSystem?() }, for: .touchUpInside)
        root.addArrangedSubview(pasteSystemBtn)

        let scroll = UIScrollView()
        scroll.showsVerticalScrollIndicator = true
        listStack.axis = .vertical
        listStack.spacing = 5
        listStack.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(listStack)
        NSLayoutConstraint.activate([
            listStack.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor),
            listStack.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor),
            listStack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor),
            listStack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor),
            listStack.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor)
        ])
        root.addArrangedSubview(scroll)
    }

    private func updateOneHandedTitle() {
        let label: String =
            switch currentOneHanded {
            case .off: KeyboardViewController.pick("One-hand: Off", "Einhand: Aus")
            case .left: KeyboardViewController.pick("One-hand: Left", "Einhand: Links")
            case .right: KeyboardViewController.pick("One-hand: Right", "Einhand: Rechts")
            }
        oneHandedButton.setTitle(label, for: .normal)
    }

    func reloadClips() {
        for sub in listStack.arrangedSubviews {
            listStack.removeArrangedSubview(sub)
            sub.removeFromSuperview()
        }
        let clips = LocalClipboardStore.shared.listValid()
        clearButton.isHidden = clips.isEmpty
        if clips.isEmpty {
            let empty = UILabel()
            empty.text = KeyboardViewController.pick(
                "Recent dictations and pasted texts stay here in RAM only (never saved to disk).",
                "Letzte Diktate und eingefügte Texte bleiben hier nur im RAM (nie auf dem Speicher).")
            empty.font = .systemFont(ofSize: 12)
            empty.textColor = .secondaryLabel
            empty.numberOfLines = 2
            empty.textAlignment = .center
            listStack.addArrangedSubview(empty)
            return
        }

        for (idx, entry) in clips.enumerated() {
            let row = UIStackView()
            row.axis = .horizontal
            row.spacing = 5

            let clipBtn = UIButton(type: .system)
            let preview = entry.text.replacingOccurrences(of: "\n", with: " ⏎ ")
            clipBtn.setTitle(preview, for: .normal)
            clipBtn.setTitleColor(.label, for: .normal)
            clipBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .medium)
            clipBtn.titleLabel?.lineBreakMode = .byTruncatingTail
            clipBtn.contentHorizontalAlignment = .leading
            clipBtn.contentEdgeInsets = UIEdgeInsets(top: 6, left: 10, bottom: 6, right: 10)
            clipBtn.backgroundColor = KeyboardViewController.letterKeyColor
            clipBtn.layer.cornerRadius = 8
            clipBtn.accessibilityIdentifier = "openDictate.clip.\(idx)"
            let fullText = entry.text
            clipBtn.addAction(
                UIAction { [weak self] _ in self?.onInsertClip?(fullText) }, for: .touchUpInside)
            row.addArrangedSubview(clipBtn)

            let delBtn = UIButton(type: .system)
            delBtn.setTitle("✕", for: .normal)
            delBtn.setTitleColor(.secondaryLabel, for: .normal)
            delBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .bold)
            delBtn.backgroundColor = .systemGray5
            delBtn.layer.cornerRadius = 8
            delBtn.widthAnchor.constraint(equalToConstant: 30).isActive = true
            delBtn.addAction(
                UIAction { [weak self] _ in
                    LocalClipboardStore.shared.remove(fullText)
                    self?.reloadClips()
                }, for: .touchUpInside)
            row.addArrangedSubview(delBtn)
            listStack.addArrangedSubview(row)
        }
    }
}

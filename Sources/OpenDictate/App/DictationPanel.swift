import AppKit
import OpenDictateCore

/// UI-only state. A submitted paste command never maps to confirmed success.
@MainActor
final class DictationPanel: NSWindowController {
    typealias Display = DictationDisplay

    private static let pasteDetail = "Per ⌘V eingefügt. Schau kurz im Zielprogramm nach."
    private static let unverifiedPasteDetail =
        "Ob der Text angekommen ist, ließ sich nicht prüfen. Schau kurz nach, bevor du ihn nochmal einfügst."

    var onRecord: (() -> Void)?
    var onSetup: (() -> Void)?
    var onCancel: (() -> Void)?
    var onCopy: (() -> Void)?
    var onSettings: (() -> Void)?
    var onRecovery: (() -> Void)?
    var onRetry: (() -> Void)?
    var onActions: ((NSView) -> Void)?
    /// Reports every state the flow, setup or error paths set, with its detail
    /// line, so the indicator can follow without its own state machine.
    var onDisplayChange: ((Display, String) -> Void)?
    private(set) var display: Display = .ready
    private var busy = false
    private var showingText = false
    private var retryTarget = RetryTarget.openAI
    private var keyViews: [NSView] = []
    private let content = PanelSurface()
    private let iconSurface = PanelSurface(raised: true)
    private let icon = NSImageView()
    private let brand = NSTextField(labelWithString: "OpenDictate")
    private let headline = NSTextField(wrappingLabelWithString: "")
    private let detail = NSTextField(wrappingLabelWithString: "")
    private let shortcut = NSTextField(wrappingLabelWithString: "")
    private let textView = NSTextView()
    private let textScroll = NSScrollView()
    private let primary = TactileButton(title: "Diktat starten", target: nil, action: nil)
    private let secondary = TactileButton(title: "Abbrechen", target: nil, action: nil)
    private let actions = TactileButton(title: "Weitere Aktionen", target: nil, action: nil)
    private let settings = TactileButton(title: "Einstellungen", target: nil, action: nil)
    private var textHeight: NSLayoutConstraint!
    private var currentDetail = "Starte ein Diktat hier oder mit deinem Kürzel."
    private var announcedCountdown: Int?

    init() {
        let panel = DictationUtilityPanel(
            contentRect: NSRect(x: 0, y: 0, width: 360, height: 320),
            styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        panel.title = "OpenDictate"
        panel.isReleasedWhenClosed = false
        panel.hidesOnDeactivate = false
        panel.becomesKeyOnlyIfNeeded = false
        panel.level = .floating
        panel.collectionBehavior = [.fullScreenAuxiliary]
        panel.minSize = NSSize(width: 340, height: 320)
        panel.isMovableByWindowBackground = false
        panel.backgroundColor = PanelColors.background
        super.init(window: panel)
        panel.navigateFocus = { [weak self] reverse in self?.moveKeyboardFocus(reverse: reverse) ?? false }
        build()
        panel.center()
        render()
    }

    required init?(coder: NSCoder) { nil }

    func show(near anchor: NSRect? = nil) {
        guard let window else { return }
        let wasVisible = window.isVisible
        if !window.isVisible, let anchor {
            let screen = NSScreen.screens.first { $0.frame.intersects(anchor) } ?? NSScreen.main
            let visible = screen?.visibleFrame ?? anchor
            window.setFrameOrigin(
                NSPoint(
                    x: max(visible.minX, min(anchor.maxX - window.frame.width, visible.maxX - window.frame.width)),
                    y: max(visible.minY, anchor.minY - window.frame.height - 8)))
        }
        // This must not activate OpenDictate or change the target application.
        window.orderFrontRegardless()
        if !wasVisible {
            NSAccessibility.post(
                element: headline, notification: .announcementRequested,
                userInfo: [.announcement: display.title, .priority: NSAccessibilityPriorityLevel.medium.rawValue])
        }
    }

    /// Only explicit user entry points present the panel. Flow, setup and error
    /// updates change its contents without ordering a window or taking focus.
    func showForInteraction(near anchor: NSRect? = nil) {
        show(near: anchor)
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
        window?.makeFirstResponder(keyViews.first(where: { $0 === primary }) ?? keyViews.first)
    }

    func update(state: DictationState) {
        busy = state != .idle
        switch state {
        case .recording:
            showingText = false
            announcedCountdown = nil
            set(.recording, detail: "Sprich in deinem Tempo.")
        case .processing:
            set(.processing, detail: "Einen Moment.")
        case .delivering:
            set(.processing, detail: "Gleich fertig …")
        case .idle: render()
        }
    }

    func updateRecording(elapsed: Double, level: Float) {
        guard display == .recording else { return }
        let seconds = max(0, Int(elapsed))
        let remaining = max(0, Int(ceil(Config.maximumRecordingDuration - elapsed)))
        let signal = level < Config.silenceThresholdDb ? "Sehr leise." : "Ton kommt an."
        let countdown =
            remaining <= 10
            ? "Noch \(remaining) s bis zum automatischen Stopp."
            : "Stopp nach \(Int(Config.maximumRecordingDuration)) s."
        setStatus("\(seconds) s aufgenommen · \(countdown)\n\(signal)")
        render()
        let milestone = remaining <= 5 ? 5 : (remaining <= 10 ? 10 : nil)
        if let milestone, announcedCountdown != milestone, window?.isVisible == true {
            announcedCountdown = milestone
            NSAccessibility.post(
                element: detail, notification: .announcementRequested,
                userInfo: [
                    .announcement: "Noch \(remaining) Sekunden bis zum automatischen Stopp.",
                    .priority: NSAccessibilityPriorityLevel.medium.rawValue
                ])
        }
    }

    func update(outcome: DictationOutcome, transcript: String?) {
        showingText = false
        textView.string = transcript ?? ""
        switch outcome {
        case .textAvailable:
            showingText = true
            set(.manual, detail: "Nicht automatisch eingefügt. Du kannst den Text kopieren.")
        case .deliveryUnconfirmed:
            set(.unconfirmed, detail: Self.pasteDetail)
        case .failed:
            set(.failure, detail: currentDetail)
        case .cancelled:
            set(.ready, detail: currentDetail)
        }
    }

    func setStatus(_ value: String) {
        let panelText =
            value == "Bereit" && display == .ready
            ? "Klick in ein Textfeld und starte mit deinem Kürzel."
            : value
        currentDetail = panelText
        detail.stringValue = panelText
    }

    func setShortcut(_ value: String) { shortcut.stringValue = value }

    /// Presence is supplied by the app; this view never reads credentials or
    /// resumes a dictation after a setup action.
    func updateAPIKeySetup(needsSetup: Bool, message: String? = nil) {
        guard !busy else { return }
        if needsSetup {
            showingText = false
            set(
                .setup,
                detail: message
                    ?? "Richte deinen OpenAI-API-Schlüssel ein. Die Kosten rechnet OpenAI direkt mit dir ab.")
        } else if display == .setup {
            set(
                .ready,
                detail: message
                    ?? "Schlüssel gespeichert. Klick in ein Textfeld und starte dein erstes Diktat.")
        }
    }

    func updateFailure(_ message: String) {
        set(.failure, detail: message)
    }

    func clearText() {
        textView.string = ""
        showingText = false
        if display == .manual || display == .unconfirmed { set(.ready, detail: "Letzter Text gelöscht.") }
        render()
    }

    /// Shows the last transcript on request from the menu. The indicator is not
    /// told: the user looks at old text, nothing new happened.
    func presentLastText(_ text: String) {
        textView.string = text
        showingText = true
        set(.manual, detail: "Dein letzter Text. OpenDictate behält ihn, bis du die App beendest.", notify: false)
        showForInteraction()
    }

    /// Where a confirmed resend goes.
    enum RetryTarget {
        case onThisMac, openAI, server
        /// OpenAI for this one recording, after the own server did not take it.
        case openAIInstead
    }

    func confirmRetry(description: String, target: RetryTarget) {
        showingText = false
        retryTarget = target
        let destination: String =
            switch target {
            case .onThisMac: "Die Aufnahme wird lokal auf diesem Mac mit TinyASR DACH (31 MB) erkannt."
            case .openAI: "Die Aufnahme geht nochmal an OpenAI und kostet dort wieder."
            case .server: "Die Aufnahme geht nochmal an deinen eigenen Server."
            case .openAIInstead:
                "Diesmal geht die Aufnahme an OpenAI statt an deinen eigenen Server und kostet dort. "
                    + "Danach schreibt wieder dein Server."
            }
        set(.retry, detail: description + "\n" + destination + " Den Text bekommst du zum Kopieren.")
        showForInteraction()
    }

    /// Used by the isolated debug preview, never by production delivery logic.
    func preview(_ value: Display) {
        busy = value == .recording || value == .processing || value == .cancelling
        showingText = value == .manual
        textView.string = "Wir besprechen den Entwurf am Montag."
        window?.title = "OpenDictate – Vorschau"
        let previewDetail: String =
            switch value {
            case .ready: "Klick in ein Textfeld und drück dein Kürzel."
            case .setup: "Richte deinen OpenAI-API-Schlüssel ein. Die Kosten rechnet OpenAI direkt mit dir ab."
            case .recording: "Sprich in deinem Tempo. Dein Kürzel beendet das Diktat."
            case .processing: "Gleich fertig. Du kannst im Textfeld bleiben."
            case .confirmed: "Der Text ist eingefügt."
            case .manual: "Automatisches Einfügen war nicht möglich. Du kannst den Text kopieren."
            case .unconfirmed: Self.pasteDetail
            case .failure: "Beispiel: Keine Verbindung. Deine Aufnahme ist gesichert."
            case .retry: "Nochmal senden kostet bei OpenAI wieder."
            case .cancelling: "Einen Moment."
            }
        set(value, detail: previewDetail)
    }

    private func set(_ value: Display, detail text: String, notify: Bool = true) {
        let changed = display != value
        display = value
        currentDetail = text
        render()
        if notify { onDisplayChange?(value, text) }
        if changed, window?.isVisible == true {
            if !NSWorkspace.shared.accessibilityDisplayShouldReduceMotion {
                icon.alphaValue = 0.65
                NSAnimationContext.runAnimationGroup { context in
                    context.duration = 0.16
                    icon.animator().alphaValue = 1
                }
            }
            NSAccessibility.post(
                element: headline, notification: .announcementRequested,
                userInfo: [.announcement: value.title, .priority: NSAccessibilityPriorityLevel.medium.rawValue])
        }
    }

    private func build() {
        window?.contentView = content
        let stack = NSStackView()
        stack.orientation = .vertical
        stack.alignment = .centerX
        stack.spacing = 14
        stack.translatesAutoresizingMaskIntoConstraints = false
        content.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: content.leadingAnchor, constant: 22),
            stack.trailingAnchor.constraint(equalTo: content.trailingAnchor, constant: -22),
            stack.topAnchor.constraint(equalTo: content.topAnchor, constant: 20),
            stack.bottomAnchor.constraint(lessThanOrEqualTo: content.bottomAnchor, constant: -22)
        ])
        let header = NSStackView()
        header.orientation = .horizontal
        header.alignment = .centerY
        header.spacing = 8
        brand.font = BrandFonts.font(DesignFont.ui)
        brand.textColor = PanelColors.ink
        brand.setAccessibilityElement(false)
        header.addArrangedSubview(brand)
        header.addArrangedSubview(NSView())
        settings.target = self
        settings.action = #selector(openSettings)
        settings.prominent = false
        settings.setAccessibilityLabel("Einstellungen öffnen")
        header.addArrangedSubview(settings)
        settings.widthAnchor.constraint(equalToConstant: 144).isActive = true
        settings.heightAnchor.constraint(equalToConstant: 34).isActive = true
        stack.addArrangedSubview(header)
        header.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        stack.setCustomSpacing(27, after: header)
        let status = NSStackView()
        status.orientation = .horizontal
        status.alignment = .centerY
        status.spacing = 12
        iconSurface.translatesAutoresizingMaskIntoConstraints = false
        icon.translatesAutoresizingMaskIntoConstraints = false
        iconSurface.addSubview(icon)
        icon.setAccessibilityElement(false)
        iconSurface.setAccessibilityElement(false)
        NSLayoutConstraint.activate([
            iconSurface.widthAnchor.constraint(equalToConstant: 42),
            iconSurface.heightAnchor.constraint(equalToConstant: 42),
            icon.widthAnchor.constraint(equalToConstant: 20),
            icon.heightAnchor.constraint(equalToConstant: 20),
            icon.centerXAnchor.constraint(equalTo: iconSurface.centerXAnchor),
            icon.centerYAnchor.constraint(equalTo: iconSurface.centerYAnchor)
        ])
        status.addArrangedSubview(iconSurface)
        headline.font = BrandFonts.font(DesignFont.heading)
        headline.alignment = .left
        status.addArrangedSubview(headline)
        stack.addArrangedSubview(status)
        status.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        stack.setCustomSpacing(9, after: status)
        detail.font = BrandFonts.font(DesignFont.body)
        detail.textColor = PanelColors.secondary
        detail.alignment = .left
        shortcut.font = BrandFonts.font(DesignFont.label)
        shortcut.textColor = PanelColors.secondary
        shortcut.alignment = .center
        for field in [headline, detail] {
            field.setContentCompressionResistancePriority(.required, for: .vertical)
        }
        stack.addArrangedSubview(detail)
        detail.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        stack.setCustomSpacing(22, after: detail)
        textView.isEditable = false
        textView.isSelectable = true
        textView.isRichText = false
        textView.font = BrandFonts.font(DesignFont.body)
        let paragraph = BrandFonts.paragraph(DesignFont.body)
        textView.defaultParagraphStyle = paragraph
        textView.typingAttributes[.paragraphStyle] = paragraph
        textView.textColor = PanelColors.ink
        textView.backgroundColor = PanelColors.inset
        textView.textContainerInset = NSSize(width: 10, height: 10)
        textView.autoresizingMask = [.width]
        textView.textContainer?.widthTracksTextView = true
        textView.setAccessibilityLabel("Verfügbarer Text")
        textScroll.documentView = textView
        textScroll.hasVerticalScroller = true
        textScroll.autohidesScrollers = true
        textScroll.borderType = .noBorder
        textScroll.wantsLayer = true
        textScroll.layer?.cornerRadius = 10
        textScroll.layer?.masksToBounds = true
        stack.addArrangedSubview(textScroll)
        textScroll.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        textHeight = textScroll.heightAnchor.constraint(equalToConstant: 140)
        textHeight.isActive = true
        primary.target = self
        primary.action = #selector(primaryAction)
        primary.setAccessibilityIdentifier("dictation-primary")
        secondary.target = self
        secondary.action = #selector(secondaryAction)
        secondary.prominent = false
        for button in [primary, secondary] {
            stack.addArrangedSubview(button)
            button.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
            button.heightAnchor.constraint(equalToConstant: 44).isActive = true
        }
        stack.addArrangedSubview(shortcut)
        shortcut.widthAnchor.constraint(equalTo: stack.widthAnchor).isActive = true
        actions.target = self
        actions.action = #selector(openActions)
        actions.prominent = false
        actions.setAccessibilityIdentifier("dictation-actions")
        stack.addArrangedSubview(actions)
        actions.widthAnchor.constraint(equalToConstant: 164).isActive = true
        actions.heightAnchor.constraint(equalToConstant: 34).isActive = true
        for button in [primary, secondary, settings, actions] { button.font = BrandFonts.font(DesignFont.ui) }
        window?.initialFirstResponder = primary
    }

    private func render() {
        headline.stringValue = display.title
        headline.textColor = PanelColors.ink
        detail.stringValue = currentDetail
        icon.image = NSImage(systemSymbolName: display.symbol, accessibilityDescription: nil)
        icon.contentTintColor = display.color
        iconSurface.accent = display.color
        settings.isEnabled = !busy
        primary.isHidden = display == .processing || display == .cancelling
        primary.isEnabled = !busy || display == .recording
        secondary.isHidden = ![.recording, .processing, .retry, .manual, .unconfirmed, .failure].contains(display)
        secondary.isEnabled = display != .cancelling && (!busy || display == .recording || display == .processing)
        textScroll.isHidden = !showingText
        switch display {
        case .ready, .confirmed: primary.title = "Diktat starten"
        case .setup: primary.title = "API-Schlüssel einrichten"
        case .recording: primary.title = "Diktat beenden"
        case .manual: primary.title = "Text kopieren"
        case .unconfirmed: primary.title = showingText ? "Text kopieren" : "Text ansehen"
        case .failure: primary.title = "Gesicherte Aufnahmen"
        case .retry: primary.title = retryTarget == .openAIInstead ? "Mit OpenAI senden" : "Nochmal senden"
        case .processing, .cancelling: break
        }
        secondary.title = display == .retry ? "Zurück" : busy ? "Abbrechen" : "Neues Diktat"
        // Keep our small custom control set keyboard reachable independently of
        // the system's optional Tab navigation to all standard controls.
        keyViews = []
        if settings.isEnabled { keyViews.append(settings) }
        if showingText { keyViews.append(textView) }
        if !primary.isHidden && primary.isEnabled { keyViews.append(primary) }
        if !secondary.isHidden && secondary.isEnabled { keyViews.append(secondary) }
        keyViews.append(actions)
        for (index, view) in keyViews.enumerated() {
            view.nextKeyView = keyViews[(index + 1) % keyViews.count]
        }
        if window?.isKeyWindow == true, !keyViews.contains(where: { $0 === window?.firstResponder }) {
            window?.makeFirstResponder(keyViews.first(where: { $0 === primary }) ?? keyViews.first)
        }
        content.layoutSubtreeIfNeeded()
        if let window {
            let desired = max(300, content.subviews.first?.fittingSize.height ?? 300) + 16
            let available = (window.screen ?? NSScreen.main)?.visibleFrame.height ?? 800
            let height = min(available - 40, desired + (window.frame.height - window.contentLayoutRect.height))
            if abs(window.frame.height - height) > 1 {
                var frame = window.frame
                frame.origin.y += frame.height - height
                frame.size.height = height
                window.setFrame(frame, display: true, animate: false)
            }
        }
    }

    @objc private func openSettings() { onSettings?() }
    @objc private func openActions() { onActions?(actions) }

    private func moveKeyboardFocus(reverse: Bool) -> Bool {
        guard !keyViews.isEmpty, let window else { return false }
        let current = keyViews.firstIndex { $0 === window.firstResponder }
        let next =
            current.map { ($0 + (reverse ? keyViews.count - 1 : 1)) % keyViews.count }
            ?? (reverse ? keyViews.count - 1 : 0)
        return window.makeFirstResponder(keyViews[next])
    }
    @objc private func primaryAction() {
        switch display {
        case .ready, .confirmed, .recording: onRecord?()
        case .setup: onSetup?()
        case .manual: onCopy?()
        case .unconfirmed:
            if showingText {
                onCopy?()
            } else {
                showingText = true
                currentDetail = Self.unverifiedPasteDetail
                render()
                window?.makeFirstResponder(textView)
            }
        case .failure: onRecovery?()
        case .retry: onRetry?()
        case .processing, .cancelling: break
        }
    }

    @objc private func secondaryAction() {
        if busy {
            set(.cancelling, detail: "Einen Moment.")
            onCancel?()
        } else if display == .retry {
            onRecovery?()
        } else {
            showingText = false
            set(.ready, detail: "Starte ein Diktat hier oder mit deinem Kürzel.")
        }
    }
}

extension DictationDisplay {
    var symbol: String {
        switch self {
        case .ready, .recording: "mic"
        case .setup: "key"
        case .processing, .cancelling: "text.alignleft"
        case .confirmed: "checkmark"
        case .manual: "doc.text"
        case .unconfirmed: "arrow.right.doc.on.clipboard"
        case .failure: "exclamationmark.triangle"
        case .retry: "arrow.clockwise"
        }
    }

    /// `rec` for recording and errors, `signal` for progress and results.
    @MainActor var color: NSColor {
        switch self {
        case .recording, .failure: PanelColors.design(.rec)
        case .processing, .manual, .confirmed, .unconfirmed: PanelColors.design(.signal)
        default: PanelColors.ink
        }
    }
}

private final class DictationUtilityPanel: NSPanel {
    var navigateFocus: ((Bool) -> Bool)?
    override var canBecomeKey: Bool { true }
    override var canBecomeMain: Bool { false }
    override func sendEvent(_ event: NSEvent) {
        if event.type == .keyDown, event.keyCode == 48,
            event.modifierFlags.intersection([.command, .control, .option]).isEmpty,
            navigateFocus?(event.modifierFlags.contains(.shift)) == true
        {
            return
        }
        super.sendEvent(event)
    }
}

/// The design system's colours for this window: Nacht on a dark appearance,
/// Papier on a light one, resolved again whenever the appearance changes.
@MainActor
enum PanelColors {
    static func design(_ color: DesignColor) -> NSColor {
        NSColor(name: nil) { NSColor(design: color, theme: DesignTheme.matching($0)) }
    }
    static var background: NSColor { design(.bg) }
    static var inset: NSColor { design(.surfaceSunken) }
    static var ink: NSColor { design(.ink) }
    static var secondary: NSColor { design(.inkMuted) }
}

@MainActor
private final class PanelSurface: NSView {
    private let raised: Bool
    var accent: NSColor = PanelColors.ink {
        didSet { needsDisplay = true }
    }
    init(raised: Bool = false) {
        self.raised = raised
        super.init(frame: .zero)
    }
    required init?(coder: NSCoder) { nil }
    override func draw(_ dirtyRect: NSRect) {
        if raised {
            let shape = NSBezierPath(roundedRect: bounds.insetBy(dx: 1, dy: 1), xRadius: 11, yRadius: 11)
            accent.withAlphaComponent(0.09).setFill()
            shape.fill()
            accent.withAlphaComponent(0.22).setStroke()
            shape.stroke()
        } else {
            PanelColors.background.setFill()
            bounds.fill()
        }
    }
    override func viewDidChangeEffectiveAppearance() {
        super.viewDidChangeEffectiveAppearance()
        needsDisplay = true
    }
}

/// Native NSButton semantics, keyboard handling and focus ring; custom paint only.
@MainActor
private final class TactileButton: NSButton {
    var prominent = true
    override var acceptsFirstResponder: Bool { isEnabled && !isHidden }
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { isEnabled }
    override var focusRingMaskBounds: NSRect { bounds.insetBy(dx: 3, dy: 3) }
    override func drawFocusRingMask() {
        NSBezierPath(roundedRect: focusRingMaskBounds, xRadius: 10, yRadius: 10).fill()
    }
    override func draw(_ dirtyRect: NSRect) {
        let pressed = cell?.isHighlighted == true
        let rect = bounds.insetBy(dx: 3, dy: 3)
        let shape = NSBezierPath(roundedRect: rect, xRadius: 10, yRadius: 10)
        // Design system: the main button is `signal`, a second button is
        // `line` inside an `edge` border that reaches 3:1 to its surroundings.
        if !isEnabled {
            PanelColors.inset.setFill()
            shape.fill()
        } else if prominent {
            PanelColors.design(.signal).setFill()
            shape.fill()
        } else {
            PanelColors.design(.line).setFill()
            shape.fill()
            let increaseContrast = NSWorkspace.shared.accessibilityDisplayShouldIncreaseContrast
            (increaseContrast ? PanelColors.ink : PanelColors.design(.edge)).setStroke()
            shape.stroke()
        }
        if pressed {
            PanelColors.ink.withAlphaComponent(prominent ? 0.16 : 0.07).setFill()
            shape.fill()
        }
        let paragraph = NSMutableParagraphStyle()
        paragraph.alignment = .center
        let attributes: [NSAttributedString.Key: Any] = [
            .font: font ?? BrandFonts.font(DesignFont.ui),
            .foregroundColor: isEnabled
                ? (prominent ? PanelColors.design(.onSignal) : PanelColors.ink)
                : PanelColors.secondary, .paragraphStyle: paragraph
        ]
        let size = (title as NSString).size(withAttributes: attributes)
        (title as NSString).draw(
            in: NSRect(x: rect.minX + 8, y: rect.midY - size.height / 2, width: rect.width - 16, height: size.height),
            withAttributes: attributes)
    }
    override func viewDidChangeEffectiveAppearance() {
        super.viewDidChangeEffectiveAppearance()
        needsDisplay = true
    }
}

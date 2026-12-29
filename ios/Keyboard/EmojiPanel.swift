import CoreText
import UIKit

/// The media page of the iOS keyboard (`[ 😀 | ✨ Sticker | GIF ]` + `🔍 Suchen …`):
/// - Keeps `collection.accessibilityIdentifier = "openDictate.emoji"` and the category `bar`
///   directly above the bottom key row so all keyboard geometry and UI tests stay intact.
/// - Powers 21,800+ German/DACH/English CLDR emoji search terms & long-press skin-tone variants.
/// - Renders 20 local DACH 512×512 transparent die-cut stickers + 2-Emoji Mixer + custom App-Group
///   photo/GIF stickers and copies them via `UIPasteboard.general` for 1-tap paste in WhatsApp/iMessage.
/// - Provides strictly opt-in zero-log GIF search via `gifs.opendictate.app`.
@MainActor
final class EmojiPanel: UIView, UICollectionViewDataSource, UICollectionViewDelegate {
    enum Mode: Int {
        case emoji = 0
        case sticker = 1
        case gif = 2
    }

    private enum StickerEntry {
        case custom(URL)
        case mix(String, String)
        case builtin(StickerSpec)
    }

    var onPick: ((String) -> Void)?
    var onStatusNote: ((String) -> Void)?
    var onRequestSearch: (() -> Void)?
    var hasFullAccess: Bool = false

    private(set) var mode: Mode = .emoji
    private(set) var searchQuery: String = ""

    private let bridge = KeyboardBridge()
    private let gifClient = ZeroLogGifProxyClient()
    private var emojiSections: [[String]] = []
    private var stickerEntries: [StickerEntry] = []
    private var gifItems: [ZeroLogGifProxyClient.GifItem] = []
    private var gifMessage: (title: String, button: String?, action: (() -> Void)?)?

    private let headerBar = UIStackView()
    private let modeEmojiBtn = UIButton(type: .system)
    private let modeStickerBtn = UIButton(type: .system)
    private let modeGifBtn = UIButton(type: .system)
    private let searchBtn = UIButton(type: .system)
    private let clearSearchBtn = UIButton(type: .system)

    private let collection: UICollectionView
    private let bar = UIStackView()
    private let moodScroll = UIScrollView()
    private var skinToneOverlay: UIView?
    private let imageCache = NSCache<NSString, UIImage>()
    private var gifTask: Task<Void, Never>?

    static let titles = ["🕘", "😀", "🐻", "🍔", "⚽️", "🚗", "💡", "❤️", "🏳️"]
    private static let quickMoods: [(String, String)] = [
        ("Alle", ""),
        ("🍻 Feierabend", "feierabend"),
        ("☕️ Kaffee", "kaffee"),
        ("🙏 Danke", "danke"),
        ("👍 Passt", "passt"),
        ("😂 Lachen", "lachen"),
        ("🥳 Party", "party")
    ]

    private var rows = 3
    private var rowsChanged: ((Int) -> Void)?

    init(initialMode: Mode = .emoji, initialQuery: String = "", hasFullAccess: Bool = false) {
        self.mode = initialMode
        self.searchQuery = initialQuery
        self.hasFullAccess = hasFullAccess

        let configuration = UICollectionViewCompositionalLayoutConfiguration()
        configuration.scrollDirection = .horizontal
        var rowCount = 3
        var currentMode = initialMode
        var gifBanner = true
        let layout = UICollectionViewCompositionalLayout(
            sectionProvider: { _, environment in
                let h = max(84, environment.container.effectiveContentSize.height)
                let w = max(220, environment.container.effectiveContentSize.width)
                switch currentMode {
                case .emoji:
                    return EmojiPanel.emojiSection(rows: rowCount, height: h)
                case .sticker:
                    return EmojiPanel.mediaCardSection(rows: 2, height: h, widthRatio: 1.0)
                case .gif:
                    if gifBanner {
                        return EmojiPanel.bannerSection(width: w, height: h)
                    }
                    return EmojiPanel.mediaCardSection(rows: 2, height: h, widthRatio: 1.32)
                }
            },
            configuration: configuration
        )
        collection = UICollectionView(frame: .zero, collectionViewLayout: layout)
        super.init(frame: .zero)
        imageCache.totalCostLimit = 8 * 1024 * 1024  // Bounded < 8 MB for Keyboard Extension Jetsam safety!

        rowsChanged = { newRows in
            rowCount = newRows
            currentMode = self.mode
            gifBanner = (self.gifMessage != nil)
        }

        setupHeaderBar()
        setupCollection()
        setupBottomCategoryAndMoodBars()

        let bottomContainer = UIView()
        bottomContainer.translatesAutoresizingMaskIntoConstraints = false
        bar.translatesAutoresizingMaskIntoConstraints = false
        moodScroll.translatesAutoresizingMaskIntoConstraints = false
        bottomContainer.addSubview(bar)
        bottomContainer.addSubview(moodScroll)

        let stack = UIStackView(arrangedSubviews: [headerBar, collection, bottomContainer])
        stack.axis = .vertical
        stack.spacing = 2
        stack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(stack)

        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: leadingAnchor),
            stack.trailingAnchor.constraint(equalTo: trailingAnchor),
            stack.topAnchor.constraint(equalTo: topAnchor),
            stack.bottomAnchor.constraint(equalTo: bottomAnchor),
            headerBar.heightAnchor.constraint(equalToConstant: 26),
            bottomContainer.heightAnchor.constraint(equalToConstant: 28),
            bar.leadingAnchor.constraint(equalTo: bottomContainer.leadingAnchor),
            bar.trailingAnchor.constraint(equalTo: bottomContainer.trailingAnchor),
            bar.topAnchor.constraint(equalTo: bottomContainer.topAnchor),
            bar.bottomAnchor.constraint(equalTo: bottomContainer.bottomAnchor),
            moodScroll.leadingAnchor.constraint(equalTo: bottomContainer.leadingAnchor, constant: 4),
            moodScroll.trailingAnchor.constraint(equalTo: bottomContainer.trailingAnchor, constant: -4),
            moodScroll.topAnchor.constraint(equalTo: bottomContainer.topAnchor),
            moodScroll.bottomAnchor.constraint(equalTo: bottomContainer.bottomAnchor)
        ])

        reloadDataForActiveMode()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    deinit {
        gifTask?.cancel()
    }

    func applySearchQuery(_ query: String) {
        searchQuery = query
        reloadDataForActiveMode()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let fitting = max(3, Int(collection.bounds.height / 40))
        if fitting != rows, collection.bounds.height > 0 {
            rows = fitting
            rowsChanged?(fitting)
            collection.collectionViewLayout.invalidateLayout()
        }
    }

    private func setupHeaderBar() {
        headerBar.axis = .horizontal
        headerBar.spacing = 4
        headerBar.alignment = .fill
        headerBar.isLayoutMarginsRelativeArrangement = true
        headerBar.layoutMargins = UIEdgeInsets(top: 0, left: 4, bottom: 0, right: 4)

        configureTabButton(modeEmojiBtn, title: "😀", id: "openDictate.media.emoji") { [weak self] in
            self?.switchMode(.emoji)
        }
        configureTabButton(modeStickerBtn, title: "✨ Sticker", id: "openDictate.media.sticker") { [weak self] in
            self?.switchMode(.sticker)
        }
        configureTabButton(modeGifBtn, title: "GIF", id: "openDictate.media.gif") { [weak self] in
            self?.switchMode(.gif)
        }

        searchBtn.accessibilityIdentifier = "openDictate.media.search"
        searchBtn.titleLabel?.font = .systemFont(ofSize: 12, weight: .medium)
        searchBtn.contentHorizontalAlignment = .leading
        searchBtn.contentEdgeInsets = UIEdgeInsets(top: 0, left: 8, bottom: 0, right: 8)
        searchBtn.layer.cornerRadius = 6
        searchBtn.setContentHuggingPriority(.defaultLow, for: .horizontal)
        searchBtn.addAction(UIAction { [weak self] _ in self?.onRequestSearch?() }, for: .touchUpInside)

        clearSearchBtn.setTitle("✕", for: .normal)
        clearSearchBtn.titleLabel?.font = .systemFont(ofSize: 13, weight: .semibold)
        clearSearchBtn.tintColor = .label
        clearSearchBtn.widthAnchor.constraint(equalToConstant: 26).isActive = true
        clearSearchBtn.addAction(
            UIAction { [weak self] _ in
                self?.applySearchQuery("")
            }, for: .touchUpInside)

        headerBar.addArrangedSubview(modeEmojiBtn)
        headerBar.addArrangedSubview(modeStickerBtn)
        headerBar.addArrangedSubview(modeGifBtn)
        headerBar.addArrangedSubview(searchBtn)
        headerBar.addArrangedSubview(clearSearchBtn)
    }

    private func configureTabButton(_ btn: UIButton, title: String, id: String, action: @escaping () -> Void) {
        btn.setTitle(title, for: .normal)
        btn.accessibilityIdentifier = id
        btn.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        btn.contentEdgeInsets = UIEdgeInsets(top: 0, left: 7, bottom: 0, right: 7)
        btn.layer.cornerRadius = 6
        btn.setContentHuggingPriority(.required, for: .horizontal)
        btn.setContentCompressionResistancePriority(.required, for: .horizontal)
        btn.addAction(UIAction { _ in action() }, for: .touchUpInside)
    }

    private func setupCollection() {
        collection.backgroundColor = .clear
        collection.showsHorizontalScrollIndicator = false
        collection.register(EmojiCell.self, forCellWithReuseIdentifier: EmojiCell.id)
        collection.register(MediaImageCell.self, forCellWithReuseIdentifier: MediaImageCell.id)
        collection.register(MediaBannerCell.self, forCellWithReuseIdentifier: MediaBannerCell.id)
        collection.dataSource = self
        collection.delegate = self
        collection.accessibilityIdentifier = "openDictate.emoji"

        let longPress = UILongPressGestureRecognizer(target: self, action: #selector(handleLongPress(_:)))
        longPress.minimumPressDuration = 0.38
        collection.addGestureRecognizer(longPress)
    }

    private func setupBottomCategoryAndMoodBars() {
        bar.distribution = .fillEqually
        for (index, title) in Self.titles.enumerated() {
            var configuration = UIButton.Configuration.plain()
            configuration.title = title
            configuration.background.cornerRadius = 6
            configuration.contentInsets = .zero
            let button = UIButton(configuration: configuration)
            button.addAction(UIAction { [weak self] _ in self?.jump(to: index) }, for: .touchUpInside)
            bar.addArrangedSubview(button)
        }

        moodScroll.showsHorizontalScrollIndicator = false
        let moodStack = UIStackView()
        moodStack.axis = .horizontal
        moodStack.spacing = 5
        moodStack.alignment = .center
        moodStack.translatesAutoresizingMaskIntoConstraints = false
        for (label, query) in Self.quickMoods {
            let chip = UIButton(type: .system)
            chip.setTitle(label, for: .normal)
            chip.titleLabel?.font = .systemFont(ofSize: 11.5, weight: .medium)
            chip.tintColor = .label
            chip.backgroundColor = .systemGray5
            chip.layer.cornerRadius = 10
            chip.contentEdgeInsets = UIEdgeInsets(top: 3, left: 8, bottom: 3, right: 8)
            chip.addAction(
                UIAction { [weak self] _ in
                    self?.applySearchQuery(query)
                }, for: .touchUpInside)
            moodStack.addArrangedSubview(chip)
        }
        moodScroll.addSubview(moodStack)
        NSLayoutConstraint.activate([
            moodStack.leadingAnchor.constraint(equalTo: moodScroll.contentLayoutGuide.leadingAnchor),
            moodStack.trailingAnchor.constraint(equalTo: moodScroll.contentLayoutGuide.trailingAnchor),
            moodStack.topAnchor.constraint(equalTo: moodScroll.frameLayoutGuide.topAnchor),
            moodStack.bottomAnchor.constraint(equalTo: moodScroll.frameLayoutGuide.bottomAnchor),
            moodStack.heightAnchor.constraint(equalTo: moodScroll.frameLayoutGuide.heightAnchor)
        ])
    }

    private func switchMode(_ newMode: Mode) {
        guard mode != newMode else { return }
        dismissSkinToneOverlay()
        mode = newMode
        rowsChanged?(rows)
        collection.collectionViewLayout.invalidateLayout()
        reloadDataForActiveMode()
    }

    private func updateHeaderVisuals() {
        let signalBg = UIColor(red: 0.18, green: 0.42, blue: 0.05, alpha: 1.0)
        for (btn, target) in [(modeEmojiBtn, Mode.emoji), (modeStickerBtn, Mode.sticker), (modeGifBtn, Mode.gif)] {
            let active = (mode == target)
            btn.backgroundColor = active ? signalBg : .systemGray5
            btn.setTitleColor(active ? .white : .label, for: .normal)
        }

        let trimmed = searchQuery.trimmingCharacters(in: .whitespaces)
        if trimmed.isEmpty {
            let placeholder: String =
                switch mode {
                case .emoji: "🔍 Suchen (z. B. prost, brezel)"
                case .sticker: "🔍 Sticker suchen …"
                case .gif: "🔍 GIF suchen …"
                }
            searchBtn.setTitle(placeholder, for: .normal)
            searchBtn.setTitleColor(.secondaryLabel, for: .normal)
            clearSearchBtn.isHidden = true
        } else {
            searchBtn.setTitle("🔍 \(trimmed)", for: .normal)
            searchBtn.setTitleColor(.label, for: .normal)
            clearSearchBtn.isHidden = false
        }
        searchBtn.backgroundColor = .systemGray5
        bar.isHidden = (mode != .emoji)
        moodScroll.isHidden = (mode == .emoji)
    }

    private func reloadDataForActiveMode() {
        dismissSkinToneOverlay()
        updateHeaderVisuals()
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)

        switch mode {
        case .emoji:
            let sticky = EmojiStickyVariants.load()
            if q.isEmpty {
                let recents = EmojiRecents.load()
                let mappedCategories = EmojiCatalog.categories.map { group in
                    group.map { base in sticky[base] ?? base }
                }
                emojiSections = [recents] + mappedCategories
            } else {
                let hits = EmojiCatalog.search(q, limit: 60).map { base in sticky[base] ?? base }
                emojiSections = [hits]
            }
            collection.reloadData()
            let initialSec = (q.isEmpty && emojiSections.first?.isEmpty == true) ? 1 : 0
            markCategory(initialSec)
            if emojiSections.indices.contains(initialSec), !emojiSections[initialSec].isEmpty {
                collection.scrollToItem(at: IndexPath(item: 0, section: initialSec), at: .left, animated: false)
            }

        case .sticker:
            var list: [StickerEntry] = []
            if q.isEmpty {
                for url in (hasFullAccess ? bridge.listCustomStickerFiles() : []) {
                    list.append(.custom(url))
                }
                let seeds = Array((EmojiRecents.load() + StickerCatalogSpec.defaultMixSeeds).uniqued().prefix(5))
                if seeds.count >= 2 {
                    for i in 0..<(min(4, seeds.count - 1)) {
                        list.append(.mix(seeds[i], seeds[i + 1]))
                    }
                }
            }
            for spec in StickerCatalogSpec.filterBuiltins(query: q) {
                list.append(.builtin(spec))
            }
            stickerEntries = list
            collection.reloadData()

        case .gif:
            gifTask?.cancel()
            gifItems = []
            if !hasFullAccess {
                gifMessage = (
                    "Für GIFs in den iOS-Einstellungen „Vollen Zugriff“ erlauben (Tippen geht auch ohne).",
                    nil,
                    nil
                )
                rowsChanged?(rows)
                collection.collectionViewLayout.invalidateLayout()
                collection.reloadData()
                return
            }
            if !bridge.onlineGifSearchEnabled {
                gifMessage = (
                    "Online-GIF-Suche ist aus (0 Bytes ins Netz). Auf Wunsch über unseren 0-Log-Proxy (gifs.opendictate.app) ohne IP-Weitergabe einschalten:",
                    "0-Log-GIF-Suche einschalten",
                    { [weak self] in
                        self?.bridge.onlineGifSearchEnabled = true
                        self?.reloadDataForActiveMode()
                    }
                )
                rowsChanged?(rows)
                collection.collectionViewLayout.invalidateLayout()
                collection.reloadData()
                return
            }
            gifMessage = ("Lade GIFs über 0-Log-Proxy …", nil, nil)
            rowsChanged?(rows)
            collection.collectionViewLayout.invalidateLayout()
            collection.reloadData()
            gifTask = Task { [weak self] in
                guard let self else { return }
                let resp = await gifClient.query(q, limit: 16)
                guard !Task.isCancelled else { return }
                switch resp {
                case .success(let items, _):
                    self.gifItems = items
                    self.gifMessage = items.isEmpty ? ("Keine GIFs für „\(q)“ gefunden.", nil, nil) : nil
                case .proxyNotConfiguredYet:
                    self.gifMessage = (
                        "gifs.opendictate.app wartet noch auf den KLIPY-Schlüssel — alle DACH-Sticker unter „✨ Sticker“ funktionieren sofort offline.",
                        "Zu ✨ Sticker wechseln",
                        { [weak self] in self?.switchMode(.sticker) }
                    )
                case .networkError(let err):
                    self.gifMessage = (err, "Nochmal versuchen", { [weak self] in self?.reloadDataForActiveMode() })
                }
                self.rowsChanged?(self.rows)
                self.collection.collectionViewLayout.invalidateLayout()
                self.collection.reloadData()
            }
        }
    }

    // MARK: Layout Sections

    private static func emojiSection(rows: Int, height: CGFloat) -> NSCollectionLayoutSection {
        let side = max(32, floor(height / CGFloat(rows)))
        let item = NSCollectionLayoutItem(
            layoutSize: .init(widthDimension: .absolute(side), heightDimension: .absolute(side)))
        let group = NSCollectionLayoutGroup.vertical(
            layoutSize: .init(widthDimension: .absolute(side), heightDimension: .absolute(side * CGFloat(rows))),
            repeatingSubitem: item, count: rows)
        let section = NSCollectionLayoutSection(group: group)
        section.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 4, bottom: 0, trailing: 8)
        return section
    }

    private static func mediaCardSection(rows: Int, height: CGFloat, widthRatio: CGFloat) -> NSCollectionLayoutSection {
        let cellH = max(42, floor((height - 6) / CGFloat(rows)))
        let cellW = floor(cellH * widthRatio)
        let item = NSCollectionLayoutItem(
            layoutSize: .init(widthDimension: .absolute(cellW), heightDimension: .absolute(cellH)))
        item.contentInsets = NSDirectionalEdgeInsets(top: 2, leading: 3, bottom: 2, trailing: 3)
        let group = NSCollectionLayoutGroup.vertical(
            layoutSize: .init(widthDimension: .absolute(cellW), heightDimension: .absolute(cellH * CGFloat(rows))),
            repeatingSubitem: item, count: rows)
        let section = NSCollectionLayoutSection(group: group)
        section.contentInsets = NSDirectionalEdgeInsets(top: 0, leading: 4, bottom: 0, trailing: 8)
        return section
    }

    private static func bannerSection(width: CGFloat, height: CGFloat) -> NSCollectionLayoutSection {
        let cardW = max(180, width - 12)
        let cardH = max(72, height - 4)
        let item = NSCollectionLayoutItem(
            layoutSize: .init(widthDimension: .absolute(cardW), heightDimension: .absolute(cardH)))
        let group = NSCollectionLayoutGroup.horizontal(
            layoutSize: .init(widthDimension: .absolute(cardW), heightDimension: .absolute(cardH)),
            subitems: [item])
        let section = NSCollectionLayoutSection(group: group)
        section.contentInsets = NSDirectionalEdgeInsets(top: 2, leading: 6, bottom: 2, trailing: 6)
        return section
    }

    func scrollViewDidScroll(_ scrollView: UIScrollView) {
        guard mode == .emoji, searchQuery.isEmpty else { return }
        let probe = CGPoint(x: scrollView.contentOffset.x + 12, y: scrollView.bounds.height / 2)
        if let path = collection.indexPathForItem(at: probe) { markCategory(path.section) }
    }

    private func markCategory(_ section: Int) {
        for (index, view) in bar.arrangedSubviews.enumerated() {
            guard let button = view as? UIButton else { continue }
            button.configuration?.background.backgroundColor = index == section ? .systemGray4 : .clear
            button.isSelected = index == section
        }
    }

    private func jump(to section: Int) {
        if !searchQuery.isEmpty {
            searchQuery = ""
            reloadDataForActiveMode()
        }
        guard section < emojiSections.count, !emojiSections[section].isEmpty else { return }
        collection.scrollToItem(at: IndexPath(item: 0, section: section), at: .left, animated: false)
        markCategory(section)
    }

    // MARK: UICollectionViewDataSource & Delegate

    func numberOfSections(in collectionView: UICollectionView) -> Int {
        switch mode {
        case .emoji: return emojiSections.count
        case .sticker, .gif: return 1
        }
    }

    func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int {
        switch mode {
        case .emoji:
            return emojiSections[section].count
        case .sticker:
            return stickerEntries.count
        case .gif:
            return gifMessage != nil ? 1 : gifItems.count
        }
    }

    func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell
    {
        switch mode {
        case .emoji:
            let cell =
                collectionView.dequeueReusableCell(withReuseIdentifier: EmojiCell.id, for: indexPath) as! EmojiCell
            let emoji = emojiSections[indexPath.section][indexPath.item]
            cell.label.text = emoji
            cell.accessibilityLabel = EmojiCatalog.label(for: emoji)
            return cell

        case .sticker:
            let cell =
                collectionView.dequeueReusableCell(withReuseIdentifier: MediaImageCell.id, for: indexPath)
                as! MediaImageCell
            let entry = stickerEntries[indexPath.item]
            let key: String
            switch entry {
            case .custom(let url):
                key = "cust:\(url.lastPathComponent)"
                cell.accessibilityLabel = "Eigener Sticker"
            case .mix(let a, let b):
                key = "mix:\(a)+\(b)"
                cell.accessibilityLabel = "Emoji-Mix \(a) \(b)"
            case .builtin(let spec):
                key = "builtin:\(spec.id)"
                cell.accessibilityLabel = "\(spec.emoji) \(spec.badgeText)"
            }
            cell.representedKey = key
            if let cached = imageCache.object(forKey: key as NSString) {
                cell.imageView.image = cached
            } else {
                cell.imageView.image = Self.renderStickerImage(entry, sizePx: 192)
                if let img = cell.imageView.image {
                    imageCache.setObject(img, forKey: key as NSString, cost: 192 * 192 * 4)
                }
            }
            return cell

        case .gif:
            if let msg = gifMessage {
                let cell =
                    collectionView.dequeueReusableCell(withReuseIdentifier: MediaBannerCell.id, for: indexPath)
                    as! MediaBannerCell
                cell.configure(text: msg.title, buttonTitle: msg.button, onTap: msg.action)
                return cell
            }
            let cell =
                collectionView.dequeueReusableCell(withReuseIdentifier: MediaImageCell.id, for: indexPath)
                as! MediaImageCell
            let item = gifItems[indexPath.item]
            let key = "gif:\(item.id)"
            cell.representedKey = key
            cell.accessibilityLabel = item.title
            if let cached = imageCache.object(forKey: key as NSString) {
                cell.imageView.image = cached
            } else {
                cell.imageView.image = nil
                Task { [weak self, weak cell] in
                    guard let self, let data = await self.gifClient.fetchProxiedBytes(item.previewURL),
                        let img = UIImage(data: data)
                    else { return }
                    self.imageCache.setObject(img, forKey: key as NSString, cost: data.count)
                    if cell?.representedKey == key {
                        cell?.imageView.image = img
                    }
                }
            }
            return cell
        }
    }

    func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        switch mode {
        case .emoji:
            let emoji = emojiSections[indexPath.section][indexPath.item]
            EmojiRecents.add(emoji)
            onPick?(emoji)

        case .sticker:
            let entry = stickerEntries[indexPath.item]
            guard hasFullAccess else {
                let fallback: String =
                    switch entry {
                    case .builtin(let s): s.emoji
                    case .mix(let a, let b): "\(a)\(b)"
                    case .custom: "🖼️"
                    }
                onPick?(fallback)
                onStatusNote?("Für Bild-Sticker „Vollen Zugriff“ erlauben — Emoji eingefügt")
                return
            }
            switch entry {
            case .custom(let url):
                if let data = try? Data(contentsOf: url) {
                    let uti = url.pathExtension.lowercased() == "gif" ? "com.compuserve.gif" : "public.png"
                    UIPasteboard.general.setData(data, forPasteboardType: uti)
                    onStatusNote?("✓ Sticker kopiert — im Textfeld „Einsetzen“ tippen")
                }
            case .mix, .builtin:
                if let full = Self.renderStickerImage(entry, sizePx: 512), let png = full.pngData() {
                    UIPasteboard.general.setData(png, forPasteboardType: "public.png")
                    onStatusNote?("✓ Sticker kopiert — im Textfeld „Einsetzen“ tippen")
                }
            }

        case .gif:
            guard gifMessage == nil, gifItems.indices.contains(indexPath.item), hasFullAccess else { return }
            let item = gifItems[indexPath.item]
            onStatusNote?("Lade GIF …")
            Task { [weak self] in
                guard let self, let data = await self.gifClient.fetchProxiedBytes(item.gifURL) else {
                    self?.onStatusNote?("GIF konnte nicht geladen werden")
                    return
                }
                UIPasteboard.general.setData(data, forPasteboardType: "com.compuserve.gif")
                self.onStatusNote?("✓ GIF kopiert — im Textfeld „Einsetzen“ tippen")
            }
        }
    }

    // MARK: Long-Press Skin-Tone Selector

    @objc private func handleLongPress(_ recognizer: UILongPressGestureRecognizer) {
        guard recognizer.state == .began, mode == .emoji else { return }
        let pt = recognizer.location(in: collection)
        guard let indexPath = collection.indexPathForItem(at: pt),
            let cell = collection.cellForItem(at: indexPath)
        else { return }
        let current = emojiSections[indexPath.section][indexPath.item]
        let base = EmojiCatalog.base(for: current)
        let variants = EmojiCatalog.variants(for: base)
        guard !variants.isEmpty else { return }
        showSkinToneOverlay(over: cell, base: base, variants: variants)
    }

    private func showSkinToneOverlay(over cell: UICollectionViewCell, base: String, variants: [String]) {
        dismissSkinToneOverlay()
        let overlay = UIControl(frame: bounds)
        overlay.backgroundColor = .clear
        overlay.addAction(UIAction { [weak self] _ in self?.dismissSkinToneOverlay() }, for: .touchDown)

        let pill = UIStackView()
        pill.axis = .horizontal
        pill.spacing = 2
        pill.backgroundColor = .secondarySystemBackground
        pill.layer.cornerRadius = 10
        pill.layer.borderWidth = 1.5
        pill.layer.borderColor = UIColor(red: 0.18, green: 0.42, blue: 0.05, alpha: 1.0).cgColor
        pill.isLayoutMarginsRelativeArrangement = true
        pill.layoutMargins = UIEdgeInsets(top: 4, left: 6, bottom: 4, right: 6)

        for choice in ([base] + variants) {
            let b = UIButton(type: .system)
            b.setTitle(choice, for: .normal)
            b.titleLabel?.font = .systemFont(ofSize: 24)
            b.widthAnchor.constraint(equalToConstant: 36).isActive = true
            b.heightAnchor.constraint(equalToConstant: 36).isActive = true
            b.addAction(
                UIAction { [weak self] _ in
                    EmojiStickyVariants.save(base: base, chosen: choice)
                    EmojiRecents.add(choice)
                    self?.onPick?(choice)
                    self?.dismissSkinToneOverlay()
                    self?.reloadDataForActiveMode()
                }, for: .touchUpInside)
            pill.addArrangedSubview(b)
        }

        overlay.addSubview(pill)
        addSubview(overlay)
        skinToneOverlay = overlay

        let cellRect = cell.convert(cell.bounds, to: self)
        let pillW = CGFloat((1 + variants.count) * 38 + 12)
        let pillH: CGFloat = 44
        let clampedX = min(max(4, cellRect.midX - pillW / 2), max(4, bounds.width - pillW - 4))
        let y = max(2, cellRect.minY - pillH - 2)
        pill.frame = CGRect(x: clampedX, y: y, width: pillW, height: pillH)
    }

    private func dismissSkinToneOverlay() {
        skinToneOverlay?.removeFromSuperview()
        skinToneOverlay = nil
    }

    // MARK: On-Device Die-Cut Sticker Renderer (512×512 Transparent PNG)

    private static func renderStickerImage(_ entry: StickerEntry, sizePx: CGFloat) -> UIImage? {
        switch entry {
        case .custom(let url):
            guard let raw = UIImage(contentsOfFile: url.path) else { return nil }
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = false
            return UIGraphicsImageRenderer(size: CGSize(width: sizePx, height: sizePx), format: format).image { _ in
                let maxSide = sizePx * 0.86
                let ratio = min(maxSide / max(1, raw.size.width), maxSide / max(1, raw.size.height))
                let w = raw.size.width * ratio
                let h = raw.size.height * ratio
                let rect = CGRect(x: (sizePx - w) / 2, y: (sizePx - h) / 2, width: w, height: h)
                let border = UIBezierPath(
                    roundedRect: rect.insetBy(dx: -sizePx * 0.02, dy: -sizePx * 0.02), cornerRadius: sizePx * 0.07)
                UIColor.white.setFill()
                border.fill()
                UIBezierPath(roundedRect: rect, cornerRadius: sizePx * 0.055).addClip()
                raw.draw(in: rect)
            }

        case .mix(let a, let b):
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = false
            return UIGraphicsImageRenderer(size: CGSize(width: sizePx, height: sizePx), format: format).image { ctx in
                let s = sizePx / 512.0
                UIColor.white.setFill()
                UIBezierPath(ovalIn: CGRect(x: 48 * s, y: 60 * s, width: 368 * s, height: 368 * s)).fill()
                UIBezierPath(ovalIn: CGRect(x: 250 * s, y: 238 * s, width: 236 * s, height: 236 * s)).fill()
                UIColor(red: 1.0, green: 0.97, blue: 0.91, alpha: 1.0).setFill()
                UIBezierPath(ovalIn: CGRect(x: 62 * s, y: 74 * s, width: 340 * s, height: 340 * s)).fill()
                UIBezierPath(ovalIn: CGRect(x: 262 * s, y: 250 * s, width: 212 * s, height: 212 * s)).fill()

                let pStyle = NSMutableParagraphStyle()
                pStyle.alignment = .center
                ctx.cgContext.saveGState()
                ctx.cgContext.translateBy(x: 226 * s, y: 244 * s)
                ctx.cgContext.rotate(by: -0.12)
                (a as NSString).draw(
                    in: CGRect(x: -140 * s, y: -135 * s, width: 280 * s, height: 270 * s),
                    withAttributes: [.font: UIFont.systemFont(ofSize: 210 * s), .paragraphStyle: pStyle]
                )
                ctx.cgContext.restoreGState()

                ctx.cgContext.saveGState()
                ctx.cgContext.translateBy(x: 368 * s, y: 356 * s)
                ctx.cgContext.rotate(by: 0.15)
                (b as NSString).draw(
                    in: CGRect(x: -95 * s, y: -90 * s, width: 190 * s, height: 180 * s),
                    withAttributes: [.font: UIFont.systemFont(ofSize: 136 * s), .paragraphStyle: pStyle]
                )
                ctx.cgContext.restoreGState()
            }

        case .builtin(let spec):
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            format.opaque = false
            return UIGraphicsImageRenderer(size: CGSize(width: sizePx, height: sizePx), format: format).image { ctx in
                let s = sizePx / 512.0
                let accent = UIColor(
                    red: CGFloat((spec.rgbHex >> 16) & 0xFF) / 255.0,
                    green: CGFloat((spec.rgbHex >> 8) & 0xFF) / 255.0,
                    blue: CGFloat(spec.rgbHex & 0xFF) / 255.0,
                    alpha: 1.0
                )
                UIColor.white.setFill()
                UIBezierPath(ovalIn: CGRect(x: 70 * s, y: 38 * s, width: 372 * s, height: 372 * s)).fill()
                accent.withAlphaComponent(0.16).setFill()
                UIBezierPath(ovalIn: CGRect(x: 84 * s, y: 52 * s, width: 344 * s, height: 344 * s)).fill()

                let pStyle = NSMutableParagraphStyle()
                pStyle.alignment = .center
                (spec.emoji as NSString).draw(
                    in: CGRect(x: 96 * s, y: 88 * s, width: 320 * s, height: 260 * s),
                    withAttributes: [.font: UIFont.systemFont(ofSize: 214 * s), .paragraphStyle: pStyle]
                )

                ctx.cgContext.saveGState()
                ctx.cgContext.translateBy(x: 256 * s, y: 427 * s)
                ctx.cgContext.rotate(by: -0.055)
                UIColor.white.setFill()
                UIBezierPath(
                    roundedRect: CGRect(x: -222 * s, y: -55 * s, width: 444 * s, height: 110 * s), cornerRadius: 54 * s
                ).fill()
                accent.setFill()
                UIBezierPath(
                    roundedRect: CGRect(x: -212 * s, y: -45 * s, width: 424 * s, height: 90 * s), cornerRadius: 45 * s
                ).fill()
                let fontSize: CGFloat = (spec.badgeText.count >= 11 ? 40 : 46) * s
                (spec.badgeText as NSString).draw(
                    in: CGRect(x: -204 * s, y: -27 * s, width: 408 * s, height: 60 * s),
                    withAttributes: [
                        .font: UIFont.systemFont(ofSize: fontSize, weight: .heavy),
                        .foregroundColor: UIColor.white,
                        .paragraphStyle: pStyle
                    ]
                )
                ctx.cgContext.restoreGState()
            }
        }
    }
}

// MARK: - Collection Cells

private final class EmojiCell: UICollectionViewCell {
    static let id = "emoji"
    let label = UILabel()

    override init(frame: CGRect) {
        super.init(frame: frame)
        label.textAlignment = .center
        label.frame = contentView.bounds
        label.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        contentView.addSubview(label)
        isAccessibilityElement = true
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override func layoutSubviews() {
        super.layoutSubviews()
        label.font = .systemFont(ofSize: floor(bounds.height * 0.78))
    }

    override var isHighlighted: Bool {
        didSet { contentView.backgroundColor = isHighlighted ? .systemGray4 : .clear }
    }
}

private final class MediaImageCell: UICollectionViewCell {
    static let id = "mediaImage"
    let imageView = UIImageView()
    var representedKey: String = ""

    override init(frame: CGRect) {
        super.init(frame: frame)
        contentView.backgroundColor = .systemGray5
        contentView.layer.cornerRadius = 8
        contentView.clipsToBounds = true
        imageView.contentMode = .scaleAspectFit
        imageView.frame = contentView.bounds.insetBy(dx: 3, dy: 3)
        imageView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        contentView.addSubview(imageView)
        isAccessibilityElement = true
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override var isHighlighted: Bool {
        didSet { contentView.alpha = isHighlighted ? 0.7 : 1.0 }
    }
}

private final class MediaBannerCell: UICollectionViewCell {
    static let id = "mediaBanner"
    private let label = UILabel()
    private let button = UIButton(type: .system)
    private var tapHandler: (() -> Void)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        contentView.backgroundColor = .systemGray5
        contentView.layer.cornerRadius = 10
        label.numberOfLines = 3
        label.font = .systemFont(ofSize: 11.5)
        label.textColor = .label
        button.titleLabel?.font = .systemFont(ofSize: 12, weight: .semibold)
        button.backgroundColor = UIColor(red: 0.18, green: 0.42, blue: 0.05, alpha: 1.0)
        button.setTitleColor(.white, for: .normal)
        button.layer.cornerRadius = 7
        button.contentEdgeInsets = UIEdgeInsets(top: 5, left: 10, bottom: 5, right: 10)
        button.addAction(UIAction { [weak self] _ in self?.tapHandler?() }, for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [label, button])
        stack.axis = .vertical
        stack.spacing = 6
        stack.alignment = .leading
        stack.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 10),
            stack.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -10),
            stack.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
            contentView.widthAnchor.constraint(greaterThanOrEqualToConstant: 260)
        ])
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func configure(text: String, buttonTitle: String?, onTap: (() -> Void)?) {
        label.text = text
        tapHandler = onTap
        if let buttonTitle, onTap != nil {
            button.setTitle(buttonTitle, for: .normal)
            button.isHidden = false
        } else {
            button.isHidden = true
        }
    }
}

extension Sequence where Element: Hashable {
    fileprivate func uniqued() -> [Element] {
        var seen: Set<Element> = []
        return filter { seen.insert($0).inserted }
    }
}

// MARK: - Catalog & Persistence

enum EmojiCatalog {
    private static let cldrIndex: CldrEmojiIndex? = {
        let font = CTFontCreateWithName("AppleColorEmoji" as CFString, 20, nil)
        guard let url = Bundle.main.url(forResource: "emoji-cldr-de.tsv", withExtension: "gz"),
            let data = try? Data(contentsOf: url)
        else { return nil }
        return CldrEmojiIndex.loadFromGzipData(data) { canDraw($0, with: font) }
    }()

    static let categories: [[String]] = {
        if let cldr = cldrIndex, !cldr.categories.allSatisfy(\.isEmpty) {
            return cldr.categories
        }
        var groups = Array(repeating: [String](), count: 8)
        let font = CTFontCreateWithName("AppleColorEmoji" as CFString, 20, nil)
        guard let url = Bundle.main.url(forResource: "emoji", withExtension: "txt"),
            let text = try? String(contentsOf: url, encoding: .utf8)
        else { return groups }
        for line in text.split(separator: "\n") where !line.hasPrefix("#") {
            let parts = line.split(separator: "\t")
            guard parts.count == 2, let index = Int(parts[0]), groups.indices.contains(index) else { continue }
            let emoji = String(parts[1])
            if canDraw(emoji, with: font) { groups[index].append(emoji) }
        }
        return groups
    }()

    static func search(_ query: String, limit: Int = 48) -> [String] {
        cldrIndex?.search(query, limit: limit) ?? []
    }

    static func variants(for base: String) -> [String] {
        cldrIndex?.variants(for: base) ?? []
    }

    static func base(for emojiOrVariant: String) -> String {
        cldrIndex?.base(for: emojiOrVariant) ?? emojiOrVariant
    }

    static func label(for emoji: String) -> String {
        cldrIndex?.label(for: emoji) ?? emoji
    }

    static func canDraw(_ emoji: String, with font: CTFont) -> Bool {
        let scalars = emoji.unicodeScalars.filter { $0.value != 0xFE0F }
        guard scalars.count == 1, let scalar = scalars.first else {
            let line = CTLineCreateWithAttributedString(
                NSAttributedString(string: emoji, attributes: [.font: font]) as CFAttributedString)
            return CTLineGetGlyphCount(line) == 1
        }
        var characters = Array(String(scalar).utf16)
        var glyphs = [CGGlyph](repeating: 0, count: characters.count)
        return CTFontGetGlyphsForCharacters(font, &characters, &glyphs, characters.count)
    }
}

enum EmojiRecents {
    private static let key = "emoji.recents"
    static let limit = 30

    static func load(from defaults: UserDefaults = .standard) -> [String] {
        defaults.stringArray(forKey: key) ?? []
    }

    static func add(_ emoji: String, to defaults: UserDefaults = .standard) {
        var list = load(from: defaults).filter { $0 != emoji }
        list.insert(emoji, at: 0)
        defaults.set(Array(list.prefix(limit)), forKey: key)
    }
}

enum EmojiStickyVariants {
    private static let key = "emoji.stickyVariants"

    static func load(from defaults: UserDefaults = .standard) -> [String: String] {
        (defaults.dictionary(forKey: key) as? [String: String]) ?? [:]
    }

    static func save(base: String, chosen: String, to defaults: UserDefaults = .standard) {
        var map = load(from: defaults)
        map[base] = chosen
        defaults.set(map, forKey: key)
    }
}

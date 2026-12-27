import Capacitor
import Security
import UIKit
import WebKit

@objc(MainViewController)
final class MainViewController: CAPBridgeViewController, WKScriptMessageHandler, UIDocumentPickerDelegate {

    private static let maxDownloadBytes: Int64 = 512 * 1024 * 1024
    private static let maxChunkBase64Len = 2 * 1024 * 1024
    private static let maxActiveDownloads = 4
    private static let tempExportPrefix = "nc-export-"

    private let cacheManager = NightcordWebCacheManager()
    private let appUpdater = NightcordAppUpdater()
    private lazy var loopbackServer = NightcordLoopbackServer(
        cacheManager: cacheManager,
        extraReadOnlyProxyPaths: [
            "/app/version.json",
            "/app/update.json",
            "/app/releases/catalog.json",
        ]
    )
    private let syncQueue = DispatchQueue(label: "xyz.esahhk.nightcord.sync", qos: .userInitiated)
    private let downloadQueue = DispatchQueue(label: "xyz.esahhk.nightcord.download")

    private var bridgeToken: String = MainViewController.generateBridgeToken()
    private var delegateProxy: NightcordWebViewDelegateProxy?
    private weak var originalDelegationHandler: WebViewDelegationHandler?

    private var syncInFlight = false
    private var appUpdateCheckedThisLaunch = false
    private var activeMandatoryAppUpdate: NightcordAppUpdater.UpdateCheckResult?
    private var appPageLoaded = false
    private var fallbackHideWorkItem: DispatchWorkItem?
    fileprivate var currentLoopbackPort: UInt16 = 0

    private var activeDownloads: [String: PendingDownload] = [:]
    private var pendingExportURLs: [URL] = []
    private var currentExportTempURL: URL?

    // MARK: - Boot UI Views
    private var bootOverlay: UIView?
    private var bootTitleLabel: UILabel?
    private var bootDetailLabel: UILabel?
    private var bootProgressSection: UIView?
    private var bootProgressTrack: UIView?
    private var bootProgressFill: UIView?
    private var bootProgressTaskLabel: UILabel?
    private var bootProgressPercentLabel: UILabel?
    private var bootUrlLabel: UILabel?
    private var bootRetryButton: UIButton?
    private var progressFillWidthConstraint: NSLayoutConstraint?
    private var progressFillLeadingConstraint: NSLayoutConstraint?
    private var isIndeterminateAnimating = false
    private var lastProgressPercent: Int = -1

    private struct PendingDownload {
        let filename: String
        let tempURL: URL
        let handle: FileHandle
        var writtenBytes: Int64
    }

    override func capacitorDidLoad() {
        super.capacitorDidLoad()
        cleanupStaleExportTemps()

        originalDelegationHandler = (bridge as? CapacitorBridge)?.webViewDelegationHandler
        if let webView = self.webView {
            let chromeColor = UIColor(hexRGB: 0x3E365B)
            webView.backgroundColor = chromeColor
            webView.scrollView.backgroundColor = chromeColor
            webView.configuration.userContentController.add(self, name: "nightcordDownload")
            webView.configuration.userContentController.add(self, name: "nightcordWebSync")
            let proxy = NightcordWebViewDelegateProxy(owner: self, originalDelegate: originalDelegationHandler)
            self.delegateProxy = proxy
            webView.navigationDelegate = proxy
            webView.uiDelegate = proxy
            if bridge?.config.zoomingEnabled == false {
                webView.scrollView.delegate = proxy
            }
            webView.scrollView.keyboardDismissMode = .interactive
        }
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(hexRGB: 0x3E365B)
        installBootOverlay()
        startCacheSync()
        checkAppUpdateOnceOnLaunch()
    }

    deinit {
        fallbackHideWorkItem?.cancel()
        loopbackServer.stop()
        cleanupActiveDownloads()
    }

    func handleSceneDidBecomeActive() {
        if cacheManager.hasVerifiedLocalVersion() {
            let port = loopbackServer.ensureRunning()
            if port > 0 {
                currentLoopbackPort = port
            }
        }
        if let mandatoryUpdate = activeMandatoryAppUpdate, presentedViewController == nil {
            presentAppUpdateAlert(mandatoryUpdate)
        }
    }

    private func checkAppUpdateOnceOnLaunch() {
        guard !appUpdateCheckedThisLaunch else { return }
        appUpdateCheckedThisLaunch = true
        appUpdater.checkOnceOnLaunch { [weak self] result in
            guard let self, result.updateAvailable else { return }
            DispatchQueue.main.async {
                self.presentAppUpdateAlert(result)
            }
        }
    }

    private func presentAppUpdateAlert(_ result: NightcordAppUpdater.UpdateCheckResult) {
        guard result.updateAvailable, let actionURL = result.actionURL else { return }
        if result.mandatory {
            activeMandatoryAppUpdate = result
        }

        let lang = currentLanguageBucket()
        let title: String
        let versionLine: String
        let notesBody = result.changelog.isEmpty
            ? (lang == "zh" ? "Nightcord 客户端常规优化与稳定性修复。" : "Nightcord client stability and compatibility update.")
            : result.changelog
        let updateBtnTitle: String
        let laterBtnTitle: String

        if lang == "zh" {
            title = result.mandatory ? "需要强制更新 Nightcord" : "发现 Nightcord 新版本"
            versionLine = "当前 v\(result.currentVersion) → 最新 v\(result.latestVersion)"
                + (result.mandatory ? "\n（低于最低要求 v\(result.minimumVersion) 或包含关键更新）" : "")
            updateBtnTitle = "立即更新"
            laterBtnTitle = "稍后更新"
        } else if lang == "ja" {
            title = result.mandatory ? "必須アップデート" : "新しいバージョンが利用可能"
            versionLine = "現在 v\(result.currentVersion) → 最新 v\(result.latestVersion)"
                + (result.mandatory ? "\n（必須バージョン v\(result.minimumVersion) 未満のため更新が必要です）" : "")
            updateBtnTitle = "今すぐ更新"
            laterBtnTitle = "あとで"
        } else {
            title = result.mandatory ? "Update Required" : "Nightcord Update Available"
            versionLine = "v\(result.currentVersion) → v\(result.latestVersion)"
                + (result.mandatory ? "\n(Required update: minimum v\(result.minimumVersion))" : "")
            updateBtnTitle = "Update Now"
            laterBtnTitle = "Later"
        }

        let alert = UIAlertController(
            title: title,
            message: "\(versionLine)\n\n\(notesBody)",
            preferredStyle: .alert
        )
        alert.addAction(UIAlertAction(title: updateBtnTitle, style: .default) { [weak self] _ in
            self?.openExternalURL(actionURL)
            if result.mandatory {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) {
                    if let pending = self?.activeMandatoryAppUpdate, self?.presentedViewController == nil {
                        self?.presentAppUpdateAlert(pending)
                    }
                }
            }
        })
        if !result.mandatory {
            alert.addAction(UIAlertAction(title: laterBtnTitle, style: .cancel, handler: nil))
        }
        present(alert, animated: true)
    }

    fileprivate func handleWebContentProcessTerminated() {
        appPageLoaded = false
        if let overlay = bootOverlay {
            overlay.alpha = 1.0
            overlay.isHidden = false
            view.bringSubviewToFront(overlay)
        }
        startCacheSync()
    }

    // MARK: - Boot Overlay Construction

    private func installBootOverlay() {
        guard bootOverlay == nil else { return }

        let overlay = UIView()
        overlay.backgroundColor = UIColor(hexRGB: 0x51476A)
        overlay.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(overlay)

        NSLayoutConstraint.activate([
            overlay.topAnchor.constraint(equalTo: view.topAnchor),
            overlay.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            overlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            overlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])

        let topBarBackground = UIView()
        topBarBackground.backgroundColor = UIColor(hexRGB: 0x3E365B)
        topBarBackground.translatesAutoresizingMaskIntoConstraints = false
        overlay.addSubview(topBarBackground)

        let topBar = UIView()
        topBar.backgroundColor = UIColor(hexRGB: 0x3E365B)
        topBar.translatesAutoresizingMaskIntoConstraints = false
        topBarBackground.addSubview(topBar)

        let dotsStack = UIStackView(arrangedSubviews: [
            makeDotView(hexRGB: 0x45DDFD),
            makeDotView(hexRGB: 0xFFDD57),
            makeDotView(hexRGB: 0xFE55A8),
        ])
        dotsStack.axis = .horizontal
        dotsStack.spacing = 8
        dotsStack.translatesAutoresizingMaskIntoConstraints = false
        topBar.addSubview(dotsStack)

        let divider = UIView()
        divider.backgroundColor = UIColor(hexRGB: 0x29203B)
        divider.translatesAutoresizingMaskIntoConstraints = false
        overlay.addSubview(divider)

        NSLayoutConstraint.activate([
            topBarBackground.topAnchor.constraint(equalTo: overlay.topAnchor),
            topBarBackground.leadingAnchor.constraint(equalTo: overlay.leadingAnchor),
            topBarBackground.trailingAnchor.constraint(equalTo: overlay.trailingAnchor),

            topBar.topAnchor.constraint(equalTo: overlay.safeAreaLayoutGuide.topAnchor),
            topBar.leadingAnchor.constraint(equalTo: topBarBackground.leadingAnchor),
            topBar.trailingAnchor.constraint(equalTo: topBarBackground.trailingAnchor),
            topBar.bottomAnchor.constraint(equalTo: topBarBackground.bottomAnchor),
            topBar.heightAnchor.constraint(equalToConstant: 28),

            dotsStack.trailingAnchor.constraint(equalTo: topBar.trailingAnchor, constant: -14),
            dotsStack.centerYAnchor.constraint(equalTo: topBar.centerYAnchor),

            divider.topAnchor.constraint(equalTo: topBarBackground.bottomAnchor),
            divider.leadingAnchor.constraint(equalTo: overlay.leadingAnchor),
            divider.trailingAnchor.constraint(equalTo: overlay.trailingAnchor),
            divider.heightAnchor.constraint(equalToConstant: 1),
        ])

        let card = UIView()
        card.backgroundColor = UIColor(hexRGB: 0x3E365B)
        card.layer.cornerRadius = 12
        card.layer.borderWidth = 1
        card.layer.borderColor = UIColor(hexRGB: 0x6B6483).cgColor
        card.layer.shadowColor = UIColor.black.cgColor
        card.layer.shadowOpacity = 0.4
        card.layer.shadowOffset = CGSize(width: 0, height: 14)
        card.layer.shadowRadius = 24
        card.translatesAutoresizingMaskIntoConstraints = false
        let scrollView = UIScrollView()
        scrollView.showsVerticalScrollIndicator = true
        scrollView.alwaysBounceVertical = false
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        overlay.addSubview(scrollView)

        let scrollContent = UIView()
        scrollContent.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(scrollContent)
        scrollContent.addSubview(card)

        let cardWidth = card.widthAnchor.constraint(lessThanOrEqualToConstant: 360)
        cardWidth.priority = .required
        let idealWidth = card.widthAnchor.constraint(equalToConstant: 344)
        idealWidth.priority = .defaultHigh
        let minContentHeight = scrollContent.heightAnchor.constraint(greaterThanOrEqualTo: scrollView.frameLayoutGuide.heightAnchor)
        minContentHeight.priority = .defaultHigh
        let cardCenterY = card.centerYAnchor.constraint(equalTo: scrollContent.centerYAnchor)
        cardCenterY.priority = .defaultHigh

        NSLayoutConstraint.activate([
            scrollView.topAnchor.constraint(equalTo: divider.bottomAnchor),
            scrollView.leadingAnchor.constraint(equalTo: overlay.safeAreaLayoutGuide.leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: overlay.safeAreaLayoutGuide.trailingAnchor),
            scrollView.bottomAnchor.constraint(equalTo: overlay.safeAreaLayoutGuide.bottomAnchor),

            scrollContent.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor),
            scrollContent.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor),
            scrollContent.leadingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.leadingAnchor),
            scrollContent.trailingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.trailingAnchor),
            scrollContent.widthAnchor.constraint(equalTo: scrollView.frameLayoutGuide.widthAnchor),
            minContentHeight,

            card.centerXAnchor.constraint(equalTo: scrollContent.centerXAnchor),
            cardCenterY,
            card.topAnchor.constraint(greaterThanOrEqualTo: scrollContent.topAnchor, constant: 16),
            card.bottomAnchor.constraint(lessThanOrEqualTo: scrollContent.bottomAnchor, constant: -16),
            card.leadingAnchor.constraint(greaterThanOrEqualTo: scrollContent.leadingAnchor, constant: 20),
            card.trailingAnchor.constraint(lessThanOrEqualTo: scrollContent.trailingAnchor, constant: -20),
            cardWidth,
            idealWidth,
        ])

        let iconImageView = UIImageView(image: Self.renderNightcordSquircleIcon(size: CGSize(width: 112, height: 112)))
        iconImageView.contentMode = .scaleAspectFit
        iconImageView.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            iconImageView.widthAnchor.constraint(equalToConstant: 56),
            iconImageView.heightAnchor.constraint(equalToConstant: 56),
        ])

        let iconContainer = UIView()
        iconContainer.translatesAutoresizingMaskIntoConstraints = false
        iconContainer.addSubview(iconImageView)
        NSLayoutConstraint.activate([
            iconImageView.centerXAnchor.constraint(equalTo: iconContainer.centerXAnchor),
            iconImageView.topAnchor.constraint(equalTo: iconContainer.topAnchor),
            iconImageView.bottomAnchor.constraint(equalTo: iconContainer.bottomAnchor),
        ])

        let titleLabel = UILabel()
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 16, weight: .bold)
        titleLabel.textAlignment = .center
        titleLabel.numberOfLines = 0

        let detailLabel = UILabel()
        detailLabel.textColor = UIColor(hexRGB: 0xDCD7E5)
        detailLabel.font = .systemFont(ofSize: 13)
        detailLabel.textAlignment = .center
        detailLabel.numberOfLines = 0

        let progressSection = UIView()
        progressSection.translatesAutoresizingMaskIntoConstraints = false

        let progressTrack = UIView()
        progressTrack.backgroundColor = UIColor(hexRGB: 0x29203B)
        progressTrack.layer.cornerRadius = 3
        progressTrack.layer.borderWidth = 1
        progressTrack.layer.borderColor = UIColor(hexRGB: 0x6B6483).cgColor
        progressTrack.clipsToBounds = true
        progressTrack.translatesAutoresizingMaskIntoConstraints = false
        progressSection.addSubview(progressTrack)

        let progressFill = UIView()
        progressFill.backgroundColor = UIColor(hexRGB: 0x45DDFD)
        progressFill.layer.cornerRadius = 3
        progressFill.translatesAutoresizingMaskIntoConstraints = false
        progressTrack.addSubview(progressFill)

        let fillLeading = progressFill.leadingAnchor.constraint(equalTo: progressTrack.leadingAnchor, constant: 0)
        let fillWidth = progressFill.widthAnchor.constraint(equalToConstant: 96)
        self.progressFillLeadingConstraint = fillLeading
        self.progressFillWidthConstraint = fillWidth

        let taskLabel = UILabel()
        taskLabel.textColor = UIColor(hexRGB: 0xC5BED4)
        taskLabel.font = .systemFont(ofSize: 11.5)
        taskLabel.lineBreakMode = .byTruncatingTail
        taskLabel.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)

        let percentLabel = UILabel()
        percentLabel.textColor = .white
        percentLabel.font = .monospacedDigitSystemFont(ofSize: 11.5, weight: .bold)
        percentLabel.textAlignment = .right
        percentLabel.setContentHuggingPriority(.required, for: .horizontal)

        let metaRow = UIStackView(arrangedSubviews: [taskLabel, percentLabel])
        metaRow.axis = .horizontal
        metaRow.alignment = .center
        metaRow.spacing = 8
        metaRow.translatesAutoresizingMaskIntoConstraints = false
        progressSection.addSubview(metaRow)

        NSLayoutConstraint.activate([
            progressTrack.topAnchor.constraint(equalTo: progressSection.topAnchor),
            progressTrack.leadingAnchor.constraint(equalTo: progressSection.leadingAnchor),
            progressTrack.trailingAnchor.constraint(equalTo: progressSection.trailingAnchor),
            progressTrack.heightAnchor.constraint(equalToConstant: 6),

            progressFill.topAnchor.constraint(equalTo: progressTrack.topAnchor),
            progressFill.bottomAnchor.constraint(equalTo: progressTrack.bottomAnchor),
            fillLeading,
            fillWidth,

            metaRow.topAnchor.constraint(equalTo: progressTrack.bottomAnchor, constant: 8),
            metaRow.leadingAnchor.constraint(equalTo: progressSection.leadingAnchor),
            metaRow.trailingAnchor.constraint(equalTo: progressSection.trailingAnchor),
            metaRow.bottomAnchor.constraint(equalTo: progressSection.bottomAnchor),
        ])

        let retryButton = UIButton(type: .system)
        retryButton.setTitle(localizedRetryLabel(), for: .normal)
        retryButton.setTitleColor(.white, for: .normal)
        retryButton.titleLabel?.font = .systemFont(ofSize: 13.5, weight: .semibold)
        retryButton.backgroundColor = UIColor(hexRGB: 0x51476A)
        retryButton.layer.cornerRadius = 6
        retryButton.layer.borderWidth = 1
        retryButton.layer.borderColor = UIColor(hexRGB: 0x7D7694).cgColor
        retryButton.contentEdgeInsets = UIEdgeInsets(top: 0, left: 20, bottom: 0, right: 20)
        retryButton.isHidden = true
        retryButton.translatesAutoresizingMaskIntoConstraints = false
        retryButton.heightAnchor.constraint(equalToConstant: 40).isActive = true
        retryButton.addTarget(self, action: #selector(handleRetryTapped), for: .touchUpInside)

        let retryWrap = UIStackView(arrangedSubviews: [retryButton])
        retryWrap.axis = .vertical
        retryWrap.alignment = .center

        let urlLabel = UILabel()
        urlLabel.text = "\(NightcordWebCacheManager.trustedOrigin)/"
        urlLabel.textColor = UIColor(hexRGB: 0xA8A0B9)
        urlLabel.font = .systemFont(ofSize: 11)
        urlLabel.textAlignment = .center
        urlLabel.numberOfLines = 0

        let cardStack = UIStackView(arrangedSubviews: [
            iconContainer,
            titleLabel,
            detailLabel,
            progressSection,
            retryWrap,
            urlLabel,
        ])
        cardStack.axis = .vertical
        cardStack.alignment = .fill
        cardStack.spacing = 12
        cardStack.setCustomSpacing(14, after: iconContainer)
        cardStack.setCustomSpacing(8, after: titleLabel)
        cardStack.setCustomSpacing(16, after: detailLabel)
        cardStack.setCustomSpacing(14, after: progressSection)
        cardStack.translatesAutoresizingMaskIntoConstraints = false
        card.addSubview(cardStack)

        NSLayoutConstraint.activate([
            cardStack.topAnchor.constraint(equalTo: card.topAnchor, constant: 26),
            cardStack.bottomAnchor.constraint(equalTo: card.bottomAnchor, constant: -24),
            cardStack.leadingAnchor.constraint(equalTo: card.leadingAnchor, constant: 22),
            cardStack.trailingAnchor.constraint(equalTo: card.trailingAnchor, constant: -22),
        ])

        self.bootOverlay = overlay
        self.bootTitleLabel = titleLabel
        self.bootDetailLabel = detailLabel
        self.bootProgressSection = progressSection
        self.bootProgressTrack = progressTrack
        self.bootProgressFill = progressFill
        self.bootProgressTaskLabel = taskLabel
        self.bootProgressPercentLabel = percentLabel
        self.bootUrlLabel = urlLabel
        self.bootRetryButton = retryButton

        applyBootProgressUI(NightcordWebCacheManager.ProgressInfo(
            status: .checkingUpdate,
            completed: 0,
            total: 0,
            percent: -1,
            remoteVersion: nil
        ))
    }

    private func makeDotView(hexRGB: UInt32) -> UIView {
        let dot = UIView()
        dot.backgroundColor = UIColor(hexRGB: hexRGB)
        dot.layer.cornerRadius = 5.5
        dot.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            dot.widthAnchor.constraint(equalToConstant: 11),
            dot.heightAnchor.constraint(equalToConstant: 11),
        ])
        return dot
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        if let overlay = bootOverlay {
            view.bringSubviewToFront(overlay)
        }
        renderProgressBar(percent: lastProgressPercent)
    }

    @objc private func handleRetryTapped() {
        startCacheSync()
    }

    // MARK: - Cache Sync & Navigation

    func startCacheSync() {
        guard !syncInFlight else { return }
        syncInFlight = true
        fallbackHideWorkItem?.cancel()

        DispatchQueue.main.async {
            if let overlay = self.bootOverlay {
                overlay.layer.removeAllAnimations()
                overlay.alpha = 1.0
                overlay.isHidden = false
                self.view.bringSubviewToFront(overlay)
            }
            self.bootRetryButton?.isHidden = true
            self.applyBootProgressUI(NightcordWebCacheManager.ProgressInfo(
                status: .checkingUpdate,
                completed: 0,
                total: 0,
                percent: -1,
                remoteVersion: nil
            ))
        }

        syncQueue.async { [weak self] in
            guard let self else { return }
            let result = self.cacheManager.prepareOnLaunch { [weak self] progress in
                DispatchQueue.main.async {
                    self?.applyBootProgressUI(progress)
                }
            }
            DispatchQueue.main.async {
                self.syncInFlight = false
                self.onCacheSyncFinished(result)
            }
        }
    }

    private func onCacheSyncFinished(_ result: NightcordWebCacheManager.SyncResult) {
        guard result.canEnterApp else {
            applyBootProgressUI(NightcordWebCacheManager.ProgressInfo(
                status: result.status,
                completed: 0,
                total: 0,
                percent: -1,
                remoteVersion: nil
            ))
            bootRetryButton?.isHidden = false
            return
        }

        if let rv = result.remoteVersion, !rv.isEmpty {
            bootUrlLabel?.text = "\(NightcordWebCacheManager.trustedOrigin)/  ·  v\(rv)"
        } else {
            bootUrlLabel?.text = "\(NightcordWebCacheManager.trustedOrigin)/"
        }

        let port = loopbackServer.ensureRunning()
        guard port > 0, let targetURL = URL(string: "http://127.0.0.1:\(port)/") else {
            applyBootProgressUI(NightcordWebCacheManager.ProgressInfo(
                status: .firstBootOffline,
                completed: 0,
                total: 0,
                percent: -1,
                remoteVersion: nil
            ))
            bootRetryButton?.isHidden = false
            return
        }
        currentLoopbackPort = port

        let delay: TimeInterval = (result.status == .updateComplete) ? 0.16 : 0.0
        let shouldBustBootUrl = (result.status == .updateComplete)
        let loadBlock = { [weak self] in
            guard let self, let webView = self.webView else { return }
            self.appPageLoaded = false
            var finalURL = targetURL
            if shouldBustBootUrl, var comps = URLComponents(url: targetURL, resolvingAgainstBaseURL: false) {
                comps.queryItems = [URLQueryItem(name: "_nc_boot", value: String(Int64(Date().timeIntervalSince1970 * 1000)))]
                if let busted = comps.url {
                    finalURL = busted
                }
            }
            let req = URLRequest(url: finalURL, cachePolicy: .reloadIgnoringLocalAndRemoteCacheData, timeoutInterval: 30)
            let performLoad = {
                webView.load(req)
                self.scheduleFallbackHide()
            }
            if shouldBustBootUrl {
                let cacheTypes: Set<String> = [WKWebsiteDataTypeDiskCache, WKWebsiteDataTypeMemoryCache]
                WKWebsiteDataStore.default().removeData(ofTypes: cacheTypes, modifiedSince: .distantPast) {
                    DispatchQueue.main.async {
                        performLoad()
                    }
                }
            } else {
                performLoad()
            }
        }

        if delay == 0.0 {
            loadBlock()
        } else {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: loadBlock)
        }
    }

    private func scheduleFallbackHide() {
        fallbackHideWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            self?.hideBootOverlayIfReady()
        }
        fallbackHideWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 5.5, execute: item)
    }

    fileprivate func waitForWebUiPaintedAndHide(attempt: Int) {
        if appPageLoaded { return }
        guard let webView = self.webView else {
            hideBootOverlayIfReady()
            return
        }
        let checkJS = "(function(){var r=document.getElementById('root');return !!(r&&r.childElementCount>0&&document.readyState!=='loading');})()"
        webView.evaluateJavaScript(checkJS) { [weak self] value, _ in
            guard let self, !self.appPageLoaded else { return }
            if let ready = value as? Bool, ready {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
                    self.hideBootOverlayIfReady()
                }
            } else if attempt < 75 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.06) {
                    self.waitForWebUiPaintedAndHide(attempt: attempt + 1)
                }
            } else {
                self.hideBootOverlayIfReady()
            }
        }
    }

    fileprivate func hideBootOverlayIfReady() {
        fallbackHideWorkItem?.cancel()
        guard let overlay = bootOverlay, !appPageLoaded else { return }
        appPageLoaded = true
        stopIndeterminateAnimation()
        UIView.animate(withDuration: 0.14, animations: {
            overlay.alpha = 0.0
        }, completion: { _ in
            overlay.isHidden = true
            overlay.alpha = 1.0
        })
    }

    fileprivate func handleMainFrameLoadFailed(_ error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
            return
        }
        fallbackHideWorkItem?.cancel()
        appPageLoaded = false
        stopIndeterminateAnimation()
        NSLog("[NightcordWebView] main frame load failed (%@ %ld): %@", nsErr.domain, nsErr.code, nsErr.localizedDescription)
        if let overlay = bootOverlay {
            overlay.layer.removeAllAnimations()
            overlay.alpha = 1.0
            overlay.isHidden = false
            view.bringSubviewToFront(overlay)
        }
        bootProgressSection?.isHidden = true
        bootRetryButton?.isHidden = false
        let lang = currentLanguageBucket()
        if lang == "zh" {
            bootTitleLabel?.text = "页面加载失败"
            bootDetailLabel?.text = "无法加载本地 Nightcord 页面（\(nsErr.localizedDescription)），请点击重试。"
        } else if lang == "ja" {
            bootTitleLabel?.text = "ページを読み込めませんでした"
            bootDetailLabel?.text = "ローカル Nightcord ページの読み込みに失敗しました（\(nsErr.localizedDescription)）。"
        } else {
            bootTitleLabel?.text = "Failed to Load Page"
            bootDetailLabel?.text = "Could not load the local Nightcord bundle (\(nsErr.localizedDescription))."
        }
    }

    private func stopIndeterminateAnimation() {
        isIndeterminateAnimating = false
        bootProgressFill?.layer.removeAllAnimations()
        bootProgressFill?.transform = .identity
    }

    private func renderProgressBar(percent: Int) {
        lastProgressPercent = percent
        guard let track = bootProgressTrack, let fill = bootProgressFill else { return }
        let trackWidth = track.bounds.width
        guard trackWidth > 0 else { return }

        if percent < 0 {
            let pillWidth = max(48, round(trackWidth * 0.34))
            progressFillWidthConstraint?.constant = pillWidth
            progressFillLeadingConstraint?.constant = 0
            track.layoutIfNeeded()
            if !isIndeterminateAnimating {
                isIndeterminateAnimating = true
                fill.transform = CGAffineTransform(translationX: -pillWidth, y: 0)
                UIView.animate(
                    withDuration: 1.2,
                    delay: 0,
                    options: [.repeat, .curveEaseInOut, .allowUserInteraction],
                    animations: {
                        fill.transform = CGAffineTransform(translationX: trackWidth, y: 0)
                    },
                    completion: nil
                )
            }
        } else {
            stopIndeterminateAnimation()
            let clamped = max(0, min(100, percent))
            let targetWidth = round((trackWidth * CGFloat(clamped)) / 100.0)
            progressFillLeadingConstraint?.constant = 0
            progressFillWidthConstraint?.constant = targetWidth
            track.layoutIfNeeded()
        }
    }

    private func applyBootProgressUI(_ progress: NightcordWebCacheManager.ProgressInfo) {
        guard let titleLabel = bootTitleLabel, let detailLabel = bootDetailLabel else { return }
        let lang = currentLanguageBucket()
        let title: String
        let detail: String
        let taskLabel: String

        switch (lang, progress.status) {
        case ("zh", .checkingUpdate):
            title = "正在检查更新"
            detail = "25時、ナイトコードで。正在核对最新网页版本…"
            taskLabel = "正在请求版本清单"
        case ("zh", .downloadingUpdate):
            title = "正在下载更新"
            detail = "正在获取 Nightcord 完整网页资源并建立本地离线缓存…"
            taskLabel = "下载资源"
        case ("zh", .verifyingResources):
            title = "正在验证网页资源"
            detail = "正在校验资源完整性（SHA-256），完成后自动切换…"
            taskLabel = "校验文件"
        case ("zh", .updateComplete):
            title = "更新完成"
            detail = "已完成最新版缓存校验，正在进入 Nightcord…"
            taskLabel = "准备就绪"
        case ("zh", .usingLocalVersion):
            title = "正在使用本地版本"
            detail = "当前本地离线版本已是最新，正在打开 Nightcord…"
            taskLabel = "本地已同步"
        case ("zh", .offlineUsingCached):
            title = "当前离线，正在使用本地版本"
            detail = "离线状态下已安全载入上次完整校验通过的版本。"
            taskLabel = "离线缓存就绪"
        case ("zh", .updateFailedFallback):
            title = "更新失败，继续使用上次版本"
            detail = "新版本未完整获取，已自动回退到上次可用缓存。"
            taskLabel = "已安全回退"
        case ("zh", .firstBootOffline):
            title = "首次启动需要联网"
            detail = "尚未保存完整离线网页版本。请连接网络完成首次资源下载与校验后重试。"
            taskLabel = ""

        case ("ja", .checkingUpdate):
            title = "アップデートを確認中"
            detail = "最新の Nightcord Web バージョンを確認しています…"
            taskLabel = "バージョン確認中"
        case ("ja", .downloadingUpdate):
            title = "アップデートをダウンロード中"
            detail = "完全な Web リソースを取得してローカルに保存しています…"
            taskLabel = "リソース取得"
        case ("ja", .verifyingResources):
            title = "リソースを検証中"
            detail = "SHA-256 整合性を検証しています…"
            taskLabel = "SHA-256 検証"
        case ("ja", .updateComplete):
            title = "アップデート完了"
            detail = "検証済みの最新バージョンを開いています…"
            taskLabel = "完了"
        case ("ja", .usingLocalVersion):
            title = "ローカル版を使用中"
            detail = "保存済みバージョンが最新です。Nightcord を開いています…"
            taskLabel = "同期済み"
        case ("ja", .offlineUsingCached):
            title = "オフライン・保存済みバージョンを使用"
            detail = "前回の検証済みバージョンをローカルから読み込みます。"
            taskLabel = "キャッシュ使用中"
        case ("ja", .updateFailedFallback):
            title = "更新失敗・前回のバージョンで続行"
            detail = "新バージョンの取得に失敗したため、前回のキャッシュを維持します。"
            taskLabel = "フォールバック完了"
        case ("ja", .firstBootOffline):
            title = "初回起動時はインターネット接続が必要です"
            detail = "完全なオフラインデータ未保存のため起動できません。接続後に再試行してください。"
            taskLabel = ""

        case (_, .checkingUpdate):
            title = "Checking for updates"
            detail = "Checking Nightcord for a newer web bundle…"
            taskLabel = "Checking manifest"
        case (_, .downloadingUpdate):
            title = "Downloading update"
            detail = "Saving complete web assets for offline availability…"
            taskLabel = "Downloading assets"
        case (_, .verifyingResources):
            title = "Verifying web assets"
            detail = "Checking bundle integrity before switching versions…"
            taskLabel = "Verifying SHA-256"
        case (_, .updateComplete):
            title = "Update complete"
            detail = "Opening the verified Nightcord bundle…"
            taskLabel = "Ready"
        case (_, .usingLocalVersion):
            title = "Using local version"
            detail = "Local verified bundle is already up to date…"
            taskLabel = "Up to date"
        case (_, .offlineUsingCached):
            title = "Offline — using local version"
            detail = "Loading your last complete verified Nightcord bundle."
            taskLabel = "Cached bundle ready"
        case (_, .updateFailedFallback):
            title = "Update failed — using previous version"
            detail = "Incomplete update discarded; keeping your last working version."
            taskLabel = "Restored fallback"
        case (_, .firstBootOffline):
            title = "Internet Required on First Launch"
            detail = "Connect to download and verify Nightcord once before using offline mode."
            taskLabel = ""
        }

        titleLabel.text = title
        detailLabel.text = detail

        let isOfflineBlock = progress.status == .firstBootOffline
        bootProgressSection?.isHidden = isOfflineBlock
        bootRetryButton?.isHidden = !isOfflineBlock
        if isOfflineBlock {
            stopIndeterminateAnimation()
            return
        }

        if progress.total > 0 {
            bootProgressTaskLabel?.text = "\(taskLabel) (\(progress.completed)/\(progress.total))"
        } else {
            bootProgressTaskLabel?.text = taskLabel
        }
        if progress.percent >= 0 {
            let clamped = max(0, min(100, progress.percent))
            bootProgressPercentLabel?.text = "\(clamped)%"
        } else {
            bootProgressPercentLabel?.text = "—"
        }
        renderProgressBar(percent: progress.percent)
    }

    private func currentLanguageBucket() -> String {
        let code = Locale.preferredLanguages.first?.lowercased() ?? "en"
        if code.hasPrefix("zh") { return "zh" }
        if code.hasPrefix("ja") { return "ja" }
        return "en"
    }

    private func localizedRetryLabel() -> String {
        switch currentLanguageBucket() {
        case "zh": return "重新连接"
        case "ja": return "再試行"
        default: return "Retry"
        }
    }

    // MARK: - Unified Squircle Icon Renderer

    private static func renderNightcordSquircleIcon(size: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.opaque = false
        let renderer = UIGraphicsImageRenderer(size: size, format: format)
        return renderer.image { ctx in
            let w = size.width
            let h = size.height
            let scaleX = w / 100.0
            let scaleY = h / 100.0
            let cg = ctx.cgContext
            cg.scaleBy(x: scaleX, y: scaleY)

            let squircle = UIBezierPath(roundedRect: CGRect(x: 0, y: 0, width: 100, height: 100), cornerRadius: 22)
            UIColor(hexRGB: 0x8E4390).setFill()
            squircle.fill()

            let crescent = UIBezierPath()
            crescent.append(UIBezierPath(ovalIn: CGRect(x: 15.5, y: 15.5, width: 69.0, height: 69.0)))
            crescent.append(UIBezierPath(ovalIn: CGRect(x: 31.5, y: 19.4, width: 52.0, height: 61.2)))
            crescent.usesEvenOddFillRule = true
            UIColor.white.setFill()
            crescent.fill()

            let eyeLeft = UIBezierPath(ovalIn: CGRect(x: 44.7, y: 45.7, width: 8.6, height: 8.6))
            eyeLeft.fill()
            let eyeRight = UIBezierPath(ovalIn: CGRect(x: 61.7, y: 45.7, width: 8.6, height: 8.6))
            eyeRight.fill()
        }
    }

    // MARK: - JS Shims (iOS Keyboard Submit & Blob Export)

    fileprivate func injectShimsIntoWebView(_ webView: WKWebView) {
        injectIosInputCompatShim(webView)
        injectIosBlobDownloadShim(webView)
        injectIosWebSyncShim(webView)
    }

    private func injectIosInputCompatShim(_ webView: WKWebView) {
        let js = """
        (function(){
          if(window.__ncIosInputShimInstalled){return;}
          window.__ncIosInputShimInstalled=true;
          function injectCompatStyles(){
            try{
              if(document.getElementById('nc-ios-layout-compat')){return;}
              var style=document.createElement('style');
              style.id='nc-ios-layout-compat';
              style.textContent='[role="dialog"]{overscroll-behavior:contain;}[role="dialog"]>form,[role="dialog"]>div{max-height:calc(var(--nc-app-height,100vh) - 24px)!important;}[data-testid="stage-guide-modal"]>div{display:flex!important;flex-direction:column!important;overflow-y:auto!important;-webkit-overflow-scrolling:touch;}[role="dialog"] .overflow-y-auto,[role="dialog"] .nc-scroll{min-height:0!important;overscroll-behavior:contain;-webkit-overflow-scrolling:touch;touch-action:pan-y;}';
              (document.head||document.documentElement).appendChild(style);
            }catch(e){}
          }
          function syncComposer(el){
            if(!el||el.tagName!=='INPUT'){return;}
            if(el.getAttribute('aria-label')!=='\\u30e1\\u30c3\\u30bb\\u30fc\\u30b8\\u3092\\u9001\\u4fe1'){return;}
            if(!el.readOnly&&!el.disabled){
              if(el.getAttribute('enterkeyhint')!=='send'){
                el.setAttribute('enterkeyhint','send');
                try{el.enterKeyHint='send';}catch(e){}
              }
            }else if(el.hasAttribute('enterkeyhint')){
              el.removeAttribute('enterkeyhint');
            }
          }
          function computeViewportHeightPx(){
            var vv=window.visualViewport&&typeof window.visualViewport.height==='number'?window.visualViewport.height:0;
            var ih=window.innerHeight||0;
            var ch=document.documentElement?document.documentElement.clientHeight||0:0;
            var h=vv>0?vv:Math.max(ih,ch);
            return h>0?(Math.round(h)+'px'):'100vh';
          }
          var supportsDvh=false;
          try{supportsDvh=!!(window.CSS&&typeof CSS.supports==='function'&&CSS.supports('height','100dvh'));}catch(e){}
          try{
            var rootStyle=document.documentElement&&document.documentElement.style;
            if(rootStyle&&rootStyle.setProperty){
              var rawSetProp=rootStyle.setProperty.bind(rootStyle);
              if(!supportsDvh){
                var safeVal=function(v){
                  var s=String(v==null?'':v).trim().toLowerCase();
                  if(s.indexOf('dvh')>=0||s.indexOf('svh')>=0||s.indexOf('lvh')>=0){
                    return computeViewportHeightPx();
                  }
                  return v;
                };
                rootStyle.setProperty=function(prop,val,prio){
                  if(prop==='--nc-app-height'){val=safeVal(val);}
                  return rawSetProp(prop,val,prio);
                };
              }
              var syncAppHeight=function(){
                var hPx=computeViewportHeightPx();
                rawSetProp('--nc-app-height',hPx);
              };
              syncAppHeight();
              window.addEventListener('resize',syncAppHeight,{passive:true});
              window.addEventListener('orientationchange',function(){
                window.setTimeout(syncAppHeight,140);
              },{passive:true});
              if(window.visualViewport&&typeof window.visualViewport.addEventListener==='function'){
                window.visualViewport.addEventListener('resize',syncAppHeight,{passive:true});
              }
            }
          }catch(e){}
          function syncAll(){
            try{
              injectCompatStyles();
              var nodes=document.querySelectorAll('input[aria-label="\\u30e1\\u30c3\\u30bb\\u30fc\\u30b8\\u3092\\u9001\\u4fe1"]');
              for(var i=0;i<nodes.length;i++){syncComposer(nodes[i]);}
            }catch(e){}
          }
          function resetDocScroll(){
            try{
              if(window.scrollX!==0||window.scrollY!==0){window.scrollTo(0,0);}
              if(document.documentElement){
                document.documentElement.scrollTop=0;
                document.documentElement.scrollLeft=0;
              }
              if(document.body){
                document.body.scrollTop=0;
                document.body.scrollLeft=0;
              }
            }catch(e){}
          }
          document.addEventListener('focusin',function(ev){
            var t=ev.target;
            syncComposer(t);
            try{
              if(t&&(t.tagName==='INPUT'||t.tagName==='TEXTAREA'||t.tagName==='SELECT')&&t.closest&&t.closest('[role="dialog"]')){
                window.setTimeout(function(){
                  try{t.scrollIntoView({block:'nearest',inline:'nearest'});}catch(e){}
                },180);
              }
            }catch(e){}
          },true);
          document.addEventListener('change',function(ev){
            if(ev.target&&ev.target.tagName==='SELECT'){window.setTimeout(resetDocScroll,20);}
          },true);
          document.addEventListener('blur',function(ev){
            if(ev.target&&ev.target.tagName==='SELECT'){window.setTimeout(resetDocScroll,20);}
          },true);
          syncAll();
          if(typeof MutationObserver==='function'){
            new MutationObserver(function(){syncAll();}).observe(document.documentElement,{
              childList:true,subtree:true,attributes:true,attributeFilter:['readonly','aria-readonly','disabled']
            });
          }
        })();
        """
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    private func injectIosBlobDownloadShim(_ webView: WKWebView) {
        guard let tokenData = try? JSONSerialization.data(withJSONObject: [bridgeToken]),
              let tokenArr = String(data: tokenData, encoding: .utf8) else {
            return
        }
        let quotedTokenExpr = "\(tokenArr)[0]"
        let js = """
        (function(){
          if(window.__ncIosDlShimInstalled){return;}
          window.__ncIosDlShimInstalled=true;
          var handler=window.webkit&&window.webkit.messageHandlers&&window.webkit.messageHandlers.nightcordDownload;
          if(!handler){return;}
          var TOKEN=\(quotedTokenExpr);
          var blobMap=new Map();
          var origCreate=URL.createObjectURL.bind(URL);
          var origRevoke=URL.revokeObjectURL.bind(URL);
          URL.createObjectURL=function(obj){
            var u=origCreate(obj);
            try{if(obj&&typeof obj.size==='number'&&typeof obj.slice==='function'){blobMap.set(u,obj);}}catch(e){}
            return u;
          };
          URL.revokeObjectURL=function(u){
            try{window.setTimeout(function(){blobMap.delete(u);},15000);}catch(e){}
            return origRevoke(u);
          };
          function makeSessionId(){
            if(window.crypto&&typeof window.crypto.randomUUID==='function'){return window.crypto.randomUUID();}
            return 'dl-'+Date.now()+'-'+Math.random().toString(16).slice(2);
          }
          function streamBlob(blob,filename){
            if(!blob||typeof blob.size!=='number'||blob.size>\(Self.maxDownloadBytes)){return false;}
            var sid=makeSessionId();
            handler.postMessage({action:'begin',token:TOKEN,sid:sid,filename:filename||'nightcord-export',totalBytes:blob.size});
            var CHUNK=524288;
            var offset=0;
            function pump(){
              if(offset>=blob.size){
                handler.postMessage({action:'finish',token:TOKEN,sid:sid});
                return;
              }
              var slice=blob.slice(offset,Math.min(blob.size,offset+CHUNK));
              var reader=new FileReader();
              reader.onloadend=function(){
                var res=typeof reader.result==='string'?reader.result:'';
                var idx=res.indexOf(',');
                var b64=idx>=0?res.slice(idx+1):res;
                handler.postMessage({action:'chunk',token:TOKEN,sid:sid,data:b64});
                offset+=slice.size;
                pump();
              };
              reader.onerror=function(){
                handler.postMessage({action:'cancel',token:TOKEN,sid:sid});
              };
              reader.readAsDataURL(slice);
            }
            pump();
            return true;
          }
          window.__ncStreamBlobUrl=function(href,filename){
            var b=blobMap.get(href);
            if(b){streamBlob(b,filename);return;}
            fetch(href).then(function(r){return r.blob();}).then(function(fb){streamBlob(fb,filename);}).catch(function(){});
          };
          var origClick=HTMLAnchorElement.prototype.click;
          HTMLAnchorElement.prototype.click=function(){
            try{
              var href=this.getAttribute('href')||this.href||'';
              var hasDl=this.hasAttribute('download');
              var dl=this.getAttribute('download')||this.download||'';
              if((href.indexOf('blob:')===0||href.indexOf('data:')===0)&&(hasDl||dl)){
                window.__ncStreamBlobUrl(href,dl||'nightcord-export');
                return;
              }
            }catch(e){}
            return origClick.apply(this,arguments);
          };
          document.addEventListener('click',function(ev){
            try{
              var t=ev.target&&ev.target.closest?ev.target.closest('a[download]'):null;
              if(!t){return;}
              var href=t.getAttribute('href')||t.href||'';
              var dl=t.getAttribute('download')||t.download||'nightcord-export';
              if(href.indexOf('blob:')===0||href.indexOf('data:')===0){
                ev.preventDefault();
                window.__ncStreamBlobUrl(href,dl);
              }
            }catch(e){}
          },true);
        })();
        """
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    private func injectIosWebSyncShim(_ webView: WKWebView) {
        guard let tokenData = try? JSONSerialization.data(withJSONObject: [bridgeToken]),
              let tokenArr = String(data: tokenData, encoding: .utf8) else {
            return
        }
        let quotedTokenExpr = "\(tokenArr)[0]"
        let js = """
        (function(){
          if(window.__ncIosWebSyncShimInstalled){return;}
          window.__ncIosWebSyncShimInstalled=true;
          var handler=window.webkit&&window.webkit.messageHandlers&&window.webkit.messageHandlers.nightcordWebSync;
          if(!handler){return;}
          var TOKEN=\(quotedTokenExpr);
          document.addEventListener('click',function(ev){
            try{
              var btn=ev.target&&ev.target.closest?ev.target.closest('button[data-action="dropdown-version-upgrade"]'):null;
              if(!btn){return;}
              var now=Date.now();
              if(window.__ncLastWebSyncAt&&(now-window.__ncLastWebSyncAt)<1000){
                ev.preventDefault();
                ev.stopPropagation();
                if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}
                return;
              }
              window.__ncLastWebSyncAt=now;
              ev.preventDefault();
              ev.stopPropagation();
              if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}
              handler.postMessage({action:'sync',token:TOKEN});
            }catch(e){}
          },true);
        })();
        """
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    // MARK: - WKScriptMessageHandler (Downloads & File Export)

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        if message.name == "nightcordWebSync" {
            guard isTrustedOriginURL(webView?.url),
                  let dict = message.body as? [String: Any],
                  let action = dict["action"] as? String,
                  action == "sync",
                  let token = dict["token"] as? String,
                  constantTimeEquals(token, bridgeToken) else {
                return
            }
            DispatchQueue.main.async { [weak self] in
                self?.startCacheSync()
            }
            return
        }

        guard message.name == "nightcordDownload",
              isTrustedOriginURL(webView?.url),
              let dict = message.body as? [String: Any],
              let action = dict["action"] as? String,
              let token = dict["token"] as? String,
              constantTimeEquals(token, bridgeToken),
              let sid = dict["sid"] as? String,
              !sid.isEmpty, sid.count <= 96 else {
            return
        }

        downloadQueue.async { [weak self] in
            self?.handleDownloadMessage(action: action, sid: sid, payload: dict)
        }
    }

    private func handleDownloadMessage(action: String, sid: String, payload: [String: Any]) {
        switch action {
        case "begin":
            guard activeDownloads.count < Self.maxActiveDownloads,
                  let rawName = payload["filename"] as? String,
                  let totalBytes = (payload["totalBytes"] as? NSNumber)?.int64Value,
                  totalBytes >= 0,
                  totalBytes <= Self.maxDownloadBytes else {
                return
            }
            let safeName = Self.sanitizeFilename(rawName)
            let cachesDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
                ?? URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
            let tempURL = cachesDir.appendingPathComponent("\(Self.tempExportPrefix)\(UUID().uuidString)-\(safeName)")
            FileManager.default.createFile(atPath: tempURL.path, contents: nil)
            guard let handle = try? FileHandle(forWritingTo: tempURL) else {
                try? FileManager.default.removeItem(at: tempURL)
                return
            }
            activeDownloads[sid] = PendingDownload(filename: safeName, tempURL: tempURL, handle: handle, writtenBytes: 0)

        case "chunk":
            guard var pending = activeDownloads[sid],
                  let base64Str = payload["data"] as? String,
                  base64Str.count <= Self.maxChunkBase64Len,
                  let decoded = Data(base64Encoded: base64Str, options: [.ignoreUnknownCharacters]) else {
                cancelDownload(sid: sid)
                return
            }
            if pending.writtenBytes + Int64(decoded.count) > Self.maxDownloadBytes {
                cancelDownload(sid: sid)
                return
            }
            do {
                try pending.handle.write(contentsOf: decoded)
                pending.writtenBytes += Int64(decoded.count)
                activeDownloads[sid] = pending
            } catch {
                cancelDownload(sid: sid)
            }

        case "finish":
            guard let pending = activeDownloads.removeValue(forKey: sid) else { return }
            try? pending.handle.close()
            DispatchQueue.main.async {
                self.pendingExportURLs.append(pending.tempURL)
                self.pumpNextExportPicker()
            }

        case "cancel":
            cancelDownload(sid: sid)

        default:
            break
        }
    }

    private func cancelDownload(sid: String) {
        guard let pending = activeDownloads.removeValue(forKey: sid) else { return }
        try? pending.handle.close()
        try? FileManager.default.removeItem(at: pending.tempURL)
    }

    private func pumpNextExportPicker() {
        guard currentExportTempURL == nil, !pendingExportURLs.isEmpty else { return }
        let fileURL = pendingExportURLs.removeFirst()
        currentExportTempURL = fileURL
        let picker = UIDocumentPickerViewController(forExporting: [fileURL], asCopy: true)
        picker.delegate = self
        present(picker, animated: true)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        finishCurrentExport()
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        finishCurrentExport()
    }

    private func finishCurrentExport() {
        if let temp = currentExportTempURL {
            try? FileManager.default.removeItem(at: temp)
            currentExportTempURL = nil
        }
        pumpNextExportPicker()
    }

    private func cleanupActiveDownloads() {
        downloadQueue.sync {
            for (_, pending) in activeDownloads {
                try? pending.handle.close()
                try? FileManager.default.removeItem(at: pending.tempURL)
            }
            activeDownloads.removeAll()
        }
        if let temp = currentExportTempURL {
            try? FileManager.default.removeItem(at: temp)
            currentExportTempURL = nil
        }
        for url in pendingExportURLs {
            try? FileManager.default.removeItem(at: url)
        }
        pendingExportURLs.removeAll()
    }

    private func cleanupStaleExportTemps() {
        guard let cachesDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first,
              let entries = try? FileManager.default.contentsOfDirectory(at: cachesDir, includingPropertiesForKeys: nil) else {
            return
        }
        for entry in entries where entry.lastPathComponent.hasPrefix(Self.tempExportPrefix) {
            try? FileManager.default.removeItem(at: entry)
        }
    }

    // MARK: - Origin & Security Helpers

    fileprivate func isTrustedOriginURL(_ url: URL?) -> Bool {
        guard let url else { return false }
        return isLoopbackBundleURL(url) || isTrustedNightcordURL(url)
    }

    fileprivate func isLoopbackBundleURL(_ url: URL) -> Bool {
        let port = currentLoopbackPort
        return port > 0
            && url.scheme?.lowercased() == "http"
            && url.host == "127.0.0.1"
            && url.port == Int(port)
    }

    fileprivate func isTrustedNightcordURL(_ url: URL) -> Bool {
        return url.scheme?.lowercased() == "https"
            && url.host?.lowercased() == NightcordWebCacheManager.trustedHost
            && (url.port == nil || url.port == 443)
    }

    fileprivate func isCapacitorBootstrapURL(_ url: URL) -> Bool {
        return url.scheme?.lowercased() == "capacitor"
            && url.host?.lowercased() == "localhost"
            && (url.path.isEmpty || url.path == "/" || url.path == "/index.html")
    }

    fileprivate func hasVerifiedBundleReady() -> Bool {
        return cacheManager.hasVerifiedLocalVersion()
    }

    fileprivate func resolveExternalNightcordTarget(_ url: URL) -> URL? {
        let isLocal = isLoopbackBundleURL(url)
        let isTrusted = isTrustedNightcordURL(url)
        guard isLocal || isTrusted else { return nil }
        let path = url.path.lowercased()
        let isAppDownload = path == "/app"
            || path.hasPrefix("/app/")
            || path == "/version.json"
            || NightcordWebCacheManager.isExcludedWebPath(path)
        guard isAppDownload else { return nil }
        if isTrusted {
            return url
        }
        guard var comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        comps.scheme = "https"
        comps.host = NightcordWebCacheManager.trustedHost
        comps.port = nil
        return comps.url
    }

    fileprivate func openExternalURL(_ url: URL) {
        let resolved = resolveExternalNightcordTarget(url) ?? url
        let scheme = resolved.scheme?.lowercased() ?? ""
        guard scheme == "https" || scheme == "http" || scheme == "mailto" else { return }
        UIApplication.shared.open(resolved, options: [:], completionHandler: nil)
    }

    private func constantTimeEquals(_ lhs: String, _ rhs: String) -> Bool {
        let a = Array(lhs.utf8)
        let b = Array(rhs.utf8)
        guard a.count == b.count else { return false }
        var diff: UInt8 = 0
        for i in 0..<a.count {
            diff |= (a[i] ^ b[i])
        }
        return diff == 0
    }

    private static func generateBridgeToken() -> String {
        var bytes = [UInt8](repeating: 0, count: 24)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        return bytes.map { String(format: "%02x", $0) }.joined()
    }

    private static func sanitizeFilename(_ raw: String) -> String {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let invalid = CharacterSet(charactersIn: "/\\:*?\"<>|\r\n\t\0")
        cleaned = cleaned.components(separatedBy: invalid).joined(separator: "_")
        while cleaned.contains("..") {
            cleaned = cleaned.replacingOccurrences(of: "..", with: "_")
        }
        while cleaned.hasPrefix(".") {
            cleaned.removeFirst()
        }
        if cleaned.isEmpty {
            cleaned = "nightcord-export"
        }
        if cleaned.count > 160 {
            cleaned = String(cleaned.prefix(160))
        }
        return cleaned
    }
}

// MARK: - WKWebView Navigation & Permission Proxy

private final class NightcordWebViewDelegateProxy: NSObject, WKNavigationDelegate, WKUIDelegate, UIScrollViewDelegate {

    private weak var owner: MainViewController?
    private weak var originalDelegate: WebViewDelegationHandler?

    init(owner: MainViewController, originalDelegate: WebViewDelegationHandler?) {
        self.owner = owner
        self.originalDelegate = originalDelegate
    }

    func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let owner, let navURL = navigationAction.request.url else {
            decisionHandler(.cancel)
            return
        }

        let str = navURL.absoluteString
        if str == "about:blank" || navURL.scheme?.lowercased() == "blob" || navURL.scheme?.lowercased() == "data" {
            decisionHandler(.allow)
            return
        }

        if owner.isCapacitorBootstrapURL(navURL) {
            if let query = navURL.query, query.contains("nc_retry=") {
                owner.startCacheSync()
                decisionHandler(.cancel)
                return
            }
            if let orig = originalDelegate {
                orig.webView(webView, decidePolicyFor: navigationAction, decisionHandler: decisionHandler)
            } else {
                decisionHandler(.allow)
            }
            return
        }

        if let externalTarget = owner.resolveExternalNightcordTarget(navURL) {
            owner.openExternalURL(externalTarget)
            decisionHandler(.cancel)
            return
        }

        if #available(iOS 14.5, *), navigationAction.shouldPerformDownload {
            owner.openExternalURL(navURL)
            decisionHandler(.cancel)
            return
        }

        if owner.isLoopbackBundleURL(navURL) || owner.isTrustedNightcordURL(navURL) {
            decisionHandler(owner.hasVerifiedBundleReady() ? .allow : .cancel)
            return
        }

        if navURL.scheme?.lowercased() == "http",
           navURL.host?.lowercased() == NightcordWebCacheManager.trustedHost,
           var comps = URLComponents(url: navURL, resolvingAgainstBaseURL: false) {
            comps.scheme = "https"
            comps.port = nil
            if let upgraded = comps.url, owner.hasVerifiedBundleReady() {
                webView.load(URLRequest(url: upgraded))
            }
            decisionHandler(.cancel)
            return
        }

        let isTopLevel = (navigationAction.targetFrame == nil || navigationAction.targetFrame?.isMainFrame == true)
        if isTopLevel {
            owner.openExternalURL(navURL)
        }
        decisionHandler(.cancel)
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        originalDelegate?.webView(webView, didStartProvisionalNavigation: navigation)
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        if let owner, owner.isTrustedOriginURL(webView.url) {
            owner.injectShimsIntoWebView(webView)
        }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        originalDelegate?.webView(webView, didFinish: navigation)
        if let owner, owner.isTrustedOriginURL(webView.url) {
            owner.injectShimsIntoWebView(webView)
            owner.waitForWebUiPaintedAndHide(attempt: 0)
        }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        originalDelegate?.webView(webView, didFail: navigation, withError: error)
        owner?.handleMainFrameLoadFailed(error)
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        originalDelegate?.webView(webView, didFailProvisionalNavigation: navigation, withError: error)
        owner?.handleMainFrameLoadFailed(error)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        originalDelegate?.webViewWebContentProcessDidTerminate(webView)
        owner?.handleWebContentProcessTerminated()
    }

    func webView(
        _ webView: WKWebView,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        if let orig = originalDelegate {
            orig.webView(webView, didReceive: challenge, completionHandler: completionHandler)
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }

    @available(iOS 15.0, *)
    func webView(
        _ webView: WKWebView,
        requestMediaCapturePermissionFor origin: WKSecurityOrigin,
        initiatedByFrame frame: WKFrameInfo,
        type: WKMediaCaptureType,
        decisionHandler: @escaping (WKPermissionDecision) -> Void
    ) {
        guard let owner else {
            decisionHandler(.deny)
            return
        }
        let scheme = origin.`protocol`.lowercased()
        let host = origin.host.lowercased()
        let isTrustedLoopback = (scheme == "http" && host == "127.0.0.1" && origin.port == Int(owner.currentLoopbackPort) && owner.currentLoopbackPort > 0)
        let isTrustedHttps = (scheme == "https" && host == NightcordWebCacheManager.trustedHost && (origin.port == 0 || origin.port == 443))

        if (isTrustedLoopback || isTrustedHttps) && type == .microphone {
            decisionHandler(.grant)
        } else {
            decisionHandler(.deny)
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptAlertPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping () -> Void
    ) {
        if let orig = originalDelegate {
            orig.webView(webView, runJavaScriptAlertPanelWithMessage: message, initiatedByFrame: frame, completionHandler: completionHandler)
        } else {
            completionHandler()
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptConfirmPanelWithMessage message: String,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (Bool) -> Void
    ) {
        if let orig = originalDelegate {
            orig.webView(webView, runJavaScriptConfirmPanelWithMessage: message, initiatedByFrame: frame, completionHandler: completionHandler)
        } else {
            completionHandler(false)
        }
    }

    func webView(
        _ webView: WKWebView,
        runJavaScriptTextInputPanelWithPrompt prompt: String,
        defaultText: String?,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping (String?) -> Void
    ) {
        if let orig = originalDelegate {
            orig.webView(webView, runJavaScriptTextInputPanelWithPrompt: prompt, defaultText: defaultText, initiatedByFrame: frame, completionHandler: completionHandler)
        } else {
            completionHandler(nil)
        }
    }

    func webView(
        _ webView: WKWebView,
        createWebViewWith configuration: WKWebViewConfiguration,
        for navigationAction: WKNavigationAction,
        windowFeatures: WKWindowFeatures
    ) -> WKWebView? {
        if let owner, let url = navigationAction.request.url {
            owner.openExternalURL(owner.resolveExternalNightcordTarget(url) ?? url)
        }
        return nil
    }

    func scrollViewWillBeginZooming(_ scrollView: UIScrollView, with view: UIView?) {
        originalDelegate?.scrollViewWillBeginZooming(scrollView, with: view)
    }
}

private extension UIColor {
    convenience init(hexRGB: UInt32) {
        let r = CGFloat((hexRGB >> 16) & 0xFF) / 255.0
        let g = CGFloat((hexRGB >> 8) & 0xFF) / 255.0
        let b = CGFloat(hexRGB & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b, alpha: 1.0)
    }
}

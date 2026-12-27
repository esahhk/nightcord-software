import CryptoKit
import Darwin
import Foundation
import Network

final class NightcordWebCacheManager {

    static let trustedHost = "nightcord.esahhk.xyz"
    static let trustedOrigin = "https://nightcord.esahhk.xyz"
    static let officialVersionManifestURL = "https://nightcord.esahhk.xyz/version.json"
    static let versionManifestURL = "https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json"
    static let versionManifestURLs = [officialVersionManifestURL, versionManifestURL]
    static let githubWebRawBase = "https://raw.githubusercontent.com/esahhk/nightcord_fan/main"

    private static let maxVersionManifestBytes = 64 * 1024
    private static let maxAssetBytes = 24 * 1024 * 1024
    private static let userAgent = "NightcordClient/2.7.0 (iOS)"

    private static let corePaths = [
        "/favicon.svg",
        "/favicon-32x32.png",
        "/apple-touch-icon.png",
        "/k-avatar-512.png",
        "/assets/avatars/enanan.png",
        "/assets/avatars/amia.png",
    ]

    enum Status {
        case checkingUpdate
        case downloadingUpdate
        case verifyingResources
        case updateComplete
        case usingLocalVersion
        case offlineUsingCached
        case firstBootOffline
        case updateFailedFallback
    }

    struct ProgressInfo {
        let status: Status
        let completed: Int
        let total: Int
        let percent: Int
        let remoteVersion: String?
    }

    struct SyncResult {
        let status: Status
        let canEnterApp: Bool
        let versionId: String?
        let remoteVersion: String?
    }

    struct BundleManifest: Codable {
        let versionId: String
        let remoteVersion: String?
        let indexSha256: String
        let createdAt: String
        let files: [String: String]
    }

    struct CurrentPointer: Codable {
        let versionId: String
        let remoteVersion: String?
        let updatedAt: String
    }

    struct ActiveBundle {
        let versionId: String
        let remoteVersion: String?
        let rootDir: URL
        let files: [String: String]
    }

    private enum FetchError: Error {
        case networkUnavailable
        case transport(Error)
        case httpStatus(Int)
        case invalidPayload
    }

    private final class HostGuardedRedirectDelegate: NSObject, URLSessionTaskDelegate {
        private let allowedHosts: Set<String>
        private var redirectCount = 0

        init(allowedHosts: Set<String>) {
            self.allowedHosts = allowedHosts
        }

        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            redirectCount += 1
            guard redirectCount <= 4,
                  let target = request.url,
                  target.scheme?.lowercased() == "https",
                  let host = target.host?.lowercased(),
                  allowedHosts.contains(host),
                  (target.port == nil || target.port == 443) else {
                completionHandler(nil)
                return
            }
            var redirected = request
            redirected.cachePolicy = .reloadIgnoringLocalCacheData
            completionHandler(redirected)
        }
    }

    private let fileManager = FileManager.default
    private let cacheRootDir: URL
    private let stagingDir: URL
    private let versionsDir: URL
    private let currentPointerFile: URL

    private let lock = NSLock()
    private var _activeBundle: ActiveBundle?

    var activeBundle: ActiveBundle? {
        lock.lock()
        defer { lock.unlock() }
        return _activeBundle
    }

    init() {
        let baseSupport = fileManager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
        self.cacheRootDir = baseSupport.appendingPathComponent("NightcordWebCache", isDirectory: true)
        self.stagingDir = cacheRootDir.appendingPathComponent("staging", isDirectory: true)
        self.versionsDir = cacheRootDir.appendingPathComponent("versions", isDirectory: true)
        self.currentPointerFile = cacheRootDir.appendingPathComponent("current.json", isDirectory: false)
    }

    func hasVerifiedLocalVersion() -> Bool {
        return activeBundle != nil
    }

    func prepareOnLaunch(progressHandler: @escaping (ProgressInfo) -> Void) -> SyncResult {
        ensureDirectories()

        var loadedBundle: ActiveBundle?
        var loadedRemoteVersion: String?
        if let pointer = readCurrentPointer() {
            let candidateDir = versionsDir.appendingPathComponent(pointer.versionId, isDirectory: true)
            if let verified = verifyVersionDirectory(candidateDir) {
                loadedBundle = verified
                loadedRemoteVersion = verified.remoteVersion ?? pointer.remoteVersion
            }
        }
        setActiveBundle(loadedBundle)

        let networkReady = hasNetworkPath()
        if !networkReady {
            NSLog("[NightcordWebCache] NWPathMonitor reported unsatisfied path; probing version manifest before falling back to offline")
        }

        progressHandler(ProgressInfo(
            status: .checkingUpdate,
            completed: 0,
            total: 0,
            percent: -1,
            remoteVersion: loadedRemoteVersion
        ))

        var resolvedRemoteVersion: String?
        do {
            resolvedRemoteVersion = try fetchRemoteVersionManifest()
        } catch let error {
            if let existing = loadedBundle {
                let fallbackStatus: Status = isLikelyNetworkError(error) ? .offlineUsingCached : .updateFailedFallback
                progressHandler(ProgressInfo(
                    status: fallbackStatus,
                    completed: 1,
                    total: 1,
                    percent: 100,
                    remoteVersion: loadedRemoteVersion
                ))
                return SyncResult(
                    status: fallbackStatus,
                    canEnterApp: true,
                    versionId: existing.versionId,
                    remoteVersion: loadedRemoteVersion
                )
            }
            if isLikelyNetworkError(error) {
                progressHandler(ProgressInfo(
                    status: .firstBootOffline,
                    completed: 0,
                    total: 0,
                    percent: -1,
                    remoteVersion: nil
                ))
                return SyncResult(status: .firstBootOffline, canEnterApp: false, versionId: nil, remoteVersion: nil)
            }
            resolvedRemoteVersion = nil
        }

        if let existing = loadedBundle,
           let targetVersion = resolvedRemoteVersion,
           targetVersion == loadedRemoteVersion {
            try? writeCurrentPointer(versionId: existing.versionId, remoteVersion: targetVersion)
            progressHandler(ProgressInfo(
                status: .usingLocalVersion,
                completed: 1,
                total: 1,
                percent: 100,
                remoteVersion: targetVersion
            ))
            return SyncResult(
                status: .usingLocalVersion,
                canEnterApp: true,
                versionId: existing.versionId,
                remoteVersion: targetVersion
            )
        }

        let stageSubdir = stagingDir.appendingPathComponent(UUID().uuidString, isDirectory: true)
        do {
            let indexBytes = try fetchRemoteSiteAsset("/")
            try validateArtifact(assetPath: "/index.html", data: indexBytes)
            guard let html = String(data: indexBytes, encoding: .utf8) else {
                throw FetchError.invalidPayload
            }
            let indexSha = sha256Hex(indexBytes)

            let initialAssets = extractAssetsFromHtml(html)
            var queue = initialAssets
            var visited = Set<String>(["/index.html"])
            var knownAssets = Set<String>(initialAssets)
            knownAssets.insert("/index.html")

            var downloaded: [String: Data] = ["/index.html": indexBytes]
            progressHandler(ProgressInfo(
                status: .downloadingUpdate,
                completed: downloaded.count,
                total: max(knownAssets.count, downloaded.count),
                percent: computeDownloadPercent(completed: downloaded.count, total: knownAssets.count),
                remoteVersion: resolvedRemoteVersion
            ))

            while !queue.isEmpty {
                let nextPath = queue.removeFirst()
                if visited.contains(nextPath) {
                    continue
                }
                visited.insert(nextPath)

                let body = try fetchRemoteSiteAsset(nextPath)
                try validateArtifact(assetPath: nextPath, data: body)
                downloaded[nextPath] = body

                let lower = nextPath.lowercased()
                if lower.hasSuffix(".js") || lower.hasSuffix(".mjs") || lower.hasSuffix(".css") {
                    if let code = String(data: body, encoding: .utf8) {
                        for extra in extractAssetsFromCode(code, sourcePath: nextPath) {
                            knownAssets.insert(extra)
                            if !visited.contains(extra) {
                                queue.append(extra)
                            }
                        }
                    }
                }

                progressHandler(ProgressInfo(
                    status: .downloadingUpdate,
                    completed: downloaded.count,
                    total: max(knownAssets.count, downloaded.count),
                    percent: computeDownloadPercent(completed: downloaded.count, total: knownAssets.count),
                    remoteVersion: resolvedRemoteVersion
                ))
            }

            try fileManager.createDirectory(at: stageSubdir, withIntermediateDirectories: true)

            var manifestFiles: [String: String] = [:]
            var stageIndex = 0
            let totalFiles = downloaded.count

            for (assetPath, bytes) in downloaded {
                stageIndex += 1
                manifestFiles[assetPath] = sha256Hex(bytes)
                let outFile = safeResolveSubpath(baseDir: stageSubdir, assetPath: assetPath)
                try fileManager.createDirectory(at: outFile.deletingLastPathComponent(), withIntermediateDirectories: true)
                try bytes.write(to: outFile, options: .atomic)
                progressHandler(ProgressInfo(
                    status: .verifyingResources,
                    completed: stageIndex,
                    total: max(1, totalFiles),
                    percent: computeVerifyPercent(completed: stageIndex, total: totalFiles),
                    remoteVersion: resolvedRemoteVersion
                ))
            }

            let versionId = buildVersionId(indexSha256: indexSha, files: manifestFiles)
            if let existing = loadedBundle,
               existing.versionId == versionId,
               let prevVer = loadedRemoteVersion,
               !prevVer.isEmpty,
               let targetVer = resolvedRemoteVersion,
               targetVer != prevVer {
                NSLog("[NightcordWebCache] Stale CDN HTML detected (remote=%@, existing=%@, same versionId=%@); refusing to poison remoteVersion", targetVer, prevVer, versionId)
                throw FetchError.invalidPayload
            }

            let manifest = BundleManifest(
                versionId: versionId,
                remoteVersion: resolvedRemoteVersion,
                indexSha256: indexSha,
                createdAt: ISO8601DateFormatter().string(from: Date()),
                files: manifestFiles
            )
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
            let manifestData = try encoder.encode(manifest)
            try manifestData.write(to: stageSubdir.appendingPathComponent("manifest.json"), options: .atomic)

            guard verifyVersionDirectory(stageSubdir) != nil else {
                throw FetchError.invalidPayload
            }

            let targetDir = versionsDir.appendingPathComponent(versionId, isDirectory: true)
            if fileManager.fileExists(atPath: targetDir.path),
               let alreadyVerified = verifyVersionDirectory(targetDir) {
                try? fileManager.removeItem(at: stageSubdir)
                if let rv = resolvedRemoteVersion, alreadyVerified.remoteVersion != rv {
                    let updatedManifest = BundleManifest(
                        versionId: versionId,
                        remoteVersion: rv,
                        indexSha256: indexSha,
                        createdAt: ISO8601DateFormatter().string(from: Date()),
                        files: manifestFiles
                    )
                    if let updatedData = try? encoder.encode(updatedManifest) {
                        try? updatedData.write(to: targetDir.appendingPathComponent("manifest.json"), options: .atomic)
                    }
                }
            } else {
                if fileManager.fileExists(atPath: targetDir.path) {
                    try? fileManager.removeItem(at: targetDir)
                }
                try fileManager.moveItem(at: stageSubdir, to: targetDir)
            }

            guard let promotedBundle = verifyVersionDirectory(targetDir) else {
                throw FetchError.invalidPayload
            }
            try writeCurrentPointer(versionId: versionId, remoteVersion: resolvedRemoteVersion)
            setActiveBundle(promotedBundle)
            pruneOldVersions(keeping: versionId)

            progressHandler(ProgressInfo(
                status: .updateComplete,
                completed: totalFiles,
                total: totalFiles,
                percent: 100,
                remoteVersion: resolvedRemoteVersion
            ))
            return SyncResult(
                status: .updateComplete,
                canEnterApp: true,
                versionId: versionId,
                remoteVersion: resolvedRemoteVersion
            )
        } catch let error {
            try? fileManager.removeItem(at: stageSubdir)
            if let fallback = loadedBundle {
                let fallbackStatus: Status = isLikelyNetworkError(error) ? .offlineUsingCached : .updateFailedFallback
                progressHandler(ProgressInfo(
                    status: fallbackStatus,
                    completed: 1,
                    total: 1,
                    percent: 100,
                    remoteVersion: loadedRemoteVersion
                ))
                return SyncResult(
                    status: fallbackStatus,
                    canEnterApp: true,
                    versionId: fallback.versionId,
                    remoteVersion: loadedRemoteVersion
                )
            }
            progressHandler(ProgressInfo(
                status: .firstBootOffline,
                completed: 0,
                total: 0,
                percent: -1,
                remoteVersion: nil
            ))
            return SyncResult(status: .firstBootOffline, canEnterApp: false, versionId: nil, remoteVersion: nil)
        }
    }

    func resolveCachedFile(forRequestPath rawPath: String) -> (Data, String)? {
        guard let bundle = activeBundle else {
            return nil
        }
        var cleanPath = rawPath.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? "/"
        if cleanPath.isEmpty {
            cleanPath = "/index.html"
        }
        if cleanPath.contains("..") || cleanPath.contains("%2e") || cleanPath.contains("%2E") || cleanPath.contains("\\") {
            return nil
        }
        if cleanPath == "/" {
            cleanPath = "/index.html"
        }
        if Self.isExcludedWebPath(cleanPath) {
            return nil
        }

        var keyToServe: String?
        if bundle.files[cleanPath] != nil {
            keyToServe = cleanPath
        } else {
            let lastSegment = URL(fileURLWithPath: cleanPath).lastPathComponent
            if !lastSegment.contains("."), bundle.files["/index.html"] != nil {
                keyToServe = "/index.html"
            }
        }

        guard let assetKey = keyToServe,
              let expectedSha = bundle.files[assetKey] else {
            return nil
        }

        let fileURL = safeResolveSubpath(baseDir: bundle.rootDir, assetPath: assetKey)
        guard let data = try? Data(contentsOf: fileURL),
              sha256Hex(data) == expectedSha else {
            return nil
        }
        let mime = NightcordWebCacheManager.mimeType(for: assetKey)
        if mime.hasPrefix("text/css") {
            if #available(iOS 15.4, *) {
                return (data, mime)
            } else if let cssText = String(data: data, encoding: .utf8) {
                let adapted = NightcordWebCacheManager.adaptCssForLegacyWebKit(cssText)
                return (Data(adapted.utf8), mime)
            }
        }
        return (data, mime)
    }

    // MARK: - Private Storage & Verification

    private func setActiveBundle(_ bundle: ActiveBundle?) {
        lock.lock()
        _activeBundle = bundle
        lock.unlock()
    }

    private func ensureDirectories() {
        try? fileManager.createDirectory(at: cacheRootDir, withIntermediateDirectories: true)
        try? fileManager.createDirectory(at: versionsDir, withIntermediateDirectories: true)
        try? fileManager.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        var resourceValues = URLResourceValues()
        resourceValues.isExcludedFromBackup = true
        var mutableRoot = cacheRootDir
        try? mutableRoot.setResourceValues(resourceValues)
    }

    private func readCurrentPointer() -> CurrentPointer? {
        guard let data = try? Data(contentsOf: currentPointerFile),
              let pointer = try? JSONDecoder().decode(CurrentPointer.self, from: data) else {
            return nil
        }
        let id = pointer.versionId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty,
              !id.contains(".."),
              !id.contains("/"),
              !id.contains("\\") else {
            return nil
        }
        return CurrentPointer(
            versionId: id,
            remoteVersion: normalizeRemoteVersion(pointer.remoteVersion),
            updatedAt: pointer.updatedAt
        )
    }

    private func writeCurrentPointer(versionId: String, remoteVersion: String?) throws {
        let pointer = CurrentPointer(
            versionId: versionId,
            remoteVersion: normalizeRemoteVersion(remoteVersion),
            updatedAt: ISO8601DateFormatter().string(from: Date())
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(pointer)
        try data.write(to: currentPointerFile, options: .atomic)
    }

    private func verifyVersionDirectory(_ dir: URL) -> ActiveBundle? {
        let manifestURL = dir.appendingPathComponent("manifest.json")
        guard let data = try? Data(contentsOf: manifestURL),
              let manifest = try? JSONDecoder().decode(BundleManifest.self, from: data),
              !manifest.versionId.isEmpty,
              let indexSha = manifest.files["/index.html"] else {
            return nil
        }
        for (assetPath, expectedHash) in manifest.files {
            guard !assetPath.isEmpty,
                  !assetPath.contains(".."),
                  !assetPath.contains("\\") else {
                return nil
            }
            let fileURL = safeResolveSubpath(baseDir: dir, assetPath: assetPath)
            guard let bytes = try? Data(contentsOf: fileURL),
                  sha256Hex(bytes) == expectedHash else {
                return nil
            }
        }
        let computed = buildVersionId(indexSha256: indexSha, files: manifest.files)
        guard computed == manifest.versionId else {
            return nil
        }
        return ActiveBundle(
            versionId: manifest.versionId,
            remoteVersion: normalizeRemoteVersion(manifest.remoteVersion),
            rootDir: dir,
            files: manifest.files
        )
    }

    private func pruneOldVersions(keeping keepId: String) {
        guard let entries = try? fileManager.contentsOfDirectory(
            at: versionsDir,
            includingPropertiesForKeys: nil,
            options: [.skipsHiddenFiles]
        ) else {
            return
        }
        for entry in entries where entry.lastPathComponent != keepId {
            try? fileManager.removeItem(at: entry)
        }
    }

    private func safeResolveSubpath(baseDir: URL, assetPath: String) -> URL {
        let trimmed = assetPath.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let relative = trimmed.isEmpty ? "index.html" : trimmed
        var cursor = baseDir
        for component in relative.split(separator: "/") where component != "." && component != ".." && !component.isEmpty {
            cursor.appendPathComponent(String(component), isDirectory: false)
        }
        return cursor
    }

    // MARK: - Network Requests

    private func hasNetworkPath() -> Bool {
        let monitor = NWPathMonitor()
        let sem = DispatchSemaphore(value: 0)
        var available = true
        let queue = DispatchQueue(label: "xyz.esahhk.nightcord.netcheck")
        monitor.pathUpdateHandler = { path in
            available = path.status == .satisfied
            sem.signal()
        }
        monitor.start(queue: queue)
        _ = sem.wait(timeout: .now() + .milliseconds(250))
        monitor.cancel()
        return available
    }

    private func fetchRemoteVersionManifest() throws -> String {
        let ts = Int64(Date().timeIntervalSince1970 * 1000.0)
        var lastError: Error = FetchError.invalidPayload

        for (index, baseURL) in Self.versionManifestURLs.enumerated() {
            let trimmed = baseURL.trimmingCharacters(in: CharacterSet(charactersIn: "?&"))
            let sep = trimmed.contains("?") ? "&" : "?"
            guard let url = URL(string: "\(trimmed)\(sep)_nc_ts=\(ts)&_nc_n=\(index)") else {
                continue
            }
            do {
                let data = try fetchBytes(
                    url: url,
                    allowedHosts: [Self.trustedHost, "raw.githubusercontent.com", "github.com"],
                    timeoutSeconds: 6.0,
                    maxBytes: Self.maxVersionManifestBytes,
                    rejectHTMLContentType: true,
                    acceptHeader: "application/json"
                )
                return try parseRemoteVersionJson(data)
            } catch let error {
                NSLog("[NightcordWebCache] version manifest fetch failed (%@): %@", baseURL, error.localizedDescription)
                lastError = error
            }
        }
        throw lastError
    }

    private func buildStaticGitHubFallbackURLs(for assetPath: String) -> [URL] {
        let clean = assetPath.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        guard clean.hasPrefix("/"),
              !clean.contains(".."),
              !clean.contains("\\") else {
            return []
        }
        var rawStrings: [String] = []
        if ["/favicon.svg", "/favicon-32x32.png", "/apple-touch-icon.png", "/k-avatar-512.png"].contains(clean) {
            rawStrings.append("\(Self.githubWebRawBase)/public\(clean)")
        } else if clean.hasPrefix("/assets/avatars/") {
            rawStrings.append("\(Self.githubWebRawBase)/public\(clean)")
            rawStrings.append("\(Self.githubWebRawBase)/src\(clean)")
        } else if clean.hasPrefix("/src/assets/") {
            rawStrings.append("\(Self.githubWebRawBase)\(clean)")
        }
        return rawStrings.compactMap { URL(string: $0) }
    }

    private func isHashedViteAssetPath(_ rawPath: String) -> Bool {
        let clean = rawPath.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        guard clean.hasPrefix("/assets/"),
              let range = clean.range(of: "-[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9]+$", options: .regularExpression) else {
            return false
        }
        return !range.isEmpty
    }

    private func buildCacheBustedLiveURL(baseURLString: String, assetPath: String, attemptIndex: Int) -> URL? {
        if isHashedViteAssetPath(assetPath) {
            return URL(string: baseURLString)
        }
        let ts = Int64(Date().timeIntervalSince1970 * 1000.0)
        let sep = baseURLString.contains("?") ? "&" : "?"
        return URL(string: "\(baseURLString)\(sep)_nc_ts=\(ts)&_nc_n=\(attemptIndex)")
    }

    private func fetchRemoteSiteAsset(_ path: String) throws -> Data {
        guard let url = buildCacheBustedLiveURL(baseURLString: "\(Self.trustedOrigin)\(path)", assetPath: path, attemptIndex: 0) else {
            throw FetchError.invalidPayload
        }
        let isHtmlEntry = path == "/" || path == "/index.html"
        do {
            return try fetchBytes(
                url: url,
                allowedHosts: [Self.trustedHost],
                timeoutSeconds: 15.0,
                maxBytes: Self.maxAssetBytes,
                rejectHTMLContentType: !isHtmlEntry
            )
        } catch let primaryError {
            let fallbacks = buildStaticGitHubFallbackURLs(for: path)
            for (idx, fbURL) in fallbacks.enumerated() {
                let bustedFallback = buildCacheBustedLiveURL(baseURLString: fbURL.absoluteString, assetPath: path, attemptIndex: idx + 1) ?? fbURL
                if let data = try? fetchBytes(
                    url: bustedFallback,
                    allowedHosts: ["raw.githubusercontent.com", "github.com"],
                    timeoutSeconds: 15.0,
                    maxBytes: Self.maxAssetBytes,
                    rejectHTMLContentType: !isHtmlEntry
                ),
                   (try? validateArtifact(assetPath: path, data: data)) != nil {
                    return data
                }
            }
            throw primaryError
        }
    }

    private func fetchBytes(
        url: URL,
        allowedHosts: Set<String>,
        timeoutSeconds: TimeInterval,
        maxBytes: Int,
        rejectHTMLContentType: Bool = false,
        acceptHeader: String? = nil
    ) throws -> Data {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeoutSeconds
        config.timeoutIntervalForResource = timeoutSeconds + 5.0
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let delegate = HostGuardedRedirectDelegate(allowedHosts: allowedHosts)
        let session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeoutSeconds)
        request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        if let accept = acceptHeader, !accept.isEmpty {
            request.setValue(accept, forHTTPHeaderField: "Accept")
        }

        let semaphore = DispatchSemaphore(value: 0)
        var resultData: Data?
        var resultResponse: URLResponse?
        var resultError: Error?

        let task = session.dataTask(with: request) { data, response, error in
            resultData = data
            resultResponse = response
            resultError = error
            semaphore.signal()
        }
        task.resume()
        if semaphore.wait(timeout: .now() + timeoutSeconds + 6.0) == .timedOut {
            task.cancel()
            throw FetchError.networkUnavailable
        }
        if let err = resultError {
            throw FetchError.transport(err)
        }
        guard let http = resultResponse as? HTTPURLResponse else {
            throw FetchError.invalidPayload
        }
        guard (200...299).contains(http.statusCode) else {
            throw FetchError.httpStatus(http.statusCode)
        }
        if rejectHTMLContentType,
           let ct = http.value(forHTTPHeaderField: "Content-Type")?.lowercased(),
           (ct.contains("text/html") || ct.contains("application/xhtml+xml")) {
            throw FetchError.invalidPayload
        }
        guard let body = resultData, body.count <= maxBytes else {
            throw FetchError.invalidPayload
        }
        return body
    }

    private func isLikelyNetworkError(_ error: Error) -> Bool {
        if case FetchError.networkUnavailable = error {
            return true
        }
        if case FetchError.transport(let inner) = error {
            let nsErr = inner as NSError
            let codes: Set<Int> = [
                NSURLErrorNotConnectedToInternet,
                NSURLErrorTimedOut,
                NSURLErrorCannotFindHost,
                NSURLErrorCannotConnectToHost,
                NSURLErrorNetworkConnectionLost,
                NSURLErrorDNSLookupFailed,
                NSURLErrorDataNotAllowed,
                NSURLErrorInternationalRoamingOff,
                NSURLErrorCallIsActive,
                NSURLErrorSecureConnectionFailed,
            ]
            return nsErr.domain == NSURLErrorDomain && codes.contains(nsErr.code)
        }
        return false
    }

    // MARK: - Parsers & Validators

    private func looksLikeHTMLPrefix(_ data: Data) -> Bool {
        let prefix = data.prefix(256)
        guard let head = String(data: prefix, encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() else {
            return false
        }
        return head.hasPrefix("<!doctype")
            || head.hasPrefix("<html")
            || head.hasPrefix("<head")
            || head.hasPrefix("<body")
    }

    private func parseRemoteVersionJson(_ data: Data) throws -> String {
        if looksLikeHTMLPrefix(data) {
            throw FetchError.invalidPayload
        }
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              obj["platforms"] == nil,
              let version = normalizeRemoteVersion(obj["version"] as? String) else {
            throw FetchError.invalidPayload
        }
        return version
    }

    private func normalizeRemoteVersion(_ raw: String?) -> String? {
        guard let raw else { return nil }
        let version = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !version.isEmpty,
              version.count <= 64,
              !version.contains(".."),
              !version.contains("/"),
              !version.contains("\\") else {
            return nil
        }
        for scalar in version.unicodeScalars {
            if scalar.value < 0x21 || scalar.value > 0x7E {
                return nil
            }
        }
        return version
    }

    private func validateArtifact(assetPath: String, data: Data) throws {
        guard !data.isEmpty else {
            throw FetchError.invalidPayload
        }
        if assetPath == "/index.html" || assetPath == "/" {
            guard let html = String(data: data, encoding: .utf8),
                  (html.contains("id=\"root\"") || html.contains("id='root'")),
                  html.range(of: "<script\\b", options: [.regularExpression, .caseInsensitive]) != nil else {
                throw FetchError.invalidPayload
            }
        } else {
            let lower = assetPath.lowercased()
            if isStaticAssetExtension(lower)
                || lower.hasSuffix(".mp3")
                || lower.hasSuffix(".wav")
                || lower.hasSuffix(".ogg")
                || lower.hasSuffix(".mp4")
                || lower.hasSuffix(".wasm") {
                if looksLikeHTMLPrefix(data) {
                    throw FetchError.invalidPayload
                }
            }
        }
    }

    private func extractAssetsFromHtml(_ html: String) -> [String] {
        var found = Set<String>(Self.corePaths)
        let pattern = "\\b(?:src|href|content)\\s*=\\s*[\"']([^\"']+)[\"']"
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return Array(found).sorted()
        }
        let nsRange = NSRange(html.startIndex..<html.endIndex, in: html)
        for match in regex.matches(in: html, options: [], range: nsRange) {
            guard match.numberOfRanges >= 2,
                  let range = Range(match.range(at: 1), in: html) else {
                continue
            }
            if let normalized = normalizeSameOriginPath(String(html[range])),
               normalized != "/",
               (normalized.hasPrefix("/assets/") || isStaticAssetExtension(normalized)) {
                found.insert(normalized)
            }
        }
        return Array(found).sorted()
    }

    private func resolveRelativeAssetPath(_ rawRef: String, sourcePath: String) -> String? {
        let trimmed = rawRef.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.hasPrefix("#"), !trimmed.hasPrefix("?") else {
            return nil
        }
        if trimmed.hasPrefix("/") || trimmed.contains("://") {
            return normalizeSameOriginPath(trimmed)
        }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("data:") || lower.hasPrefix("blob:") || lower.hasPrefix("javascript:") || lower.hasPrefix("mailto:") || lower.hasPrefix("http:") || lower.hasPrefix("https:") {
            return nil
        }
        if lower.contains("%2e") || lower.contains("\\") || lower.contains("%5c") {
            return nil
        }
        let cleanSource = sourcePath.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? "/assets/index.js"
        let cleanRef = trimmed.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first?.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        guard !cleanRef.isEmpty else { return nil }

        var stack = cleanSource.split(separator: "/").map(String.init)
        if !stack.isEmpty {
            stack.removeLast()
        }
        for seg in cleanRef.split(separator: "/").map(String.init) {
            if seg.isEmpty || seg == "." { continue }
            if seg == ".." {
                if stack.isEmpty {
                    return nil
                }
                stack.removeLast()
            } else {
                stack.append(seg)
            }
        }
        return normalizeSameOriginPath("/" + stack.joined(separator: "/"))
    }

    private func extractAssetsFromCode(_ code: String, sourcePath: String = "/assets/index.js") -> [String] {
        var found = Set<String>()
        let patterns: [(String, Bool)] = [
            ("[\"'`](/(?:assets|src/assets)/[A-Za-z0-9_./-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|mp3|wav|ogg|mp4|webm|wasm))[\"'`]", false),
            ("[\"'`](\\.\\.?/[A-Za-z0-9_./-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|mp3|wav|ogg|mp4|webm|wasm))[\"'`]", false),
            ("url\\(\\s*[\"']?([^)\"']+)[\"']?\\s*\\)", true),
        ]
        let nsRange = NSRange(code.startIndex..<code.endIndex, in: code)
        for (pat, caseInsensitive) in patterns {
            let opts: NSRegularExpression.Options = caseInsensitive ? [.caseInsensitive] : []
            guard let regex = try? NSRegularExpression(pattern: pat, options: opts) else {
                continue
            }
            for match in regex.matches(in: code, options: [], range: nsRange) {
                guard match.numberOfRanges >= 2,
                      let range = Range(match.range(at: 1), in: code) else {
                    continue
                }
                let candidate = String(code[range])
                if let normalized = resolveRelativeAssetPath(candidate, sourcePath: sourcePath),
                   isStaticAssetExtension(normalized) {
                    found.insert(normalized)
                }
            }
        }
        return Array(found).sorted()
    }

    private func normalizeSameOriginPath(_ rawRef: String) -> String? {
        let trimmed = rawRef.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !trimmed.hasPrefix("#"), !trimmed.hasPrefix("?") else {
            return nil
        }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("data:") || lower.hasPrefix("blob:") || lower.hasPrefix("javascript:") || lower.hasPrefix("mailto:") || lower.hasPrefix("http://") {
            return nil
        }
        if lower.contains("..") || lower.contains("%2e") || lower.contains("\\") || lower.contains("%5c") {
            return nil
        }
        guard let base = URL(string: Self.trustedOrigin + "/"),
              let resolved = URL(string: trimmed, relativeTo: base)?.absoluteURL else {
            return nil
        }
        guard resolved.scheme?.lowercased() == "https",
              resolved.host?.lowercased() == Self.trustedHost,
              (resolved.port == nil || resolved.port == 443) else {
            return nil
        }
        let path = resolved.path.isEmpty ? "/" : resolved.path
        if Self.isExcludedWebPath(path) || path.contains("..") || path.contains("\\") {
            return nil
        }
        return path
    }

    static func isExcludedWebPath(_ rawPath: String) -> Bool {
        let pathOnly = rawPath.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        let lower = pathOnly.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if lower.isEmpty {
            return true
        }
        if lower == "/api" || lower.hasPrefix("/api/")
            || lower == "/app" || lower.hasPrefix("/app/")
            || lower == "/admin" || lower.hasPrefix("/admin/")
            || lower == "/cdn-cgi" || lower.hasPrefix("/cdn-cgi/") {
            return true
        }
        let nonWebExts = [
            ".map", ".apk", ".aab", ".exe", ".msi", ".ipa", ".tar.gz", ".tgz",
            ".zip", ".dmg", ".deb", ".rpm", ".appimage", ".7z", ".pkg",
            ".tar", ".gz", ".bz2", ".xz", ".sig", ".asc"
        ]
        return nonWebExts.contains { lower.hasSuffix($0) }
    }

    private func isStaticAssetExtension(_ path: String) -> Bool {
        let lower = path.lowercased()
        let exts = [
            ".js", ".mjs", ".css", ".svg", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".json", ".txt", ".mp3", ".wav", ".ogg",
            ".mp4", ".webm", ".wasm",
        ]
        return exts.contains { lower.hasSuffix($0) }
    }

    private func computeDownloadPercent(completed: Int, total: Int) -> Int {
        let denom = max(1, total)
        let ratio = min(1.0, max(0.0, Double(completed) / Double(denom)))
        return min(85, Int(round(ratio * 85.0)))
    }

    private func computeVerifyPercent(completed: Int, total: Int) -> Int {
        let denom = max(1, total)
        let ratio = min(1.0, max(0.0, Double(completed) / Double(denom)))
        return min(100, 85 + Int(round(ratio * 15.0)))
    }

    private func buildVersionId(indexSha256: String, files: [String: String]) -> String {
        var payload = "index:\(indexSha256)\n"
        for key in files.keys.sorted() {
            payload += "\(key):\(files[key] ?? "")\n"
        }
        let digest = sha256Hex(Data(payload.utf8))
        return String(digest.prefix(16))
    }

    private func sha256Hex(_ data: Data) -> String {
        let digest = SHA256.hash(data: data)
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    static func mimeType(for assetPath: String) -> String {
        let lower = assetPath.lowercased()
        if lower.hasSuffix(".html") { return "text/html; charset=utf-8" }
        if lower.hasSuffix(".js") || lower.hasSuffix(".mjs") { return "application/javascript; charset=utf-8" }
        if lower.hasSuffix(".css") { return "text/css; charset=utf-8" }
        if lower.hasSuffix(".svg") { return "image/svg+xml" }
        if lower.hasSuffix(".png") { return "image/png" }
        if lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") { return "image/jpeg" }
        if lower.hasSuffix(".webp") { return "image/webp" }
        if lower.hasSuffix(".gif") { return "image/gif" }
        if lower.hasSuffix(".ico") { return "image/x-icon" }
        if lower.hasSuffix(".woff2") { return "font/woff2" }
        if lower.hasSuffix(".woff") { return "font/woff" }
        if lower.hasSuffix(".ttf") { return "font/ttf" }
        if lower.hasSuffix(".otf") { return "font/otf" }
        if lower.hasSuffix(".mp3") { return "audio/mpeg" }
        if lower.hasSuffix(".wav") { return "audio/wav" }
        if lower.hasSuffix(".ogg") { return "audio/ogg" }
        if lower.hasSuffix(".mp4") { return "video/mp4" }
        if lower.hasSuffix(".webm") { return "video/webm" }
        if lower.hasSuffix(".wasm") { return "application/wasm" }
        if lower.hasSuffix(".json") { return "application/json; charset=utf-8" }
        if lower.hasSuffix(".txt") { return "text/plain; charset=utf-8" }
        return "application/octet-stream"
    }

    static func adaptCssForLegacyWebKit(_ css: String) -> String {
        if css.isEmpty {
            return css
        }
        var out = unwrapCssAtLayers(css)
        out = out.replacingOccurrences(
            of: "(\\b[0-9]+(?:\\.[0-9]+)?)(?:dvh|svh|lvh)\\b",
            with: "$1vh",
            options: .regularExpression
        )
        return out
    }

    private static func unwrapCssAtLayers(_ css: String) -> String {
        let bytes = Array(css.utf8)
        let n = bytes.count
        var out: [UInt8] = []
        out.reserveCapacity(n)
        var layerBraceStack: [Bool] = []
        var i = 0
        var inSingle = false
        var inDouble = false
        var inComment = false
        let layerToken: [UInt8] = Array("@layer".utf8)

        while i < n {
            let b = bytes[i]
            if inComment {
                out.append(b)
                if b == 0x2A && i + 1 < n && bytes[i + 1] == 0x2F {
                    out.append(0x2F)
                    i += 2
                    inComment = false
                    continue
                }
                i += 1
                continue
            }
            if inSingle {
                out.append(b)
                if b == 0x5C && i + 1 < n {
                    out.append(bytes[i + 1])
                    i += 2
                    continue
                }
                if b == 0x27 {
                    inSingle = false
                }
                i += 1
                continue
            }
            if inDouble {
                out.append(b)
                if b == 0x5C && i + 1 < n {
                    out.append(bytes[i + 1])
                    i += 2
                    continue
                }
                if b == 0x22 {
                    inDouble = false
                }
                i += 1
                continue
            }
            if b == 0x2F && i + 1 < n && bytes[i + 1] == 0x2A {
                inComment = true
                out.append(0x2F)
                out.append(0x2A)
                i += 2
                continue
            }
            if b == 0x27 {
                inSingle = true
                out.append(b)
                i += 1
                continue
            }
            if b == 0x22 {
                inDouble = true
                out.append(b)
                i += 1
                continue
            }
            if b == 0x40 && i + 6 <= n {
                var matched = true
                for k in 0..<6 {
                    let ch = bytes[i + k]
                    let lower = (ch >= 0x41 && ch <= 0x5A) ? (ch + 32) : ch
                    if lower != layerToken[k] {
                        matched = false
                        break
                    }
                }
                if matched {
                    let next = i + 6 < n ? bytes[i + 6] : 0
                    let isWs = next == 0x20 || next == 0x09 || next == 0x0A || next == 0x0D || next == 0x0C
                    if isWs || next == 0x7B {
                        var j = i + 6
                        while j < n {
                            let jb = bytes[j]
                            if jb == 0x7B {
                                layerBraceStack.append(true)
                                i = j + 1
                                break
                            }
                            if jb == 0x3B {
                                i = j + 1
                                break
                            }
                            j += 1
                        }
                        if j < n && (bytes[j] == 0x7B || bytes[j] == 0x3B) {
                            continue
                        }
                    }
                }
            }
            if b == 0x7B {
                layerBraceStack.append(false)
                out.append(b)
                i += 1
                continue
            }
            if b == 0x7D {
                if let wasLayer = layerBraceStack.popLast(), wasLayer {
                    i += 1
                    continue
                }
                out.append(b)
                i += 1
                continue
            }
            out.append(b)
            i += 1
        }
        return String(decoding: out, as: UTF8.self)
    }
}

final class NightcordLoopbackServer {

    private static let preferredPort: UInt16 = 25250
    private static let maxHeaderBytes = 32 * 1024
    private static let maxReqBodyBytes = 2 * 1024 * 1024
    private static let maxApiRespBytes = 4 * 1024 * 1024

    private final class HostGuardedApiRedirectDelegate: NSObject, URLSessionTaskDelegate {
        private var redirectCount = 0

        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            redirectCount += 1
            guard redirectCount <= 3,
                  let target = request.url,
                  target.scheme?.lowercased() == "https",
                  target.host?.lowercased() == NightcordWebCacheManager.trustedHost,
                  (target.port == nil || target.port == 443) else {
                completionHandler(nil)
                return
            }
            completionHandler(request)
        }
    }

    private let cacheManager: NightcordWebCacheManager
    private let extraReadOnlyProxyPaths: Set<String>
    private let stateLock = NSLock()
    private var listenFd: Int32 = -1
    private var boundPort: UInt16 = 0
    private let acceptQueue = DispatchQueue(label: "xyz.esahhk.nightcord.loopback.accept")
    private let workerQueue = DispatchQueue(label: "xyz.esahhk.nightcord.loopback.worker", attributes: .concurrent)

    var port: UInt16 {
        stateLock.lock()
        defer { stateLock.unlock() }
        return boundPort
    }

    init(cacheManager: NightcordWebCacheManager, extraReadOnlyProxyPaths: Set<String> = []) {
        self.cacheManager = cacheManager
        self.extraReadOnlyProxyPaths = extraReadOnlyProxyPaths
    }

    deinit {
        stop()
    }

    @discardableResult
    func ensureRunning() -> UInt16 {
        stateLock.lock()
        if listenFd >= 0 && boundPort > 0 {
            let existing = boundPort
            stateLock.unlock()
            return existing
        }
        stateLock.unlock()

        if let startedPort = bindAndListen(port: Self.preferredPort) ?? bindAndListen(port: 0) {
            return startedPort
        }
        return 0
    }

    func stop() {
        stateLock.lock()
        let fd = listenFd
        listenFd = -1
        boundPort = 0
        stateLock.unlock()
        if fd >= 0 {
            Darwin.close(fd)
        }
    }

    private func bindAndListen(port candidatePort: UInt16) -> UInt16? {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else {
            return nil
        }

        var reuse: Int32 = 1
        Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var noSigPipe: Int32 = 1
        Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = candidatePort.bigEndian
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))

        let bindResult = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                Darwin.bind(fd, sockPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindResult == 0, Darwin.listen(fd, 64) == 0 else {
            Darwin.close(fd)
            return nil
        }

        var assignedAddr = sockaddr_in()
        var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let nameResult = withUnsafeMutablePointer(to: &assignedAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                Darwin.getsockname(fd, sockPtr, &addrLen)
            }
        }
        let actualPort = (nameResult == 0) ? UInt16(bigEndian: assignedAddr.sin_port) : candidatePort
        guard actualPort > 0 else {
            Darwin.close(fd)
            return nil
        }

        stateLock.lock()
        listenFd = fd
        boundPort = actualPort
        stateLock.unlock()

        acceptQueue.async { [weak self] in
            self?.acceptLoop(listenFd: fd)
        }
        return actualPort
    }

    private func acceptLoop(listenFd: Int32) {
        while true {
            var clientAddr = sockaddr_in()
            var clientLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFd = withUnsafeMutablePointer(to: &clientAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                    Darwin.accept(listenFd, sockPtr, &clientLen)
                }
            }
            if clientFd < 0 {
                if errno == EINTR {
                    continue
                }
                break
            }
            var noSigPipe: Int32 = 1
            Darwin.setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
            var timeout = timeval(tv_sec: 10, tv_usec: 0)
            Darwin.setsockopt(clientFd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
            Darwin.setsockopt(clientFd, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
            workerQueue.async { [weak self] in
                self?.handleConnection(clientFd: clientFd)
            }
        }
    }

    private func handleConnection(clientFd: Int32) {
        defer { Darwin.close(clientFd) }

        var rawBuffer = Data()
        var temp = [UInt8](repeating: 0, count: 8192)
        var headerEndRange: Range<Data.Index>?

        while rawBuffer.count < Self.maxHeaderBytes {
            let bytesRead = Darwin.read(clientFd, &temp, temp.count)
            if bytesRead <= 0 {
                return
            }
            rawBuffer.append(contentsOf: temp[0..<bytesRead])
            if let range = rawBuffer.range(of: Data("\r\n\r\n".utf8)) {
                headerEndRange = range
                break
            }
        }

        guard let hdrEnd = headerEndRange else {
            writeResponse(clientFd: clientFd, status: 431, reason: "Request Header Fields Too Large", contentType: "text/plain", body: Data("Headers too large".utf8), headOnly: false)
            return
        }

        guard let headerString = String(data: rawBuffer[..<hdrEnd.lowerBound], encoding: .utf8) else {
            writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Bad Request".utf8), headOnly: false)
            return
        }

        let lines = headerString.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else {
            writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Bad Request".utf8), headOnly: false)
            return
        }
        let reqParts = requestLine.split(separator: " ", omittingEmptySubsequences: true)
        guard reqParts.count >= 2 else {
            writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Bad Request".utf8), headOnly: false)
            return
        }

        let method = reqParts[0].uppercased()
        let target = String(reqParts[1])
        guard target.hasPrefix("/") else {
            writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Bad Request".utf8), headOnly: false)
            return
        }

        var contentLength = 0
        var isChunked = false
        var reqHeaders: [String: String] = [:]
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let key = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                switch key {
                case "content-length":
                    contentLength = max(0, Int(value) ?? 0)
                case "transfer-encoding":
                    if value.lowercased().contains("chunked") {
                        isChunked = true
                    }
                case "content-type":
                    reqHeaders["Content-Type"] = value
                case "accept":
                    reqHeaders["Accept"] = value
                case "accept-language":
                    reqHeaders["Accept-Language"] = value
                case "user-agent":
                    reqHeaders["User-Agent"] = value
                case "cookie":
                    reqHeaders["Cookie"] = value
                case "authorization":
                    reqHeaders["Authorization"] = value
                case "origin":
                    let lower = value.lowercased()
                    if !lower.hasPrefix("http://127.0.0.1") && !lower.hasPrefix("http://localhost") {
                        reqHeaders["Origin"] = value
                    }
                case "referer":
                    let lower = value.lowercased()
                    if !lower.hasPrefix("http://127.0.0.1") && !lower.hasPrefix("http://localhost") {
                        reqHeaders["Referer"] = value
                    }
                default:
                    break
                }
            }
        }

        if isChunked {
            writeResponse(clientFd: clientFd, status: 501, reason: "Not Implemented", contentType: "text/plain", body: Data("Chunked request body not supported".utf8), headOnly: false)
            return
        }

        if contentLength > Self.maxReqBodyBytes {
            writeResponse(clientFd: clientFd, status: 413, reason: "Payload Too Large", contentType: "text/plain", body: Data("Payload Too Large".utf8), headOnly: false)
            return
        }

        var bodyData = Data(rawBuffer[hdrEnd.upperBound...])
        while bodyData.count < contentLength {
            let needed = min(temp.count, contentLength - bodyData.count)
            let bytesRead = Darwin.read(clientFd, &temp, needed)
            if bytesRead <= 0 {
                writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Incomplete body".utf8), headOnly: false)
                return
            }
            bodyData.append(contentsOf: temp[0..<bytesRead])
        }
        if bodyData.count > contentLength {
            bodyData = bodyData.prefix(contentLength)
        }

        let pathOnly = target.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? "/"
        if pathOnly == "/api" || pathOnly.hasPrefix("/api/")
            || ((pathOnly == "/version.json" || extraReadOnlyProxyPaths.contains(pathOnly)) && (method == "GET" || method == "HEAD")) {
            proxyApiRequest(clientFd: clientFd, method: method, target: target, headers: reqHeaders, body: bodyData)
            return
        }

        guard method == "GET" || method == "HEAD" else {
            writeResponse(clientFd: clientFd, status: 405, reason: "Method Not Allowed", contentType: "text/plain", body: Data("Method Not Allowed".utf8), headOnly: false)
            return
        }

        if let (bytes, mimeType) = cacheManager.resolveCachedFile(forRequestPath: pathOnly) {
            writeResponse(clientFd: clientFd, status: 200, reason: "OK", contentType: mimeType, body: bytes, headOnly: method == "HEAD")
        } else {
            writeResponse(clientFd: clientFd, status: 404, reason: "Not Found", contentType: "text/plain", body: Data("Not Found".utf8), headOnly: method == "HEAD")
        }
    }

    private func sanitizeHeaderValue(_ raw: String) -> String {
        raw.filter { $0 != "\r" && $0 != "\n" }
    }

    private func proxyApiRequest(clientFd: Int32, method: String, target: String, headers: [String: String], body: Data) {
        let allowedMethods: Set<String> = ["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"]
        guard allowedMethods.contains(method) else {
            writeResponse(clientFd: clientFd, status: 405, reason: "Method Not Allowed", contentType: "text/plain", body: Data("Method Not Allowed".utf8), headOnly: false)
            return
        }
        guard let upstreamURL = URL(string: NightcordWebCacheManager.trustedOrigin + target) else {
            writeResponse(clientFd: clientFd, status: 400, reason: "Bad Request", contentType: "text/plain", body: Data("Invalid API URL".utf8), headOnly: false)
            return
        }

        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 6.0
        config.timeoutIntervalForResource = 12.0
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let redirectDelegate = HostGuardedApiRedirectDelegate()
        let session = URLSession(configuration: config, delegate: redirectDelegate, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        var req = URLRequest(url: upstreamURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10.0)
        req.httpMethod = method
        req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        for (key, value) in headers where !value.isEmpty {
            req.setValue(value, forHTTPHeaderField: key)
        }
        if !body.isEmpty {
            req.httpBody = body
        }

        let sem = DispatchSemaphore(value: 0)
        var respData: Data?
        var respObj: URLResponse?
        var respErr: Error?
        let task = session.dataTask(with: req) { data, response, error in
            respData = data
            respObj = response
            respErr = error
            sem.signal()
        }
        task.resume()
        if sem.wait(timeout: .now() + 12.0) == .timedOut {
            task.cancel()
            NSLog("[NightcordLoopback] /api proxy timed out (%@)", target)
            writeResponse(clientFd: clientFd, status: 503, reason: "Service Unavailable", contentType: "application/json; charset=utf-8", body: Data("{\"offline\":true}".utf8), headOnly: method == "HEAD")
            return
        }
        if let err = respErr {
            NSLog("[NightcordLoopback] /api proxy error (%@): %@", target, err.localizedDescription)
            writeResponse(clientFd: clientFd, status: 503, reason: "Service Unavailable", contentType: "application/json; charset=utf-8", body: Data("{\"offline\":true}".utf8), headOnly: method == "HEAD")
            return
        }
        guard let httpResp = respObj as? HTTPURLResponse else {
            NSLog("[NightcordLoopback] /api proxy non-HTTP response (%@)", target)
            writeResponse(clientFd: clientFd, status: 503, reason: "Service Unavailable", contentType: "application/json; charset=utf-8", body: Data("{\"offline\":true}".utf8), headOnly: method == "HEAD")
            return
        }

        let safeReason = sanitizeHeaderValue(HTTPURLResponse.localizedString(forStatusCode: httpResp.statusCode))
        let reason = safeReason.isEmpty ? "OK" : safeReason
        let safeCt = sanitizeHeaderValue(httpResp.value(forHTTPHeaderField: "Content-Type") ?? "application/json; charset=utf-8")
        let forwardNames: Set<String> = [
            "cache-control",
            "set-cookie",
            "vary",
            "etag",
            "location",
            "content-disposition",
            "access-control-allow-origin",
            "access-control-allow-methods",
            "access-control-allow-headers",
            "access-control-allow-credentials",
        ]
        var extraHeaders: [(String, String)] = []
        for (rawKey, rawVal) in httpResp.allHeaderFields {
            guard let keyStr = rawKey as? String,
                  let valStr = rawVal as? String,
                  forwardNames.contains(keyStr.lowercased()) else {
                continue
            }
            let safeKey = sanitizeHeaderValue(keyStr)
            let safeVal = sanitizeHeaderValue(valStr)
            if !safeKey.isEmpty && !safeVal.isEmpty {
                extraHeaders.append((safeKey, safeVal))
            }
        }
        let outBody = (respData ?? Data()).prefix(Self.maxApiRespBytes)
        writeResponse(
            clientFd: clientFd,
            status: httpResp.statusCode,
            reason: reason,
            contentType: safeCt.isEmpty ? "application/json; charset=utf-8" : safeCt,
            extraHeaders: extraHeaders,
            localCacheHeaders: false,
            body: Data(outBody),
            headOnly: method == "HEAD"
        )
    }

    private func writeResponse(
        clientFd: Int32,
        status: Int,
        reason: String,
        contentType: String,
        extraHeaders: [(String, String)] = [],
        localCacheHeaders: Bool = true,
        body: Data,
        headOnly: Bool
    ) {
        var header = "HTTP/1.1 \(status) \(reason)\r\n" +
            "Content-Type: \(contentType)\r\n" +
            "Content-Length: \(body.count)\r\n" +
            "X-Content-Type-Options: nosniff\r\n"
        if localCacheHeaders {
            header += "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Expires: 0\r\n" +
                "X-Nightcord-Cache: verified-local\r\n"
        }
        for (name, value) in extraHeaders {
            header += "\(sanitizeHeaderValue(name)): \(sanitizeHeaderValue(value))\r\n"
        }
        header += "Connection: close\r\n\r\n"
        writeAll(fd: clientFd, data: Data(header.utf8))
        if !headOnly && !body.isEmpty {
            writeAll(fd: clientFd, data: body)
        }
    }

    private func writeAll(fd: Int32, data: Data) {
        data.withUnsafeBytes { rawPtr in
            guard let base = rawPtr.baseAddress else { return }
            var offset = 0
            while offset < data.count {
                let sent = Darwin.write(fd, base.advanced(by: offset), data.count - offset)
                if sent <= 0 {
                    break
                }
                offset += sent
            }
        }
    }
}

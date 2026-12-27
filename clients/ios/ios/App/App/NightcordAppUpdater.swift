import Foundation
import os.log

final class NightcordAppUpdater {

    static let downloadSiteHost = "download.esahhk.xyz"
    static let downloadSiteOrigin = "https://download.esahhk.xyz"
    static let officialAppUpdateManifestURL = "https://nightcord.esahhk.xyz/app/update.json"
    static let officialAppVersionManifestURL = "https://nightcord.esahhk.xyz/app/version.json"
    static let officialAppCatalogURL = "https://nightcord.esahhk.xyz/app/releases/catalog.json"
    static let appUpdateManifestURL = "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json"
    static let manifestCandidateURLs = [
        officialAppUpdateManifestURL,
        officialAppVersionManifestURL,
        officialAppCatalogURL,
        appUpdateManifestURL,
    ]
    private static let maxManifestBytes = 512 * 1024
    private static let logger = OSLog(subsystem: "xyz.esahhk.nightcord", category: "AppUpdater")

    private static let allowedUpdateHosts: Set<String> = [
        "download.esahhk.xyz",
        "nightcord.esahhk.xyz",
        "raw.githubusercontent.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    ]

    enum Status {
        case upToDate
        case optionalUpdate
        case forcedUpdate
        case checkFailedContinue
    }

    struct UpdateCheckResult {
        let status: Status
        let updateAvailable: Bool
        let mandatory: Bool
        let currentVersion: String
        let latestVersion: String
        let minimumVersion: String
        let changelog: String
        let actionURL: URL?
        let errorMessage: String
    }

    struct Semver: Comparable {
        let major: Int
        let minor: Int
        let patch: Int
        let prerelease: [String]

        static func parse(_ raw: String) -> Semver? {
            var trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.lowercased().hasPrefix("v") {
                trimmed.removeFirst()
            }
            if let plusIdx = trimmed.firstIndex(of: "+") {
                trimmed = String(trimmed[..<plusIdx])
            }
            let corePart: String
            let preParts: [String]
            if let dashIdx = trimmed.firstIndex(of: "-") {
                corePart = String(trimmed[..<dashIdx])
                let preRaw = String(trimmed[trimmed.index(after: dashIdx)...])
                if preRaw.isEmpty { return nil }
                preParts = preRaw.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
            } else {
                corePart = trimmed
                preParts = []
            }
            let nums = corePart.split(separator: ".", omittingEmptySubsequences: false)
            guard nums.count == 3,
                  let maj = Int(nums[0]),
                  let min = Int(nums[1]),
                  let pat = Int(nums[2]),
                  maj >= 0, min >= 0, pat >= 0 else {
                return nil
            }
            return Semver(major: maj, minor: min, patch: pat, prerelease: preParts)
        }

        static func < (lhs: Semver, rhs: Semver) -> Bool {
            if lhs.major != rhs.major { return lhs.major < rhs.major }
            if lhs.minor != rhs.minor { return lhs.minor < rhs.minor }
            if lhs.patch != rhs.patch { return lhs.patch < rhs.patch }

            if lhs.prerelease.isEmpty && rhs.prerelease.isEmpty { return false }
            if lhs.prerelease.isEmpty { return false }
            if rhs.prerelease.isEmpty { return true }

            let count = max(lhs.prerelease.count, rhs.prerelease.count)
            for idx in 0..<count {
                if idx >= lhs.prerelease.count { return true }
                if idx >= rhs.prerelease.count { return false }
                let a = lhs.prerelease[idx]
                let b = rhs.prerelease[idx]
                if a == b { continue }
                if let na = Int(a), let nb = Int(b) {
                    return na < nb
                }
                if Int(a) != nil { return true }
                if Int(b) != nil { return false }
                return a < b
            }
            return false
        }
    }

    static func installedAppVersion() -> String {
        if let ver = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String {
            let trimmed = ver.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                return trimmed
            }
        }
        return "2.7.0"
    }

    static func isTrustedUpdateURL(_ url: URL, allowAppleStore: Bool) -> Bool {
        guard url.scheme?.lowercased() == "https",
              url.user == nil,
              url.password == nil,
              url.port == nil || url.port == 443,
              let host = url.host?.lowercased() else {
            return false
        }
        if allowAppleStore && host == "apps.apple.com" {
            return true
        }
        return allowedUpdateHosts.contains(host)
    }

    static func looksLikeHTMLPayload(_ data: Data, contentType: String? = nil) -> Bool {
        if let ct = contentType?.lowercased(),
           ct.contains("text/html") || ct.contains("application/xhtml+xml") {
            return true
        }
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
            || head.hasPrefix("<?xml")
    }

    private let session: URLSession

    init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 8.0
        config.timeoutIntervalForResource = 15.0
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        self.session = URLSession(configuration: config)
    }

    func checkOnceOnLaunch(completion: @escaping (UpdateCheckResult) -> Void) {
        let currentVersion = Self.installedAppVersion()
        attemptManifestFetch(at: 0, retryAttempt: 0, errors: [], currentVersion: currentVersion, completion: completion)
    }

    private func attemptManifestFetch(
        at index: Int,
        retryAttempt: Int,
        errors: [String],
        currentVersion: String,
        completion: @escaping (UpdateCheckResult) -> Void
    ) {
        guard index < Self.manifestCandidateURLs.count else {
            let combined = errors.joined(separator: " | ")
            os_log("APP_UPDATE_CHECK_FAILED: %{public}@", log: Self.logger, type: .error, combined)
            completion(Self.continueResult(currentVersion: currentVersion, error: combined))
            return
        }

        let base = Self.manifestCandidateURLs[index]
        let ts = Int64(Date().timeIntervalSince1970 * 1000.0)
        guard let manifestURL = URL(string: "\(base)?_nc_ts=\(ts)&_nc_n=\(index)_\(retryAttempt)") else {
            var nextErrors = errors
            nextErrors.append("\(base): Invalid URL")
            attemptManifestFetch(at: index + 1, retryAttempt: 0, errors: nextErrors, currentVersion: currentVersion, completion: completion)
            return
        }

        var request = URLRequest(url: manifestURL)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        request.setValue("no-cache", forHTTPHeaderField: "Pragma")
        request.setValue("NightcordIosUpdater/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        let task = session.dataTask(with: request) { [weak self] data, response, error in
            guard let self else { return }
            if let error {
                if retryAttempt == 0 {
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.25) {
                        self.attemptManifestFetch(at: index, retryAttempt: 1, errors: errors, currentVersion: currentVersion, completion: completion)
                    }
                    return
                }
                var nextErrors = errors
                nextErrors.append("\(base): \(error.localizedDescription)")
                self.attemptManifestFetch(at: index + 1, retryAttempt: 0, errors: nextErrors, currentVersion: currentVersion, completion: completion)
                return
            }
            guard let httpResp = response as? HTTPURLResponse,
                  (200...299).contains(httpResp.statusCode),
                  let data,
                  !data.isEmpty,
                  data.count <= Self.maxManifestBytes else {
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                if retryAttempt == 0 && (status >= 500 || status == 0) {
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.25) {
                        self.attemptManifestFetch(at: index, retryAttempt: 1, errors: errors, currentVersion: currentVersion, completion: completion)
                    }
                    return
                }
                var nextErrors = errors
                nextErrors.append("\(base): HTTP \(status)")
                self.attemptManifestFetch(at: index + 1, retryAttempt: 0, errors: nextErrors, currentVersion: currentVersion, completion: completion)
                return
            }
            let contentType = httpResp.value(forHTTPHeaderField: "Content-Type")
            if Self.looksLikeHTMLPayload(data, contentType: contentType) {
                var nextErrors = errors
                nextErrors.append("\(base): HTML fallback instead of JSON")
                self.attemptManifestFetch(at: index + 1, retryAttempt: 0, errors: nextErrors, currentVersion: currentVersion, completion: completion)
                return
            }

            let evaluated = Self.evaluateManifestData(data, currentVersion: currentVersion)
            if evaluated.status == .checkFailedContinue {
                var nextErrors = errors
                nextErrors.append("\(base): \(evaluated.errorMessage)")
                self.attemptManifestFetch(at: index + 1, retryAttempt: 0, errors: nextErrors, currentVersion: currentVersion, completion: completion)
                return
            }

            if index > 0 {
                os_log(
                    "APP_UPDATE_FALLBACK_USED: resolved via %{public}@ after %{public}@",
                    log: Self.logger,
                    type: .info,
                    base,
                    errors.joined(separator: " | ")
                )
            }
            completion(evaluated)
        }
        task.resume()
    }

    private static func buildEncodedReleaseURL(prefix: String, version: String, fileName: String) -> String {
        var cleanVer = version.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleanVer.lowercased().hasPrefix("v") {
            cleanVer.removeFirst()
        }
        let cleanFile = (fileName.trimmingCharacters(in: .whitespacesAndNewlines) as NSString).lastPathComponent
        guard !cleanVer.isEmpty,
              !cleanFile.isEmpty,
              !cleanVer.contains(".."),
              !cleanFile.contains(".."),
              let encVer = cleanVer.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed),
              let encFile = cleanFile.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) else {
            return ""
        }
        let base = prefix.hasSuffix("/") ? String(prefix.dropLast()) : prefix
        return "\(base)/\(encVer)/\(encFile)"
    }

    static func isIosArtifact(_ raw: String) -> Bool {
        let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .split(separator: "?", maxSplits: 1).first.map(String.init) ?? ""
        let l = lower.lowercased()
        if l.isEmpty { return true }
        if l.hasSuffix(".apk") || l.hasSuffix(".exe") || l.hasSuffix(".msi")
            || l.hasSuffix(".tar.gz") || l.hasSuffix(".tgz") || l.hasSuffix(".dmg")
            || l.hasSuffix(".deb") || l.hasSuffix(".rpm") || l.hasSuffix(".appimage") {
            return false
        }
        return !l.contains(".") || l.hasSuffix(".ipa")
    }

    private static func extractManifestFromCatalog(_ root: [String: Any]) -> (manifest: [String: Any], officialRelPath: String?)? {
        guard let releases = root["releases"] as? [[String: Any]], !releases.isEmpty else {
            return nil
        }
        let latestTag = (root["latestVersion"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let selected = releases.first { rel in
            !latestTag.isEmpty && (rel["version"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) == latestTag
        } ?? releases[0]

        guard let manifest = selected["manifest"] as? [String: Any] else {
            return nil
        }
        var officialRelPath: String?
        if let assets = selected["assets"] as? [[String: Any]] {
            let matched = assets.first { ($0["platform"] as? String) == "ios" && ($0["isPrimary"] as? Bool) == true }
                ?? assets.first { ($0["platform"] as? String) == "ios" }
            if let path = (matched?["path"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
               path.hasPrefix("/app/releases/"),
               !path.contains("..") {
                officialRelPath = path
            }
        }
        return (manifest, officialRelPath)
    }

    static func evaluateManifestData(_ data: Data, currentVersion: String) -> UpdateCheckResult {
        if looksLikeHTMLPayload(data) {
            return continueResult(currentVersion: currentVersion, error: "Expected JSON manifest, received HTML fallback")
        }
        guard let currentSemver = Semver.parse(currentVersion) else {
            return continueResult(currentVersion: currentVersion, error: "Invalid installed CFBundleShortVersionString")
        }
        guard let parsed = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return continueResult(currentVersion: currentVersion, error: "Malformed update.json payload")
        }

        var manifestRoot = parsed
        var catalogRelPath: String?
        if manifestRoot["platforms"] == nil, let catalog = extractManifestFromCatalog(manifestRoot) {
            manifestRoot = catalog.manifest
            catalogRelPath = catalog.officialRelPath
        }

        guard let platforms = manifestRoot["platforms"] as? [String: Any],
              let ios = platforms["ios"] as? [String: Any] else {
            return continueResult(currentVersion: currentVersion, error: "Malformed update.json platforms.ios")
        }

        let latestRaw = (ios["latestVersion"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard let latestSemver = Semver.parse(latestRaw) else {
            return continueResult(currentVersion: currentVersion, error: "Invalid iOS latestVersion")
        }

        let minRawCandidate = (ios["minimumVersion"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let minRaw = minRawCandidate.isEmpty ? "0.0.0" : minRawCandidate
        guard let minimumSemver = Semver.parse(minRaw) else {
            return continueResult(currentVersion: currentVersion, error: "Invalid iOS minimumVersion")
        }

        let hasNewer = latestSemver > currentSemver
        let belowMinimum = currentSemver < minimumSemver
        if !hasNewer && !belowMinimum {
            return UpdateCheckResult(
                status: .upToDate,
                updateAvailable: false,
                mandatory: false,
                currentVersion: currentVersion,
                latestVersion: latestRaw,
                minimumVersion: minRaw,
                changelog: "",
                actionURL: nil,
                errorMessage: ""
            )
        }

        let forceFlag = (ios["forceUpdate"] as? Bool) ?? false
        let mandatory = forceFlag || belowMinimum
        let changelog = (ios["changelog"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let rawFileName = (ios["fileName"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !rawFileName.isEmpty && !isIosArtifact(rawFileName) {
            return continueResult(currentVersion: currentVersion, error: "Mismatched non-iOS installer artifact")
        }
        let fileName = rawFileName.isEmpty ? "Nightcord-v\(latestRaw)-ios.ipa" : rawFileName

        var candidateStrings: [String] = [ios["appStoreUrl"] as? String ?? ""]
        if let relPath = catalogRelPath {
            candidateStrings.append("\(downloadSiteOrigin)\(relPath)")
        }
        candidateStrings.append(buildEncodedReleaseURL(prefix: "\(downloadSiteOrigin)/app/releases", version: latestRaw, fileName: fileName))
        candidateStrings.append(ios["downloadUrl"] as? String ?? "")
        candidateStrings.append(ios["releaseUrl"] as? String ?? "")

        var pickedURL: URL?
        for raw in candidateStrings {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty,
                  let candidate = URL(string: trimmed),
                  isTrustedUpdateURL(candidate, allowAppleStore: true),
                  candidate.host?.lowercased() == "apps.apple.com" || isIosArtifact(trimmed) else {
                continue
            }
            pickedURL = candidate
            break
        }

        guard let actionURL = pickedURL else {
            return continueResult(currentVersion: currentVersion, error: "No trusted HTTPS update URL for iOS")
        }

        return UpdateCheckResult(
            status: mandatory ? .forcedUpdate : .optionalUpdate,
            updateAvailable: true,
            mandatory: mandatory,
            currentVersion: currentVersion,
            latestVersion: latestRaw,
            minimumVersion: minRaw,
            changelog: changelog,
            actionURL: actionURL,
            errorMessage: ""
        )
    }

    private static func continueResult(currentVersion: String, error: String) -> UpdateCheckResult {
        return UpdateCheckResult(
            status: .checkFailedContinue,
            updateAvailable: false,
            mandatory: false,
            currentVersion: currentVersion,
            latestVersion: "",
            minimumVersion: "",
            changelog: "",
            actionURL: nil,
            errorMessage: error
        )
    }
}

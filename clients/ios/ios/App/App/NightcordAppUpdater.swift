import Foundation
import os.log

final class NightcordAppUpdater {

    static let appUpdateManifestURL = "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json"
    private static let maxManifestBytes = 128 * 1024
    private static let logger = OSLog(subsystem: "xyz.esahhk.nightcord", category: "AppUpdater")

    private static let allowedGitHubHosts: Set<String> = [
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
        return allowedGitHubHosts.contains(host)
    }

    private let session: URLSession

    init() {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 6.0
        config.timeoutIntervalForResource = 10.0
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.urlCache = nil
        self.session = URLSession(configuration: config)
    }

    func checkOnceOnLaunch(completion: @escaping (UpdateCheckResult) -> Void) {
        let currentVersion = Self.installedAppVersion()
        let ts = Int64(Date().timeIntervalSince1970 * 1000.0)
        guard let manifestURL = URL(string: "\(Self.appUpdateManifestURL)?_nc_ts=\(ts)") else {
            completion(Self.continueResult(currentVersion: currentVersion, error: "Invalid update.json URL"))
            return
        }

        var request = URLRequest(url: manifestURL)
        request.httpMethod = "GET"
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        request.setValue("NightcordIosUpdater/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        let task = session.dataTask(with: request) { data, response, error in
            if let error {
                os_log("APP_UPDATE_CHECK_FAILED: %{public}@", log: Self.logger, type: .error, error.localizedDescription)
                completion(Self.continueResult(currentVersion: currentVersion, error: error.localizedDescription))
                return
            }
            guard let httpResp = response as? HTTPURLResponse,
                  (200...299).contains(httpResp.statusCode),
                  let data,
                  !data.isEmpty,
                  data.count <= Self.maxManifestBytes else {
                let status = (response as? HTTPURLResponse)?.statusCode ?? 0
                os_log("APP_UPDATE_CHECK_FAILED: HTTP %d", log: Self.logger, type: .error, status)
                completion(Self.continueResult(currentVersion: currentVersion, error: "HTTP \(status)"))
                return
            }

            let evaluated = Self.evaluateManifestData(data, currentVersion: currentVersion)
            if evaluated.status == .checkFailedContinue && !evaluated.errorMessage.isEmpty {
                os_log("APP_UPDATE_INVALID_MANIFEST: %{public}@", log: Self.logger, type: .error, evaluated.errorMessage)
            }
            completion(evaluated)
        }
        task.resume()
    }

    static func evaluateManifestData(_ data: Data, currentVersion: String) -> UpdateCheckResult {
        guard let currentSemver = Semver.parse(currentVersion) else {
            return continueResult(currentVersion: currentVersion, error: "Invalid installed CFBundleShortVersionString")
        }
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let platforms = root["platforms"] as? [String: Any],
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

        let candidateStrings = [
            ios["appStoreUrl"] as? String ?? "",
            ios["releaseUrl"] as? String ?? "",
            ios["downloadUrl"] as? String ?? "",
        ]
        var pickedURL: URL?
        for raw in candidateStrings {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty,
                  let candidate = URL(string: trimmed),
                  isTrustedUpdateURL(candidate, allowAppleStore: true) else {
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

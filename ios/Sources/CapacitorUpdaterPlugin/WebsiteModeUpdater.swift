/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import CryptoKit
import Foundation

/// Website mode (Capgo Website Live plan): the deployed static website is the source of truth.
/// Capgo only answers whether the app may update and from which URL; files are fetched directly
/// from the website. No channels, stats, encryption or checksum signatures are involved.
final class WebsiteModeUpdater {
    static let defaultWebsiteLiveUrl = "https://plugin.capgo.app/website_live"
    static let versionPrefix = "web-"
    static let maxAssetCount = 1000
    static let maxAssetBytes = 100 * 1024 * 1024
    /// Total bytes a single crawl may download; past it the update fails.
    static let maxTotalBytes = 300 * 1024 * 1024
    static let maxCheckIntervalSeconds = 24 * 60 * 60
    /// Floor for check_interval_seconds (also used when it is missing) so devices cannot stampede the backend.
    static let minCheckIntervalSeconds = 300
    static let maxFailedVersions = 50
    /// A failed website version is retried once this has elapsed (the site may be fixed without changing index.html).
    static let failedVersionTtlMs: Int64 = 24 * 60 * 60 * 1000

    static let lastCheckKey = "CapacitorUpdater.websiteMode.lastCheckMs"
    static let checkIntervalKey = "CapacitorUpdater.websiteMode.checkIntervalMs"
    static let lastModeKey = "CapacitorUpdater.websiteMode.lastMode"
    /// App ID the stored throttle interval and mode were recorded for: another app ID is never throttled by them.
    static let lastAppIdKey = "CapacitorUpdater.websiteMode.lastAppId"
    static let failedVersionsKey = "CapacitorUpdater.websiteMode.failedVersions"

    static let modeWebsite = "website"
    static let modeCapgo = "capgo"

    /// Fetches a URL. The Bool is `bypassCache`: true for website files (always fetch the deployed
    /// bytes), false for the live check, whose answer may come from the edge cache but never from a device cache.
    typealias Fetcher = (URL, Bool) throws -> FetchResponse
    /// Same as `Fetcher`, plus `maxBytes`: a body larger than it must be rejected before it is buffered (declared
    /// Content-Length, or while streaming) with `WebsiteModeError.assetTooLarge`. The crawl passes
    /// min(remaining crawl budget, per-file limit).
    typealias LimitedFetcher = (URL, Bool, Int) throws -> FetchResponse

    let websiteLiveUrl: String
    private let fetcher: LimitedFetcher
    private let defaults: UserDefaults
    /// Logging hook so the crawl can report skipped optional assets.
    var log: (String) -> Void = { _ in }
    /// Crawl byte budget; only lowered by tests.
    var totalBytesBudget = WebsiteModeUpdater.maxTotalBytes
    /// Per-asset size cap; only lowered by tests.
    var maxAssetBytes = WebsiteModeUpdater.maxAssetBytes

    /// A `Fetcher` ignores the body limit; the crawl still checks every response against it.
    convenience init(websiteLiveUrl: String?, fetcher: @escaping Fetcher, defaults: UserDefaults = .standard) {
        self.init(websiteLiveUrl: websiteLiveUrl, limitedFetcher: { url, bypassCache, _ in try fetcher(url, bypassCache) }, defaults: defaults)
    }

    init(websiteLiveUrl: String?, limitedFetcher: @escaping LimitedFetcher, defaults: UserDefaults = .standard) {
        let trimmed = websiteLiveUrl?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        self.websiteLiveUrl = trimmed.isEmpty ? Self.defaultWebsiteLiveUrl : trimmed
        self.fetcher = limitedFetcher
        self.defaults = defaults
    }

    // MARK: - Backend contract

    /// The live answer picks the code the app runs, so it must come over HTTPS.
    /// Plain HTTP is only accepted for loopback hosts (local development).
    static func isLoopbackHost(_ host: String) -> Bool {
        host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }

    /// Same scheme, host and port: redirects must not change where bundle files come from.
    static func isSameOrigin(_ lhs: URL, _ rhs: URL) -> Bool {
        lhs.scheme?.lowercased() == rhs.scheme?.lowercased()
            && lhs.host?.lowercased() == rhs.host?.lowercased()
            && (lhs.port ?? defaultPort(lhs)) == (rhs.port ?? defaultPort(rhs))
    }

    private static func defaultPort(_ url: URL) -> Int {
        url.scheme?.lowercased() == "http" ? 80 : 443
    }

    /// Asset paths are stored relative to the bundle root, so the website must be served from its root.
    static func isRootWebsiteUrl(_ url: URL) -> Bool {
        let path = url.path
        return path.isEmpty || path == "/" || path == "/index.html"
    }

    /// Only app_id is sent: the response is device independent and edge cached.
    static func buildLiveCheckUrl(websiteLiveUrl: String, appId: String) -> URL? {
        guard var components = URLComponents(string: websiteLiveUrl),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased(), !host.isEmpty,
              scheme == "https" || (scheme == "http" && isLoopbackHost(host)) else {
            return nil
        }
        var items = (components.queryItems ?? []).filter { $0.name != "app_id" }
        items.append(URLQueryItem(name: "app_id", value: appId))
        components.queryItems = items
        return components.url
    }

    func fetchLiveResponse(appId: String) throws -> LiveResponse {
        guard let url = Self.buildLiveCheckUrl(websiteLiveUrl: websiteLiveUrl, appId: appId) else {
            throw WebsiteModeError.failed("Invalid websiteLiveUrl")
        }
        // No cache bypass header: the live answer is device independent and edge cached.
        // The fetcher never serves it from a device-side cache.
        let response = try fetcher(url, false, maxAssetBytes)
        guard response.isSuccess else {
            throw WebsiteModeError.failed("Website live check failed with HTTP \(response.statusCode)")
        }
        guard let parsed = LiveResponse.parse(response.data) else {
            throw WebsiteModeError.failed("Website live check returned an invalid response")
        }
        return parsed
    }

    // MARK: - Persistent state

    func isThrottled(nowMs: Int64) -> Bool {
        isThrottled(nowMs: nowMs, appId: "")
    }

    /// Only the last check of the same `appId` throttles: a setAppId() always gets a fresh live check.
    func isThrottled(nowMs: Int64, appId: String) -> Bool {
        guard isRecorded(for: appId) else {
            return false
        }
        let last = (defaults.object(forKey: Self.lastCheckKey) as? NSNumber)?.int64Value ?? 0
        let interval = (defaults.object(forKey: Self.checkIntervalKey) as? NSNumber)?.int64Value ?? 0
        if last <= 0 || interval <= 0 || nowMs < last {
            return false
        }
        return nowMs - last < interval
    }

    func recordCheck(nowMs: Int64, response: LiveResponse?) {
        recordCheck(nowMs: nowMs, response: response, appId: "")
    }

    func recordCheck(nowMs: Int64, response: LiveResponse?, appId: String) {
        defaults.set(appId, forKey: Self.lastAppIdKey)
        defaults.set(NSNumber(value: nowMs), forKey: Self.lastCheckKey)
        defaults.set(NSNumber(value: Int64(response?.checkIntervalSeconds ?? 0) * 1000), forKey: Self.checkIntervalKey)
        defaults.set(response?.isCapgoMode == true ? Self.modeCapgo : Self.modeWebsite, forKey: Self.lastModeKey)
    }

    var lastKnownModeIsCapgo: Bool {
        isLastKnownModeCapgo(appId: "")
    }

    /// The mode recorded for `appId`; website mode when the last live answer was for another app ID.
    func isLastKnownModeCapgo(appId: String) -> Bool {
        isRecorded(for: appId) && defaults.string(forKey: Self.lastModeKey) == Self.modeCapgo
    }

    private func isRecorded(for appId: String) -> Bool {
        (defaults.string(forKey: Self.lastAppIdKey) ?? "") == appId
    }

    static func currentTimeMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }

    /// A failed version is skipped for `failedVersionTtlMs`, then retried.
    func isFailedVersion(_ version: String, nowMs: Int64 = WebsiteModeUpdater.currentTimeMs()) -> Bool {
        guard let failedAt = readFailedVersions().last(where: { $0.version == version })?.failedAt else {
            return false
        }
        return !Self.isFailedEntryExpired(failedAt, nowMs: nowMs)
    }

    func markFailedVersion(_ version: String, nowMs: Int64 = WebsiteModeUpdater.currentTimeMs()) {
        guard Self.isWebsiteVersion(version) else {
            return
        }
        var failed = readFailedVersions()
            .filter { $0.version != version && !Self.isFailedEntryExpired($0.failedAt, nowMs: nowMs) }
            .map { "\($0.version):\($0.failedAt)" }
        failed.append("\(version):\(nowMs)")
        if failed.count > Self.maxFailedVersions {
            failed.removeFirst(failed.count - Self.maxFailedVersions)
        }
        defaults.set(failed.joined(separator: ","), forKey: Self.failedVersionsKey)
    }

    /// A clock moved backwards counts as expired so a version is never blocked for longer than intended.
    private static func isFailedEntryExpired(_ failedAt: Int64, nowMs: Int64) -> Bool {
        failedAt <= 0 || nowMs < failedAt || nowMs - failedAt >= failedVersionTtlMs
    }

    /// Stored as "version:failedAtMs" entries; legacy entries without a timestamp count as expired.
    private func readFailedVersions() -> [(version: String, failedAt: Int64)] {
        let raw = defaults.string(forKey: Self.failedVersionsKey) ?? ""
        return raw.split(separator: ",").map { entry in
            guard let colon = entry.lastIndex(of: ":"), colon != entry.startIndex else {
                return (String(entry), 0)
            }
            return (String(entry[..<colon]), Int64(entry[entry.index(after: colon)...]) ?? 0)
        }
    }

    /// keepUrlPathAfterReload default: a website is an SPA whose route must survive the reload that
    /// applies an update (as in the website updater), so website mode keeps the path unless configured.
    static func defaultKeepUrlPathAfterReload(websiteMode: Bool) -> Bool {
        websiteMode
    }

    static func isWebsiteVersion(_ version: String) -> Bool {
        version.hasPrefix(versionPrefix)
    }

    // MARK: - Automatic notifyAppReady

    /// Evaluated in the main frame after it finished loading. A website bundle is the customer's plain
    /// website: it never imports the updater, so nothing calls notifyAppReady(). This script calls it
    /// through the native plugin proxy (so the readiness generation guard still applies) once the
    /// document is complete and shows content. A blank page never calls it, so the rollback still runs.
    /// Media and form elements only count when rendered: in the DOM but hidden (zero size, visibility
    /// hidden/collapse on the element, display:none or opacity 0 on it or any ancestor) is still a blank page.
    /// Text only counts when its parent element is shown: innerText would include text under an ancestor at
    /// opacity 0 (an app shell that never faded in because its JS failed).
    /// A box (text Range or element) only counts when it is non-empty and intersects the viewport: content
    /// rendered offscreen is still a blank screen for the user.
    static let autoReadyScript = """
    (function(){\
    if(window.__capgoWebsiteAutoReady){return;}\
    window.__capgoWebsiteAutoReady=true;\
    var tries=0;\
    function vis(e){var s=window.getComputedStyle(e);if(s.visibility==='hidden'||s.visibility==='collapse'){return false;}\
    for(var n=e;n&&n.nodeType===1;n=n.parentElement){var c=window.getComputedStyle(n);\
    if(c.display==='none'||parseFloat(c.opacity)===0){return false;}if(n===document.documentElement){break;}}\
    return true;}\
    function sized(r){var d=document.documentElement,w=window.innerWidth||d.clientWidth,h=window.innerHeight||d.clientHeight;\
    return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<w&&r.top<h;}\
    function shown(e){return sized(e.getBoundingClientRect())&&vis(e);}\
    function hasContent(){var b=document.body;if(!b){return false;}\
    var w=document.createTreeWalker(b,NodeFilter.SHOW_TEXT,null,false),t;\
    while((t=w.nextNode())){var p=t.parentElement||t.parentNode;\
    if(p&&p.nodeType===1&&!/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/i.test(p.nodeName)&&\
    String(t.nodeValue||'').trim().length>0){var g=document.createRange();g.selectNodeContents(t);\
    if(sized(g.getBoundingClientRect())&&vis(p)){return true;}}}\
    var els=b.querySelectorAll('img,svg,canvas,video,picture,iframe,input,button,textarea,select');\
    for(var i=0;i<els.length;i++){if(shown(els[i])){return true;}}return false;}\
    function tick(){try{var cap=window.Capacitor;var p=cap&&cap.Plugins&&cap.Plugins.CapacitorUpdater;\
    var call=p&&typeof p.notifyAppReady==='function'?function(){return p.notifyAppReady();}:\
    (cap&&typeof cap.nativePromise==='function'?function(){return cap.nativePromise('CapacitorUpdater','notifyAppReady',{});}:null);\
    if(document.readyState==='complete'&&hasContent()&&call){\
    var r=call();if(r&&typeof r.catch==='function'){r.catch(function(){});}return;}}catch(_){}\
    if(tries++<60){setTimeout(tick,500);}}\
    if(document.readyState==='complete'){tick();}else{window.addEventListener('load',tick);}\
    })();
    """

    /// True when a finished main-frame load should auto-mark the current website bundle as ready:
    /// website mode with auto notify enabled, a web-* bundle, and a page served from the app origin
    /// that is not the Capacitor error page.
    static func shouldAutoNotifyReady(
        websiteMode: Bool,
        autoNotifyReady: Bool,
        currentVersion: String?,
        pageUrl: URL?,
        appUrl: URL?,
        errorUrl: URL?
    ) -> Bool {
        guard websiteMode, autoNotifyReady, let currentVersion, isWebsiteVersion(currentVersion) else {
            return false
        }
        guard let pageUrl, let appUrl, let pageOrigin = origin(of: pageUrl), pageOrigin == origin(of: appUrl) else {
            return false
        }
        if let errorUrl, stripQueryAndFragment(pageUrl) == stripQueryAndFragment(errorUrl) {
            return false
        }
        return true
    }

    private static func origin(of url: URL) -> String? {
        guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
              let scheme = components.scheme?.lowercased(),
              let host = components.host?.lowercased(), !host.isEmpty else {
            return nil
        }
        return "\(scheme)://\(host):\(components.port ?? (scheme == "http" ? 80 : 443))"
    }

    private static func stripQueryAndFragment(_ url: URL) -> String {
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return url.absoluteString
        }
        components.query = nil
        components.fragment = nil
        return components.string ?? url.absoluteString
    }

    // MARK: - Website download

    /// Version hash record of one written file: relative bundle path, NUL (never part of a path), SHA-256 hex.
    static func fileRecord(path: String, sha256: String) -> String {
        path + "\u{0}" + sha256
    }

    /// Orders records by their UTF-8 bytes, the same order on iOS and Android.
    static func sortedRecords(_ records: [String]) -> [String] {
        records.sorted { $0.utf8.lexicographicallyPrecedes($1.utf8) }
    }

    /// Deterministic bundle version:
    /// `web-<first 12 hex of sha256(normalized URL + "\n" + entry HTML + for each file record sorted by UTF-8 bytes:
    /// "\n" + relative path + NUL + sha256 hex of the installed bytes)>`.
    /// The entry HTML is the fetched entry; installed bytes are those written after the URL rewrite pass.
    /// Records cover every written file (index.html included), so renaming or moving a file changes the version
    /// and the crawl order does not. The URL is part of the hash so moving the app to another domain also
    /// produces a new version.
    static func versionForWebsite(_ websiteUrl: URL, entryHtml: Data, fileDigests: [String]) -> String {
        var input = Data((normalizedWebsiteUrl(websiteUrl) + "\n").utf8)
        input.append(entryHtml)
        for digest in sortedRecords(fileDigests) {
            input.append(Data("\n".utf8))
            input.append(Data(digest.utf8))
        }
        return versionPrefix + String(sha256Hex(input).prefix(12))
    }

    /// URL and entry HTML only (no crawled assets). Used to assert URL normalization in unit tests.
    static func versionForWebsite(_ websiteUrl: URL, entryHtml: Data) -> String {
        versionForWebsite(websiteUrl, entryHtml: entryHtml, fileDigests: [])
    }

    /// Lowercase scheme and host, default port dropped, empty path as "/", query kept, fragment dropped.
    static func normalizedWebsiteUrl(_ url: URL) -> String {
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let scheme = (url.scheme ?? "").lowercased()
        let host = (url.host ?? "").lowercased()
        let portPart = url.port.map { $0 == defaultPort(url) ? "" : ":\($0)" } ?? ""
        let rawPath = components?.percentEncodedPath ?? ""
        let path = rawPath.isEmpty ? "/" : rawPath
        let query = components?.percentEncodedQuery.map { "?" + $0 } ?? ""
        return scheme + "://" + host + portPart + path + query
    }

    /// The entry is installed as the bundle's root `index.html` and its relative refs are resolved against the
    /// website URL, so a redirect that moves it to another directory (`/` to `/release/index.html`, where
    /// `./main.js` means `/release/main.js`) is rejected. A redirect within the same directory (`/` to
    /// `/index.html`) is accepted.
    /// - Parameter isCancelled: attempt-scoped check called before the fetch; true throws `WebsiteModeError.cancelled`.
    func fetchEntryHtml(websiteUrl: URL, downloadBase: URL?, isCancelled: (() -> Bool)? = nil) throws -> Data {
        try Self.throwIfCancelled(isCancelled)
        let transportUrl = Self.rebase(websiteUrl, downloadBase: downloadBase)
        let response = try fetcher(transportUrl, true, maxAssetBytes)
        guard response.isSuccess else {
            throw WebsiteModeError.failed("HTTP \(response.statusCode) while fetching website entry")
        }
        if let finalUrl = response.finalUrl, !Self.isSameDirectory(transportUrl, finalUrl: finalUrl) {
            throw WebsiteModeError.failed(
                "Website entry redirected to another directory (\(finalUrl.path)): set website_url to the final entry URL"
            )
        }
        guard !response.data.isEmpty else {
            throw WebsiteModeError.failed("Website entry is empty")
        }
        if response.data.count > maxAssetBytes {
            throw WebsiteModeError.failed("Asset too large")
        }
        return response.data
    }

    /// True when `finalUrl` (nil when not redirected) is on the origin of `url` and in the same directory (path up
    /// to its last `/`), so relative refs resolve the same against both. Query and file name may differ.
    static func isSameDirectory(_ url: URL, finalUrl: URL?) -> Bool {
        guard let finalUrl else {
            return true
        }
        return isSameOrigin(url, finalUrl) && directory(of: url) == directory(of: finalUrl)
    }

    private static func directory(of url: URL) -> String {
        let rawPath = URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedPath ?? ""
        let path = rawPath.isEmpty ? "/" : rawPath
        guard let slash = path.lastIndex(of: "/") else {
            return "/"
        }
        return String(path[...slash])
    }

    /// A saved HTML, CSS or JS file whose same-origin absolute asset URLs are rewritten once the crawl is done.
    private struct TextFile {
        let path: String
        let baseUrl: URL
        let isJavaScript: Bool
        /// The file was served from another path (same-origin redirect) than the one it is saved under: its relative
        /// refs resolved against `baseUrl` on the website, so saved ones become root-relative to keep working.
        var relocated = false
        /// An HTML document: its attribute values hold character references (`&amp;`).
        var isHtml = false
    }

    /// Mutable state of one crawl.
    private struct Crawl {
        /// Keyed by lowercased path to detect case collisions (case-insensitive file systems).
        var saved: [String: (path: String, url: URL, sha256: String)] = [:]
        /// Exact written path (case kept) to the SHA-256 of its bytes (fetched, then installed once rewritten).
        var writtenPaths: [String: String] = [:]
        /// Exact written path to the website URL its bytes were served from (after same-origin redirects).
        var sources: [String: URL] = [:]
        var textFiles: [TextFile] = []
        var requiredReferences: [String: [URL]] = [:]
        var requiredOrder: [String] = []
        var totalBytes = 0

        /// Exact (case-sensitive) match: a differently cased URL is only saved if that exact path was written.
        func isSaved(_ url: URL) -> Bool {
            guard let path = try? WebsiteModeUpdater.localPath(for: url) else {
                return false
            }
            return writtenPaths[path] != nil
        }

        /// Adds received bytes to the crawl total; fails once the crawl-wide budget is exceeded.
        mutating func charge(_ bytes: Int, budget: Int) throws {
            totalBytes += max(0, bytes)
            if totalBytes > budget {
                throw Self.budgetExceeded(budget)
            }
        }

        static func budgetExceeded(_ budget: Int) -> WebsiteModeError {
            WebsiteModeError.failed("Website is larger than the \(budget) bytes download budget")
        }

        mutating func addRequired(_ candidates: [URL]) {
            let key = candidates.map(\.absoluteString).joined(separator: "\n")
            if requiredReferences[key] == nil {
                requiredOrder.append(key)
            }
            requiredReferences[key] = candidates
        }
    }

    /// Crawl progress, 5...95 (the queue grows while files are parsed).
    static func crawlPercent(processed: Int, remaining: Int) -> Int {
        min(95, 5 + Int(Double(processed) / Double(max(processed + remaining, 1)) * 90))
    }

    /// Crawls same-origin assets referenced by the entry HTML, CSS and JS into `targetDir`.
    /// Paths stay identical to the website so the bundle behaves like the webDir build.
    /// Required assets (scripts and stylesheets of the entry HTML, JS code chunks) fail the update when
    /// missing; every other asset is skipped on any failure.
    /// - Parameter progress: called with a never decreasing percent (5...95) while files are fetched
    /// - Parameter isCancelled: attempt-scoped check called before every fetch; once it returns true the crawl
    ///   stops with `WebsiteModeError.cancelled` and reports no further progress
    func downloadWebsite(
        entryHtml: Data,
        websiteUrl: URL,
        downloadBase: URL?,
        targetDir: URL,
        progress: ((Int) -> Void)? = nil,
        isCancelled: (() -> Bool)? = nil
    ) throws -> WebsiteDownloadResult {
        try FileManager.default.createDirectory(at: targetDir, withIntermediateDirectories: true)
        try Self.save(entryHtml, relativePath: "index.html", root: targetDir)
        var crawl = Crawl()
        crawl.saved["index.html"] = ("index.html", websiteUrl, Self.sha256Hex(entryHtml))
        crawl.writtenPaths["index.html"] = Self.sha256Hex(entryHtml)
        crawl.totalBytes = entryHtml.count

        var queue: [Asset] = []
        var queued = Set<String>()
        // Fails as soon as more unique assets are queued than can ever be processed,
        // so one huge file cannot grow the queue unbounded.
        // References are queued as they are found, so the asset limit stops discovery early.
        func enqueue(_ asset: Asset) throws {
            guard queued.insert(asset.url.absoluteString).inserted else {
                return
            }
            if queued.count > Self.maxAssetCount {
                throw WebsiteModeError.failed("Website references more than \(Self.maxAssetCount) assets")
            }
            queue.append(asset)
        }
        let entryText = Self.text(entryHtml)
        // Relative refs of an HTML document resolve against its same-origin <base href>, if any.
        let entryBase = Self.effectiveBaseUrl(entryText, documentUrl: websiteUrl, rootUrl: websiteUrl)
        // A cross-origin <base href> is ignored by the crawler but not by the browser: the installed HTML is left
        // as served (rewritten root-relative refs would resolve against that base too).
        let entryForeignBase = Self.hasForeignBase(entryText, documentUrl: websiteUrl, rootUrl: websiteUrl)
        if !entryForeignBase {
            crawl.textFiles.append(TextFile(path: "index.html", baseUrl: entryBase, isJavaScript: false, isHtml: true))
        }
        let entryMarkup = Self.stripHtmlComments(entryText)
        try Self.discoverMarkupAssets(
            entryMarkup, baseUrl: entryBase, rootUrl: websiteUrl, fromEntryHtml: true, foreignBase: entryForeignBase, html: true,
            onAsset: enqueue
        )

        var index = 0
        var lastPercent = 0
        while index < queue.count {
            try Self.throwIfCancelled(isCancelled)
            let asset = queue[index]
            index += 1
            if index > Self.maxAssetCount {
                throw WebsiteModeError.failed("Website references more than \(Self.maxAssetCount) assets")
            }
            let percent = Self.crawlPercent(processed: index, remaining: queue.count - index)
            if let progress, percent > lastPercent {
                lastPercent = percent
                progress(percent)
            }
            // The entry HTML is already saved; another URL mapping to it is ignored.
            guard let relativePath = try bundlePath(for: asset), relativePath.lowercased() != "index.html",
                  let response = try fetchAsset(
                    asset, downloadBase: downloadBase, entryHtml: entryHtml, isCancelled: isCancelled, crawl: &crawl
                  ) else {
                continue
            }
            // A same-origin redirect (/style.css -> /theme/main.css) moves the base of the file's relative refs.
            let contentUrl = Self.siteUrlForResponse(
                siteUrl: asset.url,
                transportUrl: Self.rebase(asset.url, downloadBase: downloadBase),
                finalUrl: response.finalUrl,
                downloadBase: downloadBase
            )
            let saved = SavedResponse(asset: asset, path: relativePath, response: response, contentUrl: contentUrl)
            guard try saveAsset(saved, websiteUrl: websiteUrl, root: targetDir, crawl: &crawl) else {
                continue
            }
            try discoverReferences(of: saved, websiteUrl: websiteUrl, crawl: &crawl, enqueue: enqueue)
        }

        // A code chunk referenced from JS must exist under at least one of its candidate paths,
        // otherwise the bundle would break when the chunk is lazily loaded (e.g. deploy race).
        for key in crawl.requiredOrder {
            let candidates = crawl.requiredReferences[key] ?? []
            if !candidates.contains(where: crawl.isSaved), let first = candidates.first {
                throw WebsiteModeError.failed("Missing code chunk referenced from JS: \(first.path)")
            }
        }
        try rewriteSavedTextFiles(&crawl, websiteUrl: websiteUrl, root: targetDir)
        let records = Self.sortedRecords(crawl.writtenPaths.map { Self.fileRecord(path: $0.key, sha256: $0.value) })
        return WebsiteDownloadResult(fileCount: crawl.writtenPaths.count, fileDigests: records)
    }

    private static func throwIfCancelled(_ isCancelled: (() -> Bool)?) throws {
        if isCancelled?() == true {
            throw WebsiteModeError.cancelled
        }
    }

    /// A fetched file just saved under `path`.
    private struct SavedResponse {
        let asset: Asset
        let path: String
        let response: FetchResponse
        /// Website URL whose content the response is (after same-origin redirects).
        let contentUrl: URL

        /// A CSS, JS or HTML page file: its relative refs are crawled and rewritten.
        var isParsed: Bool {
            WebsiteModeUpdater.isCss(asset.url, contentType: response.contentType)
                || WebsiteModeUpdater.isJavaScript(asset.url, contentType: response.contentType)
                || WebsiteModeUpdater.isPage(asset.url)
        }
    }

    /// Queues the references of a saved CSS, JS or HTML page file.
    private func discoverReferences(
        of saved: SavedResponse,
        websiteUrl: URL,
        crawl: inout Crawl,
        enqueue: (Asset) throws -> Void
    ) throws {
        let asset = saved.asset
        let response = saved.response
        let contentUrl = saved.contentUrl
        let relocated = contentUrl.absoluteString != asset.url.absoluteString
        if Self.isCss(asset.url, contentType: response.contentType) {
            crawl.textFiles.append(TextFile(path: saved.path, baseUrl: contentUrl, isJavaScript: false, relocated: relocated))
            let css = Self.text(response.data)
            try Self.discoverMarkupAssets(css, baseUrl: contentUrl, rootUrl: websiteUrl, fromEntryHtml: false, onAsset: enqueue)
        } else if Self.isJavaScript(asset.url, contentType: response.contentType) {
            crawl.textFiles.append(TextFile(path: saved.path, baseUrl: contentUrl, isJavaScript: true, relocated: relocated))
            // Each distinct candidate group is recorded once, as it is found (a chunk referenced many times
            // does not grow the list).
            try Self.discoverJavaScriptAssets(Self.text(response.data), baseUrl: contentUrl, rootUrl: websiteUrl) { child in
                if !child.requiredCandidates.isEmpty {
                    crawl.addRequired(child.requiredCandidates)
                }
                try enqueue(child)
            }
        } else if Self.isPage(asset.url) {
            // Links point to the requested path, so a redirected page is saved there: its refs resolve against
            // the URL that served it and saved relative ones become root-relative (like a redirected stylesheet).
            let html = Self.text(response.data)
            let pageBase = Self.effectiveBaseUrl(html, documentUrl: contentUrl, rootUrl: websiteUrl)
            if !Self.hasForeignBase(html, documentUrl: contentUrl, rootUrl: websiteUrl) {
                crawl.textFiles.append(
                    TextFile(path: saved.path, baseUrl: pageBase, isJavaScript: false, relocated: relocated, isHtml: true)
                )
            }
            let markup = Self.stripHtmlComments(html)
            try Self.discoverMarkupAssets(
                markup, baseUrl: pageBase, rootUrl: websiteUrl, fromEntryHtml: false, html: true, onAsset: enqueue
            )
        }
    }

    /// Charges the bytes a failed transfer received. A body over the limit fails the crawl when the limit was
    /// what the budget had left: the website is over budget, as if it had been read.
    private func chargeFailedTransfer(_ error: Error, remainingBudget: Int, crawl: inout Crawl) throws {
        switch error as? WebsiteModeError {
        case .transferFailed(_, let receivedBytes)?:
            try crawl.charge(receivedBytes, budget: totalBytesBudget)
        case .assetTooLarge(let receivedBytes)?:
            try crawl.charge(receivedBytes, budget: totalBytesBudget)
            if remainingBudget <= maxAssetBytes {
                throw Crawl.budgetExceeded(totalBytesBudget)
            }
        default:
            break
        }
    }

    /// Fetches one asset. Returns nil when an optional asset failed (logged and skipped).
    private func fetchAsset(
        _ asset: Asset,
        downloadBase: URL?,
        entryHtml: Data,
        isCancelled: (() -> Bool)?,
        crawl: inout Crawl
    ) throws -> FetchResponse? {
        var failure: String?
        var response: FetchResponse?
        // A body is never buffered past the remaining crawl budget nor the per-file limit.
        let remainingBudget = max(0, totalBytesBudget - crawl.totalBytes)
        let limit = min(maxAssetBytes, remainingBudget)
        try Self.throwIfCancelled(isCancelled)
        do {
            response = try fetcher(Self.rebase(asset.url, downloadBase: downloadBase), true, limit)
        } catch {
            failure = error.localizedDescription
            // Bytes received before the transfer failed still count, even when the asset is skipped.
            try chargeFailedTransfer(error, remainingBudget: remainingBudget, crawl: &crawl)
        }
        if let response {
            if response.data.count > maxAssetBytes {
                throw WebsiteModeError.failed("Asset too large")
            }
            try crawl.charge(response.data.count, budget: totalBytesBudget)
            if !response.isSuccess {
                failure = "HTTP \(response.statusCode)"
            } else if Self.isHtmlFallback(asset.url, response: response) {
                failure = "HTML fallback page served instead of the file"
            } else if Self.isPage(asset.url), response.data == entryHtml {
                failure = "entry HTML served instead of the page"
            }
        }
        if let failure {
            if asset.required {
                throw WebsiteModeError.failed("Failed to download \(asset.url.path): \(failure)")
            }
            log("Skipping website asset \(asset.url.path): \(failure)")
            return nil
        }
        return response
    }

    /// Bundle path of an asset. Returns nil when an optional asset has an invalid path (logged and skipped).
    private func bundlePath(for asset: Asset) throws -> String? {
        do {
            return try Self.localPath(for: asset.url)
        } catch {
            if asset.required {
                throw error
            }
            log("Skipping website asset \(asset.url.path): \(error.localizedDescription)")
            return nil
        }
    }

    /// Saves a fetched asset. Returns false when nothing new was written (same path, same bytes).
    private func saveAsset(_ saved: SavedResponse, websiteUrl: URL, root: URL, crawl: inout Crawl) throws -> Bool {
        let asset = saved.asset
        let relativePath = saved.path
        let response = saved.response
        let key = relativePath.lowercased()
        let hash = Self.sha256Hex(response.data)
        if let existing = crawl.saved[key] {
            guard existing.sha256 == hash else {
                throw WebsiteModeError.failed(
                    "Path collision: \(existing.url.path) and \(asset.url.path) map to the same bundle file "
                        + "\(relativePath) with different content"
                )
            }
            // Same bytes: nothing new for the exact path. A case variant is still written because
            // device file systems can be case-sensitive; a case-insensitive one already holds it.
            if crawl.writtenPaths[relativePath] != nil {
                // One installed file has one location: the relative refs of a CSS, JS or HTML file (resolved and
                // rewritten for the URL that served it first) would be wrong for bytes served from another
                // directory (style.css?v=1 redirected to /a/style.css, ?v=2 to /b/style.css) when they resolve to
                // other files there. Bytes whose references resolve the same in both directories are reused.
                if saved.isParsed, let source = crawl.sources[relativePath],
                   Self.directory(of: source) != Self.directory(of: saved.contentUrl),
                   try Self.dependencies(asset.url, response: response, contentUrl: source, rootUrl: websiteUrl)
                    != Self.dependencies(asset.url, response: response, contentUrl: saved.contentUrl, rootUrl: websiteUrl) {
                    throw WebsiteModeError.failed(
                        "Redirect conflict: \(asset.url.path) is installed as \(relativePath) but was served from "
                            + "\(Self.directory(of: source)) and \(Self.directory(of: saved.contentUrl)): "
                            + "its relative references cannot resolve against both"
                    )
                }
                return false
            }
        }
        let isCaseVariant = crawl.saved[key] != nil
        do {
            try Self.save(response.data, relativePath: relativePath, root: root)
        } catch CocoaError.fileWriteFileExists where isCaseVariant {
            return false
        } catch {
            // e.g. "/images" saved as a file and "/images/logo.png" needing it as a directory.
            if asset.required {
                throw error
            }
            log("Skipping website asset \(asset.url.path): \(error.localizedDescription)")
            return false
        }
        if !isCaseVariant {
            crawl.saved[key] = (relativePath, asset.url, hash)
        }
        crawl.writtenPaths[relativePath] = hash
        crawl.sources[relativePath] = saved.contentUrl
        return true
    }

    /// Same-origin absolute URLs of saved files become root-relative so the app loads them from the bundle.
    /// The version covers the installed bytes: each text file is re-hashed as written, so a change in how files are
    /// rewritten produces a new version while an identical crawl produces the same one.
    private func rewriteSavedTextFiles(_ crawl: inout Crawl, websiteUrl: URL, root: URL) throws {
        // Rewrites only read the crawl; digests are updated once every file is written. Until then they are the
        // digests of the fetched bytes, used to find the files the rewrite pass changes.
        let written = crawl
        for file in written.textFiles {
            let target = root.appendingPathComponent(file.path)
            let data = try Data(contentsOf: target)
            // Only UTF-8 files are rewritten: re-encoding a Latin-1 decoded file would change its bytes.
            guard let text = String(bytes: data, encoding: .utf8) else {
                log("Not rewriting non UTF-8 file \(file.path)")
                continue
            }
            let base = file.baseUrl
            let rewritten = file.isJavaScript
                ? Self.rewriteJavaScriptAssetUrls(
                    text, baseUrl: base, rootUrl: websiteUrl, relocated: file.relocated, isSaved: written.isSaved
                )
                : Self.rewriteAbsoluteAssetUrls(
                    text, baseUrl: base, rootUrl: websiteUrl, relocated: file.relocated, html: file.isHtml, accept: written.isSaved
                )
            if rewritten != text {
                try Self.save(Data(rewritten.utf8), relativePath: file.path, root: root)
            }
        }
        try updateSubresourceIntegrity(of: written, websiteUrl: websiteUrl, root: root)
        for file in written.textFiles where written.writtenPaths[file.path] != nil {
            let installed = try Data(contentsOf: root.appendingPathComponent(file.path))
            crawl.writtenPaths[file.path] = Self.sha256Hex(installed)
        }
    }

    /// Subresource Integrity: a script or stylesheet whose installed bytes differ from the fetched ones (rewritten
    /// URLs) would be rejected by the WebView, so the integrity of each HTML reference to it is recomputed from the
    /// installed bytes. Done once every file is rewritten, whatever the crawl order. `written` holds the fetched digests.
    private func updateSubresourceIntegrity(of written: Crawl, websiteUrl: URL, root: URL) throws {
        // Only digests are cached (keyed by path and algorithm), never file bodies: files are hashed while streamed.
        var changedPaths: [String: Bool] = [:]
        var installedDigests: [String: String] = [:]
        let installedIntegrity = { (url: URL, algorithm: String) throws -> String? in
            guard let path = try? Self.localPath(for: url), let fetched = written.writtenPaths[path] else {
                return nil
            }
            let file = root.appendingPathComponent(path)
            if changedPaths[path] == nil {
                let sha256 = try Self.fileDigest(file, algorithm: "sha256")
                installedDigests[path + "\u{0}sha256"] = sha256.base64EncodedString()
                changedPaths[path] = sha256.map { String(format: "%02x", $0) }.joined() != fetched
            }
            guard changedPaths[path] == true else {
                return nil
            }
            let key = path + "\u{0}" + algorithm
            if installedDigests[key] == nil {
                installedDigests[key] = try Self.fileDigest(file, algorithm: algorithm).base64EncodedString()
            }
            return installedDigests[key].map { algorithm + "-" + $0 }
        }
        for file in written.textFiles where file.isHtml {
            let target = root.appendingPathComponent(file.path)
            guard let text = String(bytes: try Data(contentsOf: target), encoding: .utf8) else {
                continue
            }
            let updated = try Self.updateSubresourceIntegrity(
                text, baseUrl: file.baseUrl, rootUrl: websiteUrl, installedIntegrity: installedIntegrity
            )
            if updated != text {
                try Self.save(Data(updated.utf8), relativePath: file.path, root: root)
            }
        }
    }

    /// SPA hosts often answer unknown paths with index.html and HTTP 200. For a script or stylesheet
    /// that HTML page means the file is missing.
    static func isHtmlFallback(_ url: URL, response: FetchResponse) -> Bool {
        guard ["js", "mjs", "css"].contains(url.pathExtension.lowercased()) else {
            return false
        }
        if response.contentType.lowercased().contains("text/html") {
            return true
        }
        var head = String(decoding: response.data.prefix(1024), as: UTF8.self)
        if head.hasPrefix("\u{FEFF}") {
            head.removeFirst()
        }
        head = head.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return head.hasPrefix("<!doctype html") || head.hasPrefix("<html")
    }

    /// Website URL whose content a fetch returned: `siteUrl` unless the transport followed a same-origin redirect.
    /// With download_base_url the final transport URL is mapped back to the website path (the base path removed,
    /// the base query dropped); a final URL outside the base keeps `siteUrl`.
    static func siteUrlForResponse(siteUrl: URL, transportUrl: URL, finalUrl: URL?, downloadBase: URL?) -> URL {
        guard let finalUrl, finalUrl.absoluteString != transportUrl.absoluteString,
              let finalComponents = URLComponents(url: finalUrl, resolvingAgainstBaseURL: false) else {
            return siteUrl
        }
        var candidate = finalUrl.absoluteString
        if let downloadBase {
            guard isSameOrigin(downloadBase, finalUrl),
                  let base = URLComponents(url: downloadBase, resolvingAgainstBaseURL: false),
                  var site = URLComponents(url: siteUrl, resolvingAgainstBaseURL: false) else {
                return siteUrl
            }
            var basePath = base.percentEncodedPath
            while basePath.hasSuffix("/") {
                basePath.removeLast()
            }
            let finalPath = finalComponents.percentEncodedPath.isEmpty ? "/" : finalComponents.percentEncodedPath
            guard finalPath.hasPrefix(basePath + "/") else {
                return siteUrl
            }
            let baseQuery = base.percentEncodedQuery ?? ""
            var query = finalComponents.percentEncodedQuery ?? ""
            if !baseQuery.isEmpty && query == baseQuery {
                query = ""
            } else if !baseQuery.isEmpty && query.hasPrefix(baseQuery + "&") {
                query = String(query.dropFirst(baseQuery.count + 1))
            }
            site.percentEncodedPath = String(finalPath.dropFirst(basePath.count))
            site.percentEncodedQuery = query.isEmpty ? nil : query
            site.fragment = nil
            guard let mapped = site.url else {
                return siteUrl
            }
            candidate = mapped.absoluteString
        }
        return sameOriginUrl(candidate, baseUrl: siteUrl, rootUrl: siteUrl) ?? siteUrl
    }
}

// MARK: - Asset discovery

extension WebsiteModeUpdater {
    /// href is only taken from `<link>` elements (stylesheets, icons, manifest, preloads) and SVG
    /// `<use>`/`<image>` (sprites, also `xlink:href`): `<a href>` is navigation, handled by `pageLinkPattern`.
    /// Unquoted attribute values (`<script src=/main.js>`) are valid HTML: they end at whitespace or `>` and are
    /// only matched in a well-formed start tag (tag name, then attributes made of name and optional value), so
    /// script code such as `el.src=x` or `if (i<n) { const src = item.js }` is not taken for markup. Like the HTML
    /// tokenizer, an unquoted value keeps `=`, `<`, quotes and backticks after its first character
    /// (`<script src=/main.js?rev=42>` loads `/main.js?rev=42`); a quote only opens a quoted value when it comes first.
    private static let unquotedValueText = #"[^\s"'>][^\s>]*"#
    private static let unquotedValue = "(" + unquotedValueText + ")"
    /// Attributes of a start tag before the one matched; non-capturing so each pattern keeps one group.
    private static let startTagAttributes =
        #"(?:\s+[\w:.@-]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|"# + unquotedValueText + "))?)*?"
    private static let markupPatterns: [(pattern: String, isSrcset: Bool)] = [
        (#"src\s*=\s*["']([^"']+)["']"#, false),
        (#"<link\b[^>]*?\bhref\s*=\s*["']([^"']+)["']"#, false),
        (#"srcset\s*=\s*["']([^"']+)["']"#, true),
        (#"url\(\s*["']?([^"')]+)["']?\s*\)"#, false),
        (#"@import\s+["']([^"']+)["']"#, false),
        (#"<(?:use|image|feimage)\b[^>]*?\bhref\s*=\s*["']([^"']+)["']"#, false),
        (#"<[a-z][\w:-]*"# + startTagAttributes + #"\s+src\s*=\s*"# + unquotedValue, false),
        (#"<link"# + startTagAttributes + #"\s+href\s*=\s*"# + unquotedValue, false),
        (#"<[a-z][\w:-]*"# + startTagAttributes + #"\s+srcset\s*=\s*"# + unquotedValue, true),
        (#"<(?:use|image|feimage)"# + startTagAttributes + #"\s+(?:xlink:)?href\s*=\s*"# + unquotedValue, false)
    ]
    /// CSS `url()` and `@import`: their values are CSS (also inside an HTML `<style>`), never HTML attribute values,
    /// so character references are not decoded in them.
    private static let cssPatterns: Set<String> = [markupPatterns[3].pattern, markupPatterns[4].pattern]
    /// `<a href>`/`<area href>` of the entry HTML: same-origin static pages (.html/.htm) are bundled
    /// best effort so multi-page sites keep working offline. SPA routes (no extension) are not files.
    private static let pageLinkPattern = #"<a(?:rea)?\b[^>]*?\bhref\s*=\s*["']([^"']+)["']"#
    /// First `<base href>` of an HTML document (see `effectiveBaseUrl`). Only the real `href` attribute counts
    /// (preceded by whitespace in a well-formed start tag, like `startTagAttributes`), so
    /// `<base data-href="https://cdn.example/" href="/">` reads `/`. The value may be quoted (single or double,
    /// running to the matching quote) or unquoted (`<base href=/app/>`, ending at whitespace or `>`).
    /// Group 1 is the value in every form.
    private static let baseHrefPattern = "<base" + startTagAttributes
        + #"\s+href\s*=\s*["']?((?<=")[^"]+|(?<=')[^']+|(?<!["'])"# + unquotedValueText + ")"
    private static let pageExtensions: Set<String> = ["html", "htm"]

    /// A static HTML page (.html/.htm) other than the entry.
    static func isPage(_ url: URL) -> Bool {
        pageExtensions.contains(url.pathExtension.lowercased())
    }
    private static let javaScriptAssetPattern =
        #"["'`]([^"'`\s]+\.(?:js|mjs|css|json|wasm|png|jpg|jpeg|gif|svg|webp|avif|ico|woff|woff2|ttf|otf|txt)"#
        + #"(?:\?[^"'`\s]*)?)["'`]"#
    /// Video and audio are never bundled: they stay loaded from the network.
    private static let mediaExtensions: Set<String> = ["mp4", "webm", "mov", "mp3", "m4a", "ogg", "wav"]
    /// Data files referenced from JS may be API responses, so their URLs in JS are never rewritten.
    private static let dataExtensions: Set<String> = ["json", "txt"]

    static func isMedia(_ url: URL) -> Bool {
        mediaExtensions.contains(url.pathExtension.lowercased())
    }

    /// Asset refs found in HTML or CSS. Scripts and stylesheets referenced from the entry HTML are
    /// required (any failure fails the update); other refs (icons, links, manifests) are best effort.
    /// Video and audio are never bundled.
    static func discoverMarkupAssets(_ text: String, baseUrl: URL, rootUrl: URL, fromEntryHtml: Bool) -> [Asset] {
        var result: [Asset] = []
        // Without a foreign base nothing throws.
        _ = try? discoverMarkupAssets(text, baseUrl: baseUrl, rootUrl: rootUrl, fromEntryHtml: fromEntryHtml) { result.append($0) }
        return result
    }

    /// Same as `discoverMarkupAssets(_:baseUrl:rootUrl:fromEntryHtml:)`, feeding each asset to `onAsset` as it is found.
    /// With `foreignBase` (the document has a cross-origin `<base href>`, see `hasForeignBase`) any required script or
    /// stylesheet fails the crawl: the installed page is left as served, so relative refs would load from the foreign
    /// base and absolute ones from the live website, never from the bundle. Optional refs do not make it fail.
    /// `html` (an HTML document, not a stylesheet; defaults to `fromEntryHtml`) decodes the character references of
    /// attribute values (`decodeHtmlAttribute`), so `src="/main.js?v=1&amp;lang=en"` is fetched as
    /// `/main.js?v=1&lang=en` like the browser does. CSS `url()` and `@import` values are never decoded.
    static func discoverMarkupAssets(
        _ text: String,
        baseUrl: URL,
        rootUrl: URL,
        fromEntryHtml: Bool,
        foreignBase: Bool = false,
        html: Bool? = nil,
        onAsset: (Asset) throws -> Void
    ) throws {
        let isHtml = html ?? fromEntryHtml
        var startTags: [NSRange]?
        var styles: [String] = []
        for (pattern, isSrcset) in markupPatterns {
            func onValue(_ value: String) throws {
                let candidates = isSrcset ? srcsetCandidates(value) : [value]
                for candidate in candidates {
                    if let url = sameOriginUrl(candidate, baseUrl: baseUrl, rootUrl: rootUrl), !isMedia(url) {
                        let ext = url.pathExtension.lowercased()
                        let required = fromEntryHtml && ["js", "mjs", "css"].contains(ext)
                        if required && foreignBase {
                            let ref = candidate.trimmingCharacters(in: .whitespacesAndNewlines)
                            throw WebsiteModeError.failed(
                                "Unsupported cross-origin <base href>: required asset \(ref) would not load from the bundle"
                            )
                        }
                        try onAsset(Asset(url: url, required: required))
                    }
                }
            }
            if isHtml && cssPatterns.contains(pattern) {
                // CSS of an HTML document: literal outside start tags (<style> bodies), decoded in style attributes.
                if startTags == nil {
                    startTags = htmlStartTagRanges(text)
                    styles = styleAttributeRanges(text).map { decodeHtmlAttribute((text as NSString).substring(with: $0)) }
                }
                let tags = startTags ?? []
                try forEachCapture(pattern: pattern, text: text, skip: { isInside(tags, $0) }, body: onValue)
                for style in styles {
                    try forEachCapture(pattern: pattern, text: style, body: onValue)
                }
            } else {
                try forEachCapture(pattern: pattern, text: text) { try onValue(isHtml ? decodeHtmlAttribute($0) : $0) }
            }
        }
        if fromEntryHtml {
            // Linked static pages, one level deep (their own assets are crawled, their links are not).
            try forEachCapture(pattern: pageLinkPattern, text: text) { raw in
                let value = isHtml ? decodeHtmlAttribute(raw) : raw
                if let url = sameOriginUrl(value, baseUrl: baseUrl, rootUrl: rootUrl), isPage(url) {
                    try onAsset(Asset(url: url, required: false))
                }
            }
        }
    }

    /// Base URL relative refs of an HTML document resolve against: its first `<base href>` when it is on the
    /// website origin, otherwise the document URL. A cross-origin base is ignored so it can never make the
    /// crawler fetch from another origin.
    static func effectiveBaseUrl(_ html: String, documentUrl: URL, rootUrl: URL) -> URL {
        var base: URL?
        // A commented-out <base> is ignored by the browser, so it must not move relative refs either.
        forEachCapture(pattern: baseHrefPattern, text: stripHtmlComments(html), limit: 1) { value in
            base = sameOriginUrl(decodeHtmlAttribute(value), baseUrl: documentUrl, rootUrl: rootUrl)
        }
        return base ?? documentUrl
    }

    /// True when the document's first `<base href>` points to another HTTP(S) origin than the website (or downgrades
    /// its scheme). The crawler ignores such a base, but the browser does not: relative and root-relative refs of the
    /// installed page resolve against it.
    static func hasForeignBase(_ html: String, documentUrl: URL, rootUrl: URL) -> Bool {
        var foreign = false
        forEachCapture(pattern: baseHrefPattern, text: stripHtmlComments(html), limit: 1) { value in
            let trimmed = decodeHtmlAttribute(value).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, let base = URL(string: trimmed, relativeTo: documentUrl)?.absoluteURL,
                  let scheme = base.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
                return
            }
            foreign = !isSameOrigin(base, rootUrl)
        }
        return foreign
    }

    /// Heuristic string refs inside JS bundles. Bundlers emit both module-relative refs ("./chunk.js")
    /// and base-relative refs ("assets/chunk.js"), so both resolutions are tried and a single candidate
    /// may miss. Only real bundler chunk URLs (literals starting with "./", "../", "/" or a same-origin
    /// absolute URL) of code (.js/.mjs/.css) must resolve; bare names ("pdf.worker.js") are best effort.
    static func discoverJavaScriptAssets(_ text: String, baseUrl: URL, rootUrl: URL) -> [Asset] {
        var result: [Asset] = []
        discoverJavaScriptAssets(text, baseUrl: baseUrl, rootUrl: rootUrl) { result.append($0) }
        return result
    }

    /// Same as `discoverJavaScriptAssets(_:baseUrl:rootUrl:)`, feeding each asset to `onAsset` as it is found.
    static func discoverJavaScriptAssets(
        _ text: String,
        baseUrl: URL,
        rootUrl: URL,
        onAsset: (Asset) throws -> Void
    ) rethrows {
        try forEachCapture(pattern: javaScriptAssetPattern, text: text) { value in
            let lower = value.lowercased()
            let absolute = lower.hasPrefix("https://") || lower.hasPrefix("http://")
            let explicit = absolute || value.hasPrefix("/") || value.hasPrefix("./") || value.hasPrefix("../")
            var candidates: [URL] = []
            let relativeToModule = sameOriginUrl(value, baseUrl: baseUrl, rootUrl: rootUrl)
            if let relativeToModule {
                candidates.append(relativeToModule)
            }
            if !explicit && !value.contains("://"),
               let relativeToRoot = sameOriginUrl(value, baseUrl: rootUrl, rootUrl: rootUrl),
               relativeToRoot != relativeToModule {
                candidates.append(relativeToRoot)
            }
            guard let first = candidates.first, !isMedia(first) else {
                return
            }
            let isCode = explicit && ["js", "mjs", "css"].contains(first.pathExtension.lowercased())
            for candidate in candidates {
                try onAsset(Asset(url: candidate, required: false, requiredCandidates: isCode ? candidates : []))
            }
        }
    }

    /// HTML/CSS: discovered same-origin absolute asset URLs (https://app.example.com/assets/a.js) become
    /// root-relative (/assets/a.js), matching where they are stored in the bundle, so the WebView loads them
    /// from the bundle instead of the network. Values that are not discovered assets, and media, are left untouched.
    static func rewriteAbsoluteAssetUrls(_ text: String, baseUrl: URL, rootUrl: URL) -> String {
        rewriteAbsoluteAssetUrls(text, baseUrl: baseUrl, rootUrl: rootUrl) { !isMedia($0) }
    }

    /// Same as `rewriteAbsoluteAssetUrls(_:baseUrl:rootUrl:)`, only for URLs accepted by `accept`.
    /// With `relocated` (a file saved under another path than the one that served it) accepted relative refs also
    /// become root-relative paths. With `html` (an HTML document) attribute values are read with their character
    /// references decoded (`?a=1&amp;b=2` is `?a=1&b=2`, as the browser requests it) and a rewritten value is written
    /// back escaped (`escapeHtmlAttribute`). CSS `url()` and `@import` values are CSS, never decoded.
    static func rewriteAbsoluteAssetUrls(
        _ text: String,
        baseUrl: URL,
        rootUrl: URL,
        relocated: Bool = false,
        html: Bool = false,
        accept: (URL) -> Bool
    ) -> String {
        var result = text
        for (pattern, isSrcset) in markupPatterns {
            func rewrite(_ value: String) -> String? {
                if isSrcset {
                    return rewriteSrcset(value, baseUrl: baseUrl, rootUrl: rootUrl, relocated: relocated, accept: accept)
                }
                return rewriteAbsoluteValue(value, baseUrl: baseUrl, rootUrl: rootUrl, accept: accept)
                    ?? (relocated ? rewriteRelativeValue(value, baseUrl: baseUrl, rootUrl: rootUrl, accept: accept) : nil)
                    ?? absoluteMediaValue(value, baseUrl: baseUrl, rootUrl: rootUrl)
            }
            result = html && cssPatterns.contains(pattern)
                ? rewriteHtmlCss(result, pattern: pattern, rewrite: rewrite)
                : rewriteMatches(result, pattern: pattern, attribute: html, rewrite: rewrite)
        }
        // A same-origin absolute <base href> becomes root-relative so relative refs keep resolving into the bundle.
        result = rewriteMatches(result, pattern: baseHrefPattern, attribute: html) { value in
            rewriteAbsoluteValue(value, baseUrl: baseUrl, rootUrl: rootUrl) { _ in true }
        }
        // Links only point into the bundle for pages that were saved; other links stay as they are.
        result = rewriteMatches(result, pattern: pageLinkPattern, attribute: html) { value in
            rewriteAbsoluteValue(value, baseUrl: baseUrl, rootUrl: rootUrl) { isPage($0) && accept($0) }
        }
        return result
    }

    /// JS: only exact string literals that are same-origin absolute URLs of files saved into the bundle become
    /// root-relative. Other URLs (API endpoints, data files, anything not saved) are left untouched.
    /// With `relocated` (a script saved under another path than the one that served it) module-relative literals
    /// ("./x.js", "../x.js") of saved files also become root-relative paths. Bare names are left alone: they may be
    /// resolved against the document.
    static func rewriteJavaScriptAssetUrls(
        _ text: String,
        baseUrl: URL,
        rootUrl: URL,
        relocated: Bool = false,
        isSaved: (URL) -> Bool
    ) -> String {
        rewriteMatches(text, pattern: javaScriptAssetPattern) { value in
            let moduleRelative = relocated && (value.hasPrefix("./") || value.hasPrefix("../"))
            return withoutActuallyEscaping(isSaved) { isSaved in
                let accept = { (url: URL) in !dataExtensions.contains(url.pathExtension.lowercased()) && isSaved(url) }
                return rewriteAbsoluteValue(value, baseUrl: baseUrl, rootUrl: rootUrl, accept: accept)
                    ?? (moduleRelative ? rewriteRelativeValue(value, baseUrl: baseUrl, rootUrl: rootUrl, accept: accept) : nil)
            }
        }
    }

    /// A relative ref (not absolute, not root-relative) resolved against `baseUrl` becomes the root-relative path of
    /// that file when `accept` takes it, so it no longer depends on where the containing file is saved.
    private static func rewriteRelativeValue(_ value: String, baseUrl: URL, rootUrl: URL, accept: (URL) -> Bool) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        guard !trimmed.isEmpty, !trimmed.hasPrefix("/"), !lower.hasPrefix("https:"), !lower.hasPrefix("http:"),
              let url = sameOriginUrl(trimmed, baseUrl: baseUrl, rootUrl: rootUrl),
              accept(url),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        let path = components.percentEncodedPath.isEmpty ? "/" : components.percentEncodedPath
        let query = components.percentEncodedQuery.map { "?" + $0 } ?? ""
        let fragment = trimmed.firstIndex(of: "#").map { String(trimmed[$0...]) } ?? ""
        return path + query + fragment
    }

    /// With `attribute` (an HTML attribute value) `rewrite` sees the decoded value and its result is escaped back.
    /// Matches starting inside one of the sorted `skip` ranges are left as they are.
    static func rewriteMatches(
        _ text: String,
        pattern: String,
        attribute: Bool = false,
        skip: [NSRange]? = nil,
        rewrite: (String) -> String?
    ) -> String {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return text
        }
        let source = text as NSString
        let matches = regex.matches(in: text, options: [], range: NSRange(location: 0, length: source.length))
        let mutable = NSMutableString(string: text)
        // Replace from the end so earlier ranges stay valid.
        for match in matches.reversed() where match.numberOfRanges > 1 {
            let range = match.range(at: 1)
            guard range.location != NSNotFound, !(skip.map { isInside($0, match.range.location) } ?? false) else {
                continue
            }
            let value = source.substring(with: range)
            if attribute {
                if let rewritten = rewrite(decodeHtmlAttribute(value)) {
                    mutable.replaceCharacters(in: range, with: escapeHtmlAttribute(rewritten))
                }
            } else if let rewritten = rewrite(value) {
                mutable.replaceCharacters(in: range, with: rewritten)
            }
        }
        return mutable as String
    }

    private static func rewriteAbsoluteValue(
        _ value: String,
        baseUrl: URL,
        rootUrl: URL,
        accept: (URL) -> Bool
    ) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        guard lower.hasPrefix("https://") || lower.hasPrefix("http://") || lower.hasPrefix("//"),
              let url = sameOriginUrl(trimmed, baseUrl: baseUrl, rootUrl: rootUrl),
              accept(url),
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        let path = components.percentEncodedPath.isEmpty ? "/" : components.percentEncodedPath
        let query = components.percentEncodedQuery.map { "?" + $0 } ?? ""
        let fragment = trimmed.firstIndex(of: "#").map { String(trimmed[$0...]) } ?? ""
        return path + query + fragment
    }

    /// Media is never bundled, so a relative media ref (resolved against the document base) is made absolute on
    /// the website's own HTTPS origin: inside the app it would otherwise point at the bundle, where it does not
    /// exist. Absolute media URLs, other origins and non-HTTPS sites are left untouched.
    private static func absoluteMediaValue(_ value: String, baseUrl: URL, rootUrl: URL) -> String? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        guard !lower.hasPrefix("https://"), !lower.hasPrefix("http://"), !lower.hasPrefix("//"),
              rootUrl.scheme?.lowercased() == "https",
              let url = sameOriginUrl(trimmed, baseUrl: baseUrl, rootUrl: rootUrl), isMedia(url) else {
            return nil
        }
        let fragment = trimmed.firstIndex(of: "#").map { String(trimmed[$0...]) } ?? ""
        return url.absoluteString + fragment
    }

    private static func rewriteSrcset(
        _ value: String,
        baseUrl: URL,
        rootUrl: URL,
        relocated: Bool,
        accept: (URL) -> Bool
    ) -> String? {
        var changed = false
        let items = value.components(separatedBy: ",").map { item -> String in
            let leading = item.prefix { $0.isWhitespace }
            let rest = item.dropFirst(leading.count)
            let token = rest.prefix { !$0.isWhitespace }
            guard !token.isEmpty,
                  let rewritten = rewriteAbsoluteValue(String(token), baseUrl: baseUrl, rootUrl: rootUrl, accept: accept)
                    ?? (relocated ? rewriteRelativeValue(String(token), baseUrl: baseUrl, rootUrl: rootUrl, accept: accept) : nil)
            else {
                return item
            }
            changed = true
            return String(leading) + rewritten + String(rest.dropFirst(token.count))
        }
        return changed ? items.joined(separator: ",") : nil
    }

    static func sameOriginUrl(_ value: String, baseUrl: URL, rootUrl: URL) -> URL? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = trimmed.lowercased()
        if trimmed.isEmpty || ["#", "data:", "blob:", "mailto:", "tel:", "javascript:"].contains(where: { lower.hasPrefix($0) }) {
            return nil
        }
        guard let url = URL(string: trimmed, relativeTo: baseUrl)?.absoluteURL,
              let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              // Scheme is part of the origin: an https site must never pull code over http.
              scheme == rootUrl.scheme?.lowercased(),
              url.host?.lowercased() == rootUrl.host?.lowercased(),
              effectivePort(url) == effectivePort(rootUrl),
              var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        components.fragment = nil
        components.user = nil
        components.password = nil
        return components.url
    }

    /// Maps a website URL to a path inside the bundle; rejects traversal and control segments.
    static func localPath(for url: URL) throws -> String {
        var path = URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedPath ?? ""
        if path.isEmpty || path == "/" {
            return "index.html"
        }
        if path.hasSuffix("/") {
            path += "index.html"
        }
        var parts: [String] = []
        for rawPart in path.split(separator: "/") {
            let part = String(rawPart).removingPercentEncoding ?? String(rawPart)
            if part == "." || part == ".." || part.contains("\0") || part.contains("\\") || part.contains("/") || part.isEmpty {
                throw WebsiteModeError.failed("Invalid asset path: \(url.path)")
            }
            parts.append(part)
        }
        return parts.isEmpty ? "index.html" : parts.joined(separator: "/")
    }

    /// When download_base_url is set, fetch the same path (and query) from that base, keeping the base query.
    static func rebase(_ url: URL, downloadBase: URL?) -> URL {
        guard let downloadBase,
              var base = URLComponents(url: downloadBase, resolvingAgainstBaseURL: false),
              let source = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return url
        }
        var basePath = base.percentEncodedPath
        while basePath.hasSuffix("/") {
            basePath.removeLast()
        }
        let path = source.percentEncodedPath.isEmpty ? "/" : source.percentEncodedPath
        base.percentEncodedPath = basePath + path
        // Query parameters of the base (e.g. a signed CDN token) are kept, followed by the asset's own query.
        let queries = [base.percentEncodedQuery, source.percentEncodedQuery].compactMap { $0 }.filter { !$0.isEmpty }
        base.percentEncodedQuery = queries.isEmpty ? nil : queries.joined(separator: "&")
        base.fragment = nil
        return base.url ?? url
    }

    /// Website code is executed by the app, so only HTTPS origins are accepted.
    static func parseHttpsUrl(_ value: String) -> URL? {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let url = URL(string: trimmed),
              url.scheme?.lowercased() == "https", let host = url.host, !host.isEmpty else {
            return nil
        }
        return url
    }

    static func text(_ data: Data) -> String {
        String(bytes: data, encoding: .utf8) ?? String(bytes: data, encoding: .isoLatin1) ?? ""
    }

    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func save(_ data: Data, relativePath: String, root: URL) throws {
        let target = root.appendingPathComponent(relativePath)
        let rootPath = root.standardizedFileURL.path
        guard target.standardizedFileURL.path.hasPrefix(rootPath.hasSuffix("/") ? rootPath : rootPath + "/") else {
            throw WebsiteModeError.failed("Asset path escapes bundle directory")
        }
        var isDirectory: ObjCBool = false
        if FileManager.default.fileExists(atPath: target.path, isDirectory: &isDirectory), isDirectory.boolValue {
            throw WebsiteModeError.failed("Asset path collides with a directory: \(target.lastPathComponent)")
        }
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        try data.write(to: target)
    }

    static func isCss(_ url: URL, contentType: String) -> Bool {
        contentType.lowercased().contains("text/css") || url.path.lowercased().hasSuffix(".css")
    }

    static func isJavaScript(_ url: URL, contentType: String) -> Bool {
        let path = url.path.lowercased()
        return contentType.lowercased().contains("javascript") || path.hasSuffix(".js") || path.hasSuffix(".mjs")
    }

    private static func effectivePort(_ url: URL) -> Int {
        if let port = url.port {
            return port
        }
        return url.scheme?.lowercased() == "http" ? 80 : 443
    }

    /// Calls `body` with capture group 1 of each match, one match at a time (no list of all matches is built),
    /// so a throwing `body` stops scanning at once. Matches whose start `skip` accepts are passed over.
    private static func forEachCapture(
        pattern: String,
        text: String,
        limit: Int = Int.max,
        skip: ((Int) -> Bool)? = nil,
        body: (String) throws -> Void
    ) rethrows {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return
        }
        let length = (text as NSString).length
        var location = 0
        var count = 0
        while count < limit, location <= length,
              let match = regex.firstMatch(
                in: text,
                options: [.withTransparentBounds, .withoutAnchoringBounds],
                range: NSRange(location: location, length: length - location)
              ) {
            location = max(match.range.location + match.range.length, match.range.location + 1)
            count += 1
            if skip?(match.range.location) == true {
                continue
            }
            if match.numberOfRanges > 1, let swiftRange = Range(match.range(at: 1), in: text) {
                try body(String(text[swiftRange]))
            }
        }
    }

    private static func srcsetCandidates(_ value: String) -> [String] {
        // Any whitespace (tab, newline) separates a candidate URL from its descriptor.
        value.split(separator: ",").compactMap { item in
            item.split(whereSeparator: { $0.isWhitespace }).first.map(String.init)
        }
    }
}

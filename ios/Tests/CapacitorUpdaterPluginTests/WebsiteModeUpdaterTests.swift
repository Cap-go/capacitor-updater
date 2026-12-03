import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class WebsiteModeUpdaterTests: XCTestCase {
    private var defaults: UserDefaults!
    private var suiteName: String!
    private var tempRoot: URL!

    override func setUp() {
        super.setUp()
        suiteName = "WebsiteModeUpdaterTests-\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
        tempRoot = FileManager.default.temporaryDirectory.appendingPathComponent(suiteName, isDirectory: true)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: tempRoot)
        super.tearDown()
    }

    private final class FakeSite {
        var responses: [String: WebsiteModeUpdater.FetchResponse] = [:]
        var requested: [String] = []
        var bypassCache: [String: Bool] = [:]
        var errors: [String: String] = [:]
        var transferErrors: [String: (String, Int)] = [:]

        func put(_ url: String, _ body: String, _ contentType: String, status: Int = 200) {
            responses[url] = WebsiteModeUpdater.FetchResponse(statusCode: status, data: Data(body.utf8), contentType: contentType)
        }

        func fetch(_ url: URL, bypass: Bool) throws -> WebsiteModeUpdater.FetchResponse {
            requested.append(url.absoluteString)
            bypassCache[url.absoluteString] = bypass
            if let message = errors[url.absoluteString] {
                throw WebsiteModeUpdater.WebsiteModeError.failed(message)
            }
            if let (message, received) = transferErrors[url.absoluteString] {
                throw WebsiteModeUpdater.WebsiteModeError.transferFailed(message, receivedBytes: received)
            }
            return responses[url.absoluteString] ?? WebsiteModeUpdater.FetchResponse(statusCode: 404, data: Data(), contentType: "text/plain")
        }
    }

    private func parse(_ json: String) -> WebsiteModeUpdater.LiveResponse? {
        WebsiteModeUpdater.LiveResponse.parse(Data(json.utf8))
    }

    private func makeUpdater(_ site: FakeSite) -> WebsiteModeUpdater {
        WebsiteModeUpdater(websiteLiveUrl: nil, fetcher: { try site.fetch($0, bypass: $1) }, defaults: defaults)
    }

    // MARK: - Response parsing

    func testParsesAllowedWebsiteResponse() {
        let res = parse(#"{"allowed":true,"mode":"website","website_url":"https://app.example.com/","check_interval_seconds":600,"extra":1}"#)
        XCTAssertNotNil(res)
        XCTAssertTrue(res!.isWebsiteUpdateAllowed)
        XCTAssertFalse(res!.isCapgoMode)
        XCTAssertEqual(res!.websiteUrl, "https://app.example.com/")
        XCTAssertEqual(res!.downloadBaseUrl, "")
        XCTAssertEqual(res!.checkIntervalSeconds, 600)
    }

    func testParsesDeniedAndCapgoResponses() {
        let upgrade = WebsiteModeUpdater.LiveResponse.parse(Data(#"{"allowed":false,"mode":"website","reason":"need_plan_upgrade"}"#.utf8))
        XCTAssertEqual(upgrade?.isWebsiteUpdateAllowed, false)
        XCTAssertEqual(upgrade?.reason, "need_plan_upgrade")

        let capgo = WebsiteModeUpdater.LiveResponse.parse(Data(#"{"allowed":false,"mode":"capgo","reason":"full_capgo"}"#.utf8))
        XCTAssertEqual(capgo?.isCapgoMode, true)
        XCTAssertEqual(capgo?.isWebsiteUpdateAllowed, false)

        let notFound = WebsiteModeUpdater.LiveResponse.parse(Data(#"{"allowed":false,"reason":"app_not_found"}"#.utf8))
        XCTAssertEqual(notFound?.isCapgoMode, false)
        XCTAssertEqual(notFound?.isWebsiteUpdateAllowed, false)
    }

    func testParsesDownloadBaseUrlAndClampsInterval() {
        let res = parse(
            #"{"allowed":true,"mode":"website","website_url":"https://app.example.com/","# +
                #""download_base_url":"https://cdn.example.com/site","check_interval_seconds":99999999}"#
        )
        XCTAssertEqual(res?.downloadBaseUrl, "https://cdn.example.com/site")
        XCTAssertEqual(res?.checkIntervalSeconds, WebsiteModeUpdater.maxCheckIntervalSeconds)
    }

    func testFloorsCheckIntervalAtFiveMinutes() {
        XCTAssertEqual(parse(#"{"allowed":true,"mode":"website"}"#)?.checkIntervalSeconds, 300)
        XCTAssertEqual(parse(#"{"allowed":true,"mode":"website","check_interval_seconds":0}"#)?.checkIntervalSeconds, 300)
        XCTAssertEqual(parse(#"{"allowed":true,"mode":"website","check_interval_seconds":299}"#)?.checkIntervalSeconds, 300)
        XCTAssertEqual(parse(#"{"allowed":true,"mode":"website","check_interval_seconds":301}"#)?.checkIntervalSeconds, 301)
    }

    func testRejectsInvalidOrInsecureResponses() {
        XCTAssertNil(WebsiteModeUpdater.LiveResponse.parse(Data("not json".utf8)))
        XCTAssertNil(WebsiteModeUpdater.LiveResponse.parse(Data()))
        let http = WebsiteModeUpdater.LiveResponse.parse(Data(#"{"allowed":true,"mode":"website","website_url":"http://app.example.com/"}"#.utf8))
        XCTAssertEqual(http?.isWebsiteUpdateAllowed, false)
    }

    func testLiveCheckUrlOnlySendsAppId() {
        XCTAssertEqual(
            WebsiteModeUpdater.buildLiveCheckUrl(websiteLiveUrl: WebsiteModeUpdater.defaultWebsiteLiveUrl, appId: "com.example.app")?.absoluteString,
            "https://plugin.capgo.app/website_live?app_id=com.example.app"
        )
        XCTAssertNil(WebsiteModeUpdater.buildLiveCheckUrl(websiteLiveUrl: "not a url", appId: "com.example.app"))
        XCTAssertNil(WebsiteModeUpdater.buildLiveCheckUrl(websiteLiveUrl: "http://plugin.example.com/website_live", appId: "com.example.app"))
        XCTAssertEqual(
            WebsiteModeUpdater.buildLiveCheckUrl(websiteLiveUrl: "http://localhost:8788/website_live", appId: "com.example.app")?.absoluteString,
            "http://localhost:8788/website_live?app_id=com.example.app"
        )
    }

    func testRequiresWebsiteServedFromRoot() {
        XCTAssertTrue(WebsiteModeUpdater.isRootWebsiteUrl(URL(string: "https://app.example.com")!))
        XCTAssertTrue(WebsiteModeUpdater.isRootWebsiteUrl(URL(string: "https://app.example.com/")!))
        XCTAssertTrue(WebsiteModeUpdater.isRootWebsiteUrl(URL(string: "https://app.example.com/index.html")!))
        XCTAssertFalse(WebsiteModeUpdater.isRootWebsiteUrl(URL(string: "https://example.com/app/")!))
    }

    func testComparesOrigins() {
        XCTAssertTrue(WebsiteModeUpdater.isSameOrigin(URL(string: "https://a.example.com/x")!, URL(string: "https://A.example.com:443/y")!))
        XCTAssertFalse(WebsiteModeUpdater.isSameOrigin(URL(string: "https://a.example.com/x")!, URL(string: "https://evil.example.com/x")!))
        XCTAssertFalse(WebsiteModeUpdater.isSameOrigin(URL(string: "https://a.example.com/x")!, URL(string: "http://a.example.com/x")!))
    }

    // MARK: - Version id

    func testVersionIdHashesWebsiteUrlAndEntryHtml() {
        let site = URL(string: "https://app.example.com/")!
        let html = Data("<html></html>".utf8)
        let entryDigest = WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(html))
        let version = WebsiteModeUpdater.versionForWebsite(site, entryHtml: html, fileDigests: [entryDigest])
        // sha256("https://app.example.com/\n<html></html>\nindex.html\0" + sha256(entry)), identical on Android.
        XCTAssertEqual(version, "web-732fc17f7df6")
        XCTAssertEqual(
            version,
            WebsiteModeUpdater.versionForWebsite(URL(string: "HTTPS://App.Example.com:443")!, entryHtml: html, fileDigests: [entryDigest])
        )
        let spaced = Data("<html> </html>".utf8)
        XCTAssertNotEqual(
            version,
            WebsiteModeUpdater.versionForWebsite(
                site,
                entryHtml: spaced,
                fileDigests: [WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(spaced))]
            )
        )
        XCTAssertNotEqual(version, WebsiteModeUpdater.versionForWebsite(URL(string: "https://new.example.com/")!, entryHtml: html, fileDigests: [entryDigest]))
        XCTAssertEqual(
            WebsiteModeUpdater.normalizedWebsiteUrl(URL(string: "https://APP.example.com:8443/index.html?a=1#x")!),
            "https://app.example.com:8443/index.html?a=1"
        )
    }

    func testVersionChangesWhenAssetBytesChange() {
        let site = URL(string: "https://app.example.com/")!
        let html = Data("<html><img src=\"/a.png\"></html>".utf8)
        let entryDigest = WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(html))
        let pngA = WebsiteModeUpdater.sha256Hex(Data("PNG-A".utf8))
        let assetA = WebsiteModeUpdater.fileRecord(path: "a.png", sha256: pngA)
        let assetB = WebsiteModeUpdater.fileRecord(path: "a.png", sha256: WebsiteModeUpdater.sha256Hex(Data("PNG-B".utf8)))
        let base = WebsiteModeUpdater.versionForWebsite(site, entryHtml: html, fileDigests: [entryDigest, assetA])
        let changed = WebsiteModeUpdater.versionForWebsite(site, entryHtml: html, fileDigests: [entryDigest, assetB])
        XCTAssertNotEqual(base, changed)
        // Same bytes under another path is another bundle.
        let moved = WebsiteModeUpdater.fileRecord(path: "b.png", sha256: pngA)
        XCTAssertNotEqual(base, WebsiteModeUpdater.versionForWebsite(site, entryHtml: html, fileDigests: [entryDigest, moved]))
        // Record order (crawl order) does not matter.
        XCTAssertEqual(base, WebsiteModeUpdater.versionForWebsite(site, entryHtml: html, fileDigests: [assetA, entryDigest]))
    }

    func testDownloadResultRecordsEveryWrittenPathWithItsDigest() throws {
        let site = FakeSite()
        site.put("https://app.example.com/b.png", "B", "image/png")
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png")
        let html = #"<img src="/assets/logo.png"><img src="/b.png">"#
        let result = try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("records", isDirectory: true)
        )
        XCTAssertEqual(result.fileDigests, [
            WebsiteModeUpdater.fileRecord(path: "assets/logo.png", sha256: WebsiteModeUpdater.sha256Hex(Data("PNG".utf8))),
            WebsiteModeUpdater.fileRecord(path: "b.png", sha256: WebsiteModeUpdater.sha256Hex(Data("B".utf8))),
            WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(Data(html.utf8)))
        ])
        XCTAssertEqual(result.fileCount, 3)
    }

    // MARK: - Asset discovery

    func testDiscoversSameOriginMarkupAssets() throws {
        let root = URL(string: "https://app.example.com/")!
        let html = """
        <script type=module src="/assets/index-abc.js"></script>
        <link rel=stylesheet href='/assets/index-abc.css'>
        <img srcset="/img/a.png 1x, /img/b.png 2x">
        <script src="https://cdn.other.com/x.js"></script>
        <a href="#top"></a><a href="/about">About</a><img src="data:image/png;base64,AA">
        <link rel="manifest" href="/manifest.webmanifest"><link href="/assets/pre.js" rel="modulepreload">
        """
        let assets = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true)
        let found = assets.map { $0.url.absoluteString }
        XCTAssertTrue(found.contains("https://app.example.com/assets/index-abc.js"))
        XCTAssertTrue(found.contains("https://app.example.com/assets/index-abc.css"))
        XCTAssertTrue(found.contains("https://app.example.com/img/a.png"))
        XCTAssertTrue(found.contains("https://app.example.com/img/b.png"))
        XCTAssertFalse(found.contains("https://cdn.other.com/x.js"))
        XCTAssertFalse(found.contains("https://app.example.com/about"))
        XCTAssertTrue(found.contains("https://app.example.com/manifest.webmanifest"))
        XCTAssertTrue(found.contains("https://app.example.com/assets/pre.js"))
        for asset in assets {
            XCTAssertEqual(asset.required, ["js", "css"].contains(asset.url.pathExtension))
        }
    }

    func testDiscoversCssUrlsRelativeToStylesheet() {
        let root = URL(string: "https://app.example.com/")!
        let css = URL(string: "https://app.example.com/assets/index.css")!
        let text = #"@import "theme.css"; .a{background:url(../img/bg.png)} .b{src:url('/fonts/x.woff2?v=1#iefix')}"#
        let found = WebsiteModeUpdater.discoverMarkupAssets(text, baseUrl: css, rootUrl: root, fromEntryHtml: false).map { $0.url.absoluteString }
        XCTAssertTrue(found.contains("https://app.example.com/assets/theme.css"))
        XCTAssertTrue(found.contains("https://app.example.com/img/bg.png"))
        XCTAssertTrue(found.contains("https://app.example.com/fonts/x.woff2?v=1"))
    }

    func testDiscoversJavaScriptChunksModuleAndBaseRelative() {
        let root = URL(string: "https://app.example.com/")!
        let module = URL(string: "https://app.example.com/assets/index.js")!
        let text = #"import("./About-1.js");const m=["assets/Home-2.js","assets/Home-2.css"];fetch('/data/x.json')"#
        let found = WebsiteModeUpdater.discoverJavaScriptAssets(text, baseUrl: module, rootUrl: root).map { $0.url.absoluteString }
        XCTAssertTrue(found.contains("https://app.example.com/assets/About-1.js"))
        XCTAssertTrue(found.contains("https://app.example.com/assets/Home-2.js"))
        XCTAssertTrue(found.contains("https://app.example.com/assets/assets/Home-2.js"))
        XCTAssertTrue(found.contains("https://app.example.com/data/x.json"))
    }

    func testRejectsSchemeDowngradeOnSameHostAndPort() {
        let root = URL(string: "https://app.example.com/")!
        XCTAssertNil(WebsiteModeUpdater.sameOriginUrl("http://app.example.com:443/app.js", baseUrl: root, rootUrl: root))
        XCTAssertNil(WebsiteModeUpdater.sameOriginUrl("http://app.example.com/app.js", baseUrl: root, rootUrl: root))
        XCTAssertNotNil(WebsiteModeUpdater.sameOriginUrl("https://app.example.com:443/app.js", baseUrl: root, rootUrl: root))
        let html = #"<script src="http://app.example.com:443/app.js"></script>"#
        XCTAssertTrue(WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true).isEmpty)
    }

    func testMarksJavaScriptCodeReferencesRequiredAcrossCandidates() {
        let root = URL(string: "https://app.example.com/")!
        let module = URL(string: "https://app.example.com/assets/index.js")!
        let assets = WebsiteModeUpdater.discoverJavaScriptAssets(
            #"const a=["./Home-2.js","../x/Abs.css","/assets/Root.mjs","https://app.example.com/assets/Full.js","#
                + #""assets/Bare-1.js","pdf.worker.js","src/foo.js","./logo.png"]"#,
            baseUrl: module,
            rootUrl: root
        )
        var required: [String: Int] = [:]
        for asset in assets {
            XCTAssertFalse(asset.required)
            required[asset.url.path] = asset.requiredCandidates.count
        }
        XCTAssertEqual(required["/assets/Home-2.js"], 1)
        XCTAssertEqual(required["/x/Abs.css"], 1)
        XCTAssertEqual(required["/assets/Root.mjs"], 1)
        XCTAssertEqual(required["/assets/Full.js"], 1)
        // Bare names are tried module- and root-relative but stay best effort.
        XCTAssertEqual(required["/assets/assets/Bare-1.js"], 0)
        XCTAssertEqual(required["/assets/Bare-1.js"], 0)
        XCTAssertEqual(required["/assets/pdf.worker.js"], 0)
        XCTAssertEqual(required["/src/foo.js"], 0)
        XCTAssertEqual(required["/assets/logo.png"], 0)
    }

    func testNeverDiscoversVideoOrAudio() {
        let root = URL(string: "https://app.example.com/")!
        let html = #"<video src="/media/intro.mp4"></video><audio src="/a.mp3"></audio><source src="/b.webm">"#
            + #"<source src="/c.MOV"><audio src="/d.m4a"></audio><audio src="/e.ogg"></audio><audio src="/f.wav"></audio>"#
            + #"<img src="/g.png">"#
        XCTAssertEqual(WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true).count, 1)
        let js = "const v=['./intro.mp4','./a.mp3','./b.webm','./c.mov','./d.m4a','./e.ogg','./f.wav','./g.png']"
        let found = WebsiteModeUpdater.discoverJavaScriptAssets(js, baseUrl: root, rootUrl: root).map(\.url.absoluteString)
        XCTAssertEqual(found, ["https://app.example.com/g.png"])
        // Media stays network loaded, so absolute media URLs are not rewritten either.
        let video = #"<video src="https://app.example.com/intro.mp4"></video>"#
        XCTAssertEqual(WebsiteModeUpdater.rewriteAbsoluteAssetUrls(video, baseUrl: root, rootUrl: root), video)
    }

    func testDetectsHtmlFallbackForCode() {
        let js = URL(string: "https://app.example.com/assets/a.js")!
        let css = URL(string: "https://app.example.com/assets/a.css")!
        let png = URL(string: "https://app.example.com/a.png")!
        func response(_ body: String, _ type: String) -> WebsiteModeUpdater.FetchResponse {
            WebsiteModeUpdater.FetchResponse(statusCode: 200, data: Data(body.utf8), contentType: type)
        }
        XCTAssertTrue(WebsiteModeUpdater.isHtmlFallback(js, response: response("export{}", "text/html; charset=utf-8")))
        XCTAssertTrue(WebsiteModeUpdater.isHtmlFallback(js, response: response("  \n<!DOCTYPE html><html>", "application/octet-stream")))
        XCTAssertTrue(WebsiteModeUpdater.isHtmlFallback(css, response: response("\u{FEFF}<HTML lang=en>", "")))
        XCTAssertFalse(WebsiteModeUpdater.isHtmlFallback(js, response: response("export{}", "text/javascript")))
        XCTAssertFalse(WebsiteModeUpdater.isHtmlFallback(png, response: response("<!doctype html>", "text/html")))
    }

    func testRewritesAbsoluteSameOriginAssetUrlsInMarkup() {
        let root = URL(string: "https://app.example.com/")!
        let html = #"<script src="https://app.example.com/assets/app.js"></script>"# +
            #"<link rel=stylesheet href='https://app.example.com/assets/app.css?v=2'>"# +
            #"<img srcset="https://app.example.com/a.png 1x, /b.png 2x, https://cdn.other.com/c.png 3x">"# +
            #"<a href="https://app.example.com/about">x</a>"# +
            #"<script src="https://cdn.other.com/x.js"></script><script src="http://app.example.com/old.js"></script>"#
        let expected = #"<script src="/assets/app.js"></script>"# +
            #"<link rel=stylesheet href='/assets/app.css?v=2'>"# +
            #"<img srcset="/a.png 1x, /b.png 2x, https://cdn.other.com/c.png 3x">"# +
            #"<a href="https://app.example.com/about">x</a>"# +
            #"<script src="https://cdn.other.com/x.js"></script><script src="http://app.example.com/old.js"></script>"#
        XCTAssertEqual(WebsiteModeUpdater.rewriteAbsoluteAssetUrls(html, baseUrl: root, rootUrl: root), expected)

        let css = URL(string: "https://app.example.com/assets/app.css")!
        let cssText = #"@import "https://app.example.com/assets/theme.css"; "# +
            #".a{background:url(https://app.example.com/img/bg.png)} .b{src:url('//app.example.com/f.woff2#iefix')}"#
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(cssText, baseUrl: css, rootUrl: root),
            #"@import "/assets/theme.css"; .a{background:url(/img/bg.png)} .b{src:url('/f.woff2#iefix')}"#
        )
    }

    func testLocalPathRejectsTraversal() throws {
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/")!), "index.html")
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/docs/")!), "docs/index.html")
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/assets/a%20b.js?x=1")!), "assets/a b.js")
        XCTAssertThrowsError(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/a/%2e%2e/b.js")!))
        XCTAssertThrowsError(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/a/%2Fetc.js")!))
    }

    func testRebaseKeepsPathOnDownloadBase() {
        let asset = URL(string: "https://app.example.com/assets/a.js?v=2")!
        XCTAssertEqual(WebsiteModeUpdater.rebase(asset, downloadBase: nil), asset)
        XCTAssertEqual(
            WebsiteModeUpdater.rebase(asset, downloadBase: URL(string: "https://cdn.example.com/site/")!).absoluteString,
            "https://cdn.example.com/site/assets/a.js?v=2"
        )
        XCTAssertEqual(
            WebsiteModeUpdater.rebase(asset, downloadBase: URL(string: "https://cdn.example.com/site/?token=abc")!).absoluteString,
            "https://cdn.example.com/site/assets/a.js?token=abc&v=2"
        )
    }

    // MARK: - Download

    func testDownloadsWebsiteIntoFolder() throws {
        let site = FakeSite()
        let html = #"<html><script type=module src="/assets/index.js"></script><link rel=stylesheet href="/assets/index.css">"# +
            #"<link rel=icon href="/missing.ico"></html>"#
        site.put("https://app.example.com/assets/index.js", "import('./chunk.js');const d=['assets/chunk.css']", "application/javascript")
        site.put("https://app.example.com/assets/chunk.js", "export const a=1", "text/javascript")
        site.put("https://app.example.com/assets/chunk.css", ".a{}", "text/css")
        site.put("https://app.example.com/assets/index.css", ".b{background:url(./bg.png)}", "text/css")
        site.put("https://app.example.com/assets/bg.png", "PNG", "image/png")

        let dir = tempRoot.appendingPathComponent("site", isDirectory: true)
        let result = try makeUpdater(site).downloadWebsite(entryHtml: Data(html.utf8), websiteUrl: URL(string: "https://app.example.com/")!, downloadBase: nil, targetDir: dir)

        XCTAssertEqual(result.fileCount, 6)
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8), html)
        for path in ["assets/index.js", "assets/chunk.js", "assets/chunk.css", "assets/bg.png"] {
            XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent(path).path), path)
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("missing.ico").path))
    }

    func testDownloadFailsWhenRequiredScriptIsMissing() {
        let html = Data(#"<script src="/assets/gone.js"></script>"#.utf8)
        XCTAssertThrowsError(try makeUpdater(FakeSite()).downloadWebsite(
            entryHtml: html,
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("broken", isDirectory: true)
        ))
    }

    func testDownloadRewritesAbsoluteUrlsInHtmlAndCssButNotJs() throws {
        let site = FakeSite()
        let html = #"<script type=module src="https://app.example.com/assets/index.js"></script>"# +
            #"<link rel=stylesheet href="https://app.example.com/assets/index.css">"#
        let js = "fetch('https://app.example.com/api/data.json')"
        site.put("https://app.example.com/assets/index.js", js, "application/javascript")
        site.put("https://app.example.com/assets/index.css", ".b{background:url(https://app.example.com/bg.png)}", "text/css")
        site.put("https://app.example.com/bg.png", "PNG", "image/png")
        let dir = tempRoot.appendingPathComponent("absolute", isDirectory: true)
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: dir
        )
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            #"<script type=module src="/assets/index.js"></script><link rel=stylesheet href="/assets/index.css">"#
        )
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("assets/index.css"), encoding: .utf8),
            ".b{background:url(/bg.png)}"
        )
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("assets/index.js"), encoding: .utf8), js)
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("bg.png").path))
    }

    func testDownloadFailsWhenJavaScriptChunkIsMissingOnEveryCandidate() {
        let site = FakeSite()
        site.put("https://app.example.com/assets/index.js", "import('./About-1.js');const c=['assets/Home-2.css']", "application/javascript")
        site.put("https://app.example.com/assets/Home-2.css", ".a{}", "text/css")
        XCTAssertThrowsError(try makeUpdater(site).downloadWebsite(
            entryHtml: Data(#"<script src="/assets/index.js"></script>"#.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("race", isDirectory: true)
        )) { error in
            XCTAssertTrue(error.localizedDescription.contains("About-1.js"), error.localizedDescription)
        }
    }

    func testDownloadToleratesMissingCandidateAndNonCodeAssets() throws {
        let site = FakeSite()
        // "assets/Home-2.js" 404s module-relative (/assets/assets/Home-2.js) but exists root-relative.
        site.put(
            "https://app.example.com/assets/index.js",
            "const m=['assets/Home-2.js','assets/missing.png','x/gone.json']",
            "text/javascript"
        )
        site.put("https://app.example.com/assets/Home-2.js", "export{}", "text/javascript")
        let dir = tempRoot.appendingPathComponent("partial", isDirectory: true)
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(#"<script src="/assets/index.js"></script>"#.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: dir
        )
        XCTAssertTrue(site.requested.contains("https://app.example.com/assets/assets/Home-2.js"))
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("assets/Home-2.js").path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("assets/missing.png").path))
    }

    func testDownloadUsesDownloadBaseUrl() throws {
        let site = FakeSite()
        site.put("https://cdn.example.com/v1/assets/index.js", "1", "application/javascript")
        let dir = tempRoot.appendingPathComponent("cdn", isDirectory: true)
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(#"<script src="/assets/index.js"></script>"#.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: URL(string: "https://cdn.example.com/v1")!,
            targetDir: dir
        )
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("assets/index.js").path))
        XCTAssertTrue(site.requested.contains("https://cdn.example.com/v1/assets/index.js"))
        XCTAssertEqual(site.bypassCache["https://cdn.example.com/v1/assets/index.js"], true)
    }

    private func download(_ site: FakeSite, _ html: String, _ name: String, updater: WebsiteModeUpdater? = nil) throws -> URL {
        let dir = tempRoot.appendingPathComponent(name, isDirectory: true)
        try (updater ?? makeUpdater(site)).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: dir
        )
        return dir
    }

    private func exists(_ dir: URL, _ path: String) -> Bool {
        FileManager.default.fileExists(atPath: dir.appendingPathComponent(path).path)
    }

    func testDownloadSkipsOptionalAssetsOnAnyFailure() throws {
        let site = FakeSite()
        site.put("https://app.example.com/assets/index.js", "const m=['assets/data.json','pdf.worker.js']", "text/javascript")
        site.put("https://app.example.com/manifest.webmanifest", "", "text/plain", status: 500)
        site.errors["https://app.example.com/icon.png"] = "Cross-origin redirect blocked"
        site.errors["https://app.example.com/big.png"] = "Asset too large"
        site.errors["https://app.example.com/assets/data.json"] = "timeout"
        site.put("https://app.example.com/assets/pdf.worker.js", "<!doctype html><html></html>", "text/html")
        site.put("https://app.example.com/ok.png", "PNG", "image/png")
        let updater = makeUpdater(site)
        var logs: [String] = []
        updater.log = { logs.append($0) }
        let html = #"<script src="/assets/index.js"></script><link rel=manifest href="/manifest.webmanifest">"#
            + #"<link rel=icon href="/icon.png"><img src="/big.png"><img src="/ok.png">"#
        let dir = tempRoot.appendingPathComponent("optional", isDirectory: true)
        let result = try updater.downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: dir
        )
        XCTAssertEqual(result.fileCount, 3)
        XCTAssertTrue(exists(dir, "ok.png"))
        XCTAssertFalse(exists(dir, "assets/pdf.worker.js"))
        XCTAssertFalse(exists(dir, "manifest.webmanifest"))
        XCTAssertGreaterThanOrEqual(logs.count, 5)
    }

    func testDownloadFailsWhenRequiredAssetFailsInAnyWay() {
        let html = #"<script src="/assets/index.js"></script>"#

        let serverError = FakeSite()
        serverError.put("https://app.example.com/assets/index.js", "", "text/plain", status: 503)
        XCTAssertThrowsError(try download(serverError, html, "e1"))

        let network = FakeSite()
        network.errors["https://app.example.com/assets/index.js"] = "offline"
        XCTAssertThrowsError(try download(network, html, "e2"))

        // SPA fallback: index.html served with 200 for a missing script.
        let fallback = FakeSite()
        fallback.put("https://app.example.com/assets/index.js", "<!DOCTYPE html><html></html>", "text/html")
        XCTAssertThrowsError(try download(fallback, html, "e3")) { error in
            XCTAssertTrue(error.localizedDescription.contains("HTML fallback"), error.localizedDescription)
        }

        // A required JS chunk answered with the HTML fallback counts as missing.
        let chunk = FakeSite()
        chunk.put("https://app.example.com/assets/index.js", "import('./About-1.js')", "text/javascript")
        chunk.put("https://app.example.com/assets/About-1.js", "\n <html><body></body></html>", "application/javascript")
        XCTAssertThrowsError(try download(chunk, html, "e4")) { error in
            XCTAssertTrue(error.localizedDescription.contains("About-1.js"), error.localizedDescription)
        }
    }

    func testDownloadRewritesSavedAbsoluteUrlsInJavaScript() throws {
        let site = FakeSite()
        let js = #"const a="https://app.example.com/assets/logo.png";const b='https://app.example.com/assets/missing.png';"#
            + "fetch('https://app.example.com/api/users');fetch(`https://app.example.com/data/x.json`);"
            + "const c='https://cdn.other.com/assets/logo.png'"
        site.put("https://app.example.com/assets/index.js", js, "text/javascript")
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png")
        site.put("https://app.example.com/data/x.json", "{}", "application/json")
        let dir = try download(site, #"<script src="/assets/index.js"></script>"#, "jsrewrite")
        XCTAssertTrue(exists(dir, "data/x.json"))
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("assets/index.js"), encoding: .utf8),
            #"const a="/assets/logo.png";const b='https://app.example.com/assets/missing.png';"#
                + "fetch('https://app.example.com/api/users');fetch(`https://app.example.com/data/x.json`);"
                + "const c='https://cdn.other.com/assets/logo.png'"
        )
    }

    func testDownloadDoesNotRewriteSkippedAssetsInMarkup() throws {
        let site = FakeSite()
        let html = #"<link rel=icon href="https://app.example.com/missing.ico"><img src="https://app.example.com/ok.png">"#
        site.put("https://app.example.com/ok.png", "PNG", "image/png")
        let dir = try download(site, html, "skipped")
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            #"<link rel=icon href="https://app.example.com/missing.ico"><img src="/ok.png">"#
        )
    }

    func testDownloadFailsOverTotalByteBudget() {
        let site = FakeSite()
        site.put("https://app.example.com/a.png", "0123456789", "image/png")
        site.put("https://app.example.com/b.png", "0123456789", "image/png")
        let html = #"<img src="/a.png"><img src="/b.png">"#
        let updater = makeUpdater(site)
        updater.totalBytesBudget = html.utf8.count + 15
        XCTAssertThrowsError(try download(site, html, "budget", updater: updater)) { error in
            XCTAssertTrue(error.localizedDescription.contains("budget"), error.localizedDescription)
        }
        XCTAssertEqual(WebsiteModeUpdater.maxTotalBytes, 300 * 1024 * 1024)
    }

    func testDownloadFailsWhenSingleAssetExceedsMaxBytes() {
        let site = FakeSite()
        site.put("https://app.example.com/big.png", String(repeating: "x", count: 20), "image/png")
        let updater = makeUpdater(site)
        updater.maxAssetBytes = 10
        let html = #"<img src="/big.png">"#
        XCTAssertThrowsError(try download(site, html, "bigasset", updater: updater)) { error in
            XCTAssertTrue(error.localizedDescription.contains("Asset too large"), error.localizedDescription)
        }
        XCTAssertEqual(WebsiteModeUpdater.maxAssetBytes, 100 * 1024 * 1024)
    }

    func testDownloadFailsWhenMoreThan1000AssetsReferenced() {
        var html = "<html>"
        let site = FakeSite()
        for index in 0..<1001 {
            let path = "/a\(index).png"
            html += #"<img src="\#(path)">"#
            site.put("https://app.example.com\(path)", "p", "image/png")
        }
        html += "</html>"
        XCTAssertThrowsError(try download(site, html, "manyassets")) { error in
            XCTAssertTrue(error.localizedDescription.contains("more than 1000 assets"), error.localizedDescription)
        }
        XCTAssertEqual(WebsiteModeUpdater.maxAssetCount, 1000)
    }

    func testDownloadFailsOnCaseInsensitivePathCollisionWithDifferentBytes() {
        let site = FakeSite()
        site.put("https://app.example.com/assets/App.png", "one", "image/png")
        site.put("https://app.example.com/assets/app.png", "two", "image/png")
        XCTAssertThrowsError(try download(site, #"<img src="/assets/App.png"><img src="/assets/app.png">"#, "c1")) { error in
            XCTAssertTrue(error.localizedDescription.contains("collision"), error.localizedDescription)
        }

        let query = FakeSite()
        query.put("https://app.example.com/a.css?v=1", ".a{}", "text/css")
        query.put("https://app.example.com/a.css?v=2", ".b{}", "text/css")
        let html = #"<link rel=stylesheet href="/a.css?v=1"><link rel=stylesheet href="/a.css?v=2">"#
        XCTAssertThrowsError(try download(query, html, "c2"))
    }

    func testDownloadAcceptsSamePathWithSameBytes() throws {
        let site = FakeSite()
        site.put("https://app.example.com/a.css?v=1", ".a{}", "text/css")
        site.put("https://app.example.com/a.css?v=2", ".a{}", "text/css")
        site.put("https://app.example.com/assets/Logo.png", "PNG", "image/png")
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png")
        let html = #"<link rel=stylesheet href="/a.css?v=1"><link rel=stylesheet href="/a.css?v=2">"#
            + #"<img src="/assets/Logo.png"><img src="/assets/logo.png">"#
        let dir = try download(site, html, "same")
        XCTAssertTrue(exists(dir, "a.css"))
        // The case variant is written too on a case-sensitive file system; it must not fail either way.
        XCTAssertTrue(exists(dir, "assets/Logo.png"))
    }

    func testFetchLiveResponseCallsEndpointWithAppId() throws {
        let site = FakeSite()
        site.put(
            "https://plugin.capgo.app/website_live?app_id=com.example.app",
            #"{"allowed":true,"mode":"website","website_url":"https://app.example.com/"}"#,
            "application/json"
        )
        let updater = makeUpdater(site)
        XCTAssertTrue(try updater.fetchLiveResponse(appId: "com.example.app").isWebsiteUpdateAllowed)
        // The live check carries no cache-bypass header (edge cacheable); website files bypass caches.
        XCTAssertEqual(site.bypassCache["https://plugin.capgo.app/website_live?app_id=com.example.app"], false)
        XCTAssertThrowsError(try updater.fetchLiveResponse(appId: "unknown.app"))
    }

    // MARK: - State

    func testThrottlesUsingCheckInterval() {
        let updater = makeUpdater(FakeSite())
        XCTAssertFalse(updater.isThrottled(nowMs: 1_000))
        updater.recordCheck(nowMs: 1_000, response: parse(#"{"allowed":true,"mode":"website","check_interval_seconds":600}"#))
        XCTAssertTrue(updater.isThrottled(nowMs: 1_000 + 599_000))
        XCTAssertFalse(updater.isThrottled(nowMs: 1_000 + 600_000))
        XCTAssertFalse(updater.isThrottled(nowMs: 500))
        XCTAssertFalse(updater.lastKnownModeIsCapgo)
        updater.recordCheck(nowMs: 2_000, response: WebsiteModeUpdater.LiveResponse.parse(Data(#"{"allowed":false,"mode":"capgo"}"#.utf8)))
        // Missing interval falls back to the 300 s floor.
        XCTAssertTrue(updater.isThrottled(nowMs: 2_000 + 299_000))
        XCTAssertFalse(updater.isThrottled(nowMs: 2_000 + 300_000))
        XCTAssertTrue(updater.lastKnownModeIsCapgo)
    }

    func testRemembersFailedWebsiteVersions() {
        let updater = makeUpdater(FakeSite())
        updater.markFailedVersion("web-aaaaaaaaaaaa")
        updater.markFailedVersion("1.0.0")
        XCTAssertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa"))
        XCTAssertFalse(updater.isFailedVersion("1.0.0"))
        for index in 0..<(WebsiteModeUpdater.maxFailedVersions + 5) {
            updater.markFailedVersion(String(format: "web-%012d", index))
        }
        XCTAssertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa"))
        XCTAssertTrue(updater.isFailedVersion(String(format: "web-%012d", WebsiteModeUpdater.maxFailedVersions + 4)))
    }

    func testFailedWebsiteVersionsExpireAfterOneDay() {
        let updater = makeUpdater(FakeSite())
        let day = WebsiteModeUpdater.failedVersionTtlMs
        updater.markFailedVersion("web-aaaaaaaaaaaa", nowMs: 1_000)
        XCTAssertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: 1_000))
        XCTAssertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: 1_000 + day - 1))
        XCTAssertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: 1_000 + day))
        // Clock moved backwards: retry rather than block.
        XCTAssertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: 500))
        // Expired entries are dropped when a new failure is recorded.
        updater.markFailedVersion("web-bbbbbbbbbbbb", nowMs: 1_000 + day)
        XCTAssertEqual(defaults.string(forKey: WebsiteModeUpdater.failedVersionsKey), "web-bbbbbbbbbbbb:\(1_000 + day)")
        // Legacy entries without a timestamp are retried.
        defaults.set("web-cccccccccccc", forKey: WebsiteModeUpdater.failedVersionsKey)
        XCTAssertFalse(updater.isFailedVersion("web-cccccccccccc", nowMs: 1_000))
    }
    func testAutoNotifyReadyOnlyForWebsiteBundlesFromTheAppOrigin() {
        let app = URL(string: "capacitor://localhost")
        let error = URL(string: "capacitor://localhost/error.html")
        func check(_ mode: Bool, _ auto: Bool, _ version: String?, _ page: String?) -> Bool {
            WebsiteModeUpdater.shouldAutoNotifyReady(
                websiteMode: mode,
                autoNotifyReady: auto,
                currentVersion: version,
                pageUrl: page.flatMap { URL(string: $0) },
                appUrl: app,
                errorUrl: error
            )
        }
        XCTAssertTrue(check(true, true, "web-0123456789ab", "capacitor://localhost/"))
        XCTAssertTrue(check(true, true, "web-0123456789ab", "capacitor://localhost/a?b=1#c"))
        XCTAssertFalse(check(false, true, "web-0123456789ab", "capacitor://localhost/"))
        XCTAssertFalse(check(true, false, "web-0123456789ab", "capacitor://localhost/"))
        XCTAssertFalse(check(true, true, "1.0.0", "capacitor://localhost/"))
        XCTAssertFalse(check(true, true, "builtin", "capacitor://localhost/"))
        XCTAssertFalse(check(true, true, nil, "capacitor://localhost/"))
    }

    func testAutoNotifyReadySkipsFailedOrForeignLoads() {
        let app = URL(string: "capacitor://localhost")
        let error = URL(string: "capacitor://localhost/error.html")
        func check(_ page: String?) -> Bool {
            WebsiteModeUpdater.shouldAutoNotifyReady(
                websiteMode: true,
                autoNotifyReady: true,
                currentVersion: "web-0123456789ab",
                pageUrl: page.flatMap { URL(string: $0) },
                appUrl: app,
                errorUrl: error
            )
        }
        XCTAssertFalse(check("capacitor://localhost/error.html"))
        XCTAssertFalse(check("capacitor://localhost/error.html?x=1"))
        XCTAssertFalse(check("about:blank"))
        XCTAssertFalse(check("file:///var/app/public/error.html"))
        XCTAssertFalse(check("https://app.example.com/"))
        XCTAssertFalse(check(nil))
    }

    func testWebsiteTelemetryUrlStaysBlankUntilCapgoMode() {
        let url = "https://stats.example.com"
        XCTAssertEqual(CapacitorUpdaterPlugin.websiteTelemetryUrl(url, websiteMode: true, capgoMode: false), "")
        XCTAssertEqual(CapacitorUpdaterPlugin.websiteTelemetryUrl(url, websiteMode: true, capgoMode: true), url)
        XCTAssertEqual(CapacitorUpdaterPlugin.websiteTelemetryUrl(url, websiteMode: false, capgoMode: false), url)
    }

    func testAutoReadyScriptCallsNotifyAppReadyOnlyAfterContent() {
        let script = WebsiteModeUpdater.autoReadyScript
        XCTAssertTrue(script.contains("Plugins.CapacitorUpdater"))
        XCTAssertTrue(script.contains("notifyAppReady()"))
        XCTAssertTrue(script.contains("document.readyState==='complete'&&hasContent()&&call"))
        XCTAssertTrue(script.contains("cap.nativePromise('CapacitorUpdater','notifyAppReady',{})"))
        XCTAssertFalse(script.contains("\n"))
        // Text only counts when its parent element is rendered (innerText includes text under an opacity:0 shell).
        XCTAssertFalse(script.contains("innerText"))
        XCTAssertTrue(script.contains("document.createTreeWalker(b,NodeFilter.SHOW_TEXT,null,false)"))
        XCTAssertTrue(script.contains("var p=t.parentElement||t.parentNode;"))
        XCTAssertTrue(script.contains("!/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/i.test(p.nodeName)"))
        // Text is measured with a Range (a display:contents parent has no box) plus the parent visibility chain.
        XCTAssertTrue(script.contains("var g=document.createRange();g.selectNodeContents(t);"))
        XCTAssertTrue(script.contains("if(sized(g.getBoundingClientRect())&&vis(p)){return true;}"))
        // Media and form elements only count when rendered.
        XCTAssertTrue(script.contains("getBoundingClientRect()"))
        XCTAssertTrue(script.contains("if(s.visibility==='hidden'||s.visibility==='collapse'){return false;}"))
        // display:none and opacity 0 are checked on the element and every ancestor (opacity is not inherited).
        XCTAssertTrue(script.contains("for(var n=e;n&&n.nodeType===1;n=n.parentElement)"))
        XCTAssertTrue(script.contains("if(c.display==='none'||parseFloat(c.opacity)===0){return false;}"))
        XCTAssertTrue(script.contains("if(n===document.documentElement){break;}"))
        XCTAssertTrue(script.contains("function sized(r){return r.width>0&&r.height>0;}"))
        XCTAssertTrue(script.contains("function shown(e){return sized(e.getBoundingClientRect())&&vis(e);}"))
        XCTAssertTrue(script.contains("if(shown(els[i])){return true;}"))
        XCTAssertFalse(script.contains("return !!b.querySelector("))
    }

    // MARK: - HTML comments

    func testStripHtmlComments() {
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!-- x -->b"), "a b")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!--\n<script src=\"/x.js\"></script>\n-->b<!--c-->d"), "a b d")
        // An unterminated comment comments out the rest of the document.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!-- <script src=\"/x.js\">"), "a ")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("no comment"), "no comment")
        // "<!--" inside a quoted attribute value or a raw text element (script, style) is text, not a comment.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<p title=\"<!--\">Hello</p><script src=\"/app.js\"></script>"), "<p title=\"<!--\">Hello</p><script src=\"/app.js\"></script>")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<p title='a<!--b'>x</p><!--c-->d"), "<p title='a<!--b'>x</p> d")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<script>var s=\"<!--\";</script><script src=\"/app.js\"></script>"), "<script>var s=\"<!--\";</script><script src=\"/app.js\"></script>")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<style>/* <!-- */</style><!-- <script src=\"/old.js\"></script> --><b>x</b>"), "<style>/* <!-- */</style> <b>x</b>")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<SCRIPT>a=\"<!--\"</SCRIPT><!--x-->y"), "<SCRIPT>a=\"<!--\"</SCRIPT> y")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<p title=it's><!--x-->z"), "<p title=it's> z")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a < b <!--x--> c"), "a < b   c")
        // Raw text the browser never parses as markup is blanked; start tags keep their attributes.
        XCTAssertEqual(
            WebsiteModeUpdater.stripHtmlComments("<textarea name=\"t\"><script src=\"/old.js\"></script></textarea><img src=\"/a.png\">"),
            "<textarea name=\"t\"> </textarea><img src=\"/a.png\">"
        )
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<TITLE><link href=\"/old.css\"></TITLE>x"), "<TITLE> </TITLE>x")
        XCTAssertEqual(
            WebsiteModeUpdater.stripHtmlComments("<noscript><img src=\"/c.png\"></noscript><style>a{background:url(/b.png)}</style>"),
            "<noscript> </noscript><style>a{background:url(/b.png)}</style>"
        )
        // An end tag needs the whole name followed by whitespace, "/" or ">".
        XCTAssertEqual(
            WebsiteModeUpdater.stripHtmlComments("<script>const s=\"</scriptx>\";</script><!--x-->y"),
            "<script>const s=\"</scriptx>\";</script> y"
        )
        XCTAssertEqual(
            WebsiteModeUpdater.stripHtmlComments("<textarea></textareax><img src=\"/x.png\"></textarea >z"),
            "<textarea> </textarea >z"
        )
    }

    func testRawTextBodiesAreNotDiscovered() {
        let html = "<textarea><script src=\"/old.js\"></script></textarea><title><link rel=stylesheet href=\"/old.css\"></title>" +
            "<style>body{background:url(/bg.png)}</style><script src=\"/app.js\"></script>"
        let root = URL(string: "https://app.example.com/")!
        let urls = WebsiteModeUpdater.discoverMarkupAssets(
            WebsiteModeUpdater.stripHtmlComments(html),
            baseUrl: root,
            rootUrl: root,
            fromEntryHtml: true
        ).map { $0.url.absoluteString }
        XCTAssertTrue(urls.contains("https://app.example.com/app.js"))
        XCTAssertTrue(urls.contains("https://app.example.com/bg.png"))
        XCTAssertFalse(urls.contains("https://app.example.com/old.js"))
        XCTAssertFalse(urls.contains("https://app.example.com/old.css"))
    }

    func testCommentedOutAssetsAreNotDiscoveredOrRequired() throws {
        let site = FakeSite()
        let html = "<!-- <script src=\"/old.js\"></script>\n<link rel=stylesheet href=\"/old.css\"> -->" +
            "<script src=\"/app.js\"></script><!-- <a href=\"/old.html\">x</a> --><a href=\"/about.html\">a</a>"
        // /old.js, /old.css and /old.html 404 (FakeSite default); the crawl must not request or require them.
        site.put("https://app.example.com/app.js", "console.log(1)", "application/javascript")
        site.put("https://app.example.com/about.html", "<!--<script src=\"/gone.js\"></script>--><img src=\"/a.png\">", "text/html")
        site.put("https://app.example.com/a.png", "PNG", "image/png")
        let dir = tempRoot.appendingPathComponent("comments", isDirectory: true)
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: dir
        )
        XCTAssertTrue(site.requested.contains("https://app.example.com/app.js"))
        XCTAssertTrue(site.requested.contains("https://app.example.com/a.png"))
        for stale in ["old.js", "old.css", "old.html", "gone.js"] {
            XCTAssertFalse(site.requested.contains("https://app.example.com/\(stale)"), stale)
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("app.js").path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("a.png").path))
        // The rewrite pass leaves the comment in the saved HTML.
        XCTAssertTrue(try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8).contains("<!-- <script src=\"/old.js\">"))
    }

    // MARK: - Gaps ported from the website updater

    func testDiscoversSvgSpriteAndImageHrefs() {
        let root = URL(string: "https://app.example.com/")!
        let html = #"<svg><use href="/icons.svg#home"></use><use xlink:href='/legacy.svg#x'></use>"# +
            ##"<image href="/img/logo.png"/><use href="#local"></use></svg>"##
        let found = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true).map(\.url.absoluteString)
        XCTAssertEqual(
            Set(found),
            ["https://app.example.com/icons.svg", "https://app.example.com/legacy.svg", "https://app.example.com/img/logo.png"]
        )
        XCTAssertEqual(found.count, 3)
    }

    func testDiscoversLinkedStaticPagesOnlyFromEntryHtml() {
        let root = URL(string: "https://app.example.com/")!
        let html = #"<a href="/about.html">About</a><a class=x href='docs/guide.htm#top'>Guide</a>"# +
            #"<a href="/dashboard">SPA route</a><a href="https://other.com/x.html">Ext</a><area href="/map.html">"#
        let assets = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true)
        XCTAssertEqual(
            Set(assets.map(\.url.absoluteString)),
            ["https://app.example.com/about.html", "https://app.example.com/docs/guide.htm", "https://app.example.com/map.html"]
        )
        XCTAssertTrue(assets.allSatisfy { !$0.required })
        // Pages are not crawled transitively.
        XCTAssertTrue(WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: false).isEmpty)
    }

    func testDownloadBundlesLinkedPagesWithTheirAssets() throws {
        let site = FakeSite()
        let html = #"<html><body><a href="https://app.example.com/about.html">About</a><a href="/missing.html">X</a>"# +
            #"<a href="https://app.example.com/route">R</a></body></html>"#
        site.put("https://app.example.com/about.html", #"<img src="img/team.png"><a href="/deeper.html">D</a>"#, "text/html")
        site.put("https://app.example.com/img/team.png", "PNG", "image/png")
        site.put("https://app.example.com/deeper.html", "<p>deep</p>", "text/html")
        // SPA hosts answer unknown pages with the entry HTML.
        site.put("https://app.example.com/missing.html", html, "text/html")

        let dir = tempRoot.appendingPathComponent("pages", isDirectory: true)
        let result = try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8), websiteUrl: URL(string: "https://app.example.com/")!, downloadBase: nil, targetDir: dir
        )

        XCTAssertEqual(result.fileCount, 3)
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("about.html").path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent("img/team.png").path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("missing.html").path))
        XCTAssertFalse(site.requested.contains("https://app.example.com/deeper.html"))
        let index = try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8)
        XCTAssertTrue(index.contains(#"<a href="/about.html">"#))
        XCTAssertTrue(index.contains(#"<a href="https://app.example.com/route">"#))
    }

    func testDownloadReportsNeverDecreasingProgress() throws {
        let site = FakeSite()
        let html = #"<script src="/a.js"></script><link rel=stylesheet href="/b.css">"#
        site.put("https://app.example.com/a.js", "import('./c.js');import('./d.js')", "application/javascript")
        site.put("https://app.example.com/b.css", ".a{}", "text/css")
        site.put("https://app.example.com/c.js", "1", "text/javascript")
        site.put("https://app.example.com/d.js", "2", "text/javascript")
        var progress: [Int] = []
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("progress", isDirectory: true)
        ) { progress.append($0) }
        XCTAssertFalse(progress.isEmpty)
        XCTAssertTrue(progress.allSatisfy { (5...95).contains($0) })
        XCTAssertEqual(progress, progress.sorted())
        XCTAssertEqual(Set(progress).count, progress.count)
        XCTAssertEqual(WebsiteModeUpdater.crawlPercent(processed: 4, remaining: 0), 95)
        XCTAssertEqual(WebsiteModeUpdater.crawlPercent(processed: 0, remaining: 0), 5)
    }

    func testSrcsetAcceptsAnyWhitespaceBeforeDescriptor() {
        let root = URL(string: "https://app.example.com/")!
        let html = "<img srcset=\"/a.png\t1x,\n/b.png\n2x\">"
        let found = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: false).map(\.url.absoluteString)
        XCTAssertEqual(found, ["https://app.example.com/a.png", "https://app.example.com/b.png"])
    }

    func testWebsiteModeKeepsUrlPathAfterReloadByDefault() {
        XCTAssertTrue(WebsiteModeUpdater.defaultKeepUrlPathAfterReload(websiteMode: true))
        XCTAssertFalse(WebsiteModeUpdater.defaultKeepUrlPathAfterReload(websiteMode: false))
    }

    // MARK: - Review fixes

    func testEffectiveBaseUrlHonorsOnlySameOriginBase() {
        let root = URL(string: "https://app.example.com/")!
        func base(_ html: String) -> String {
            WebsiteModeUpdater.effectiveBaseUrl(html, documentUrl: root, rootUrl: root).absoluteString
        }
        XCTAssertEqual(base("<html><img src=a.png></html>"), "https://app.example.com/")
        XCTAssertEqual(base(#"<head><base href="/static/"></head>"#), "https://app.example.com/static/")
        // A commented-out base is ignored, like the browser does.
        XCTAssertEqual(base(#"<head><!-- <base href="/old/"> --><base href="/static/"></head>"#), "https://app.example.com/static/")
        XCTAssertEqual(base(#"<head><!-- <base href="/old/"> --></head>"#), "https://app.example.com/")
        XCTAssertEqual(base("<BASE target=_self HREF='https://app.example.com/v2/#x'>"), "https://app.example.com/v2/")
        // Another origin (or a scheme downgrade) is ignored: the crawler never fetches from it.
        XCTAssertEqual(base(#"<base href="https://cdn.evil.com/">"#), "https://app.example.com/")
        XCTAssertEqual(base(#"<base href="http://app.example.com/x/">"#), "https://app.example.com/")
        XCTAssertEqual(base("<base target=_blank>"), "https://app.example.com/")
    }

    func testDownloadResolvesEntryAssetsAgainstBaseHref() throws {
        let site = FakeSite()
        site.put("https://app.example.com/static/app.js", "export{}", "text/javascript")
        site.put("https://app.example.com/static/logo.png", "PNG", "image/png")
        let html = #"<html><head><base href="https://app.example.com/static/"></head>"#
            + #"<script src="app.js"></script><img src="logo.png"></html>"#
        let dir = try download(site, html, "base")
        XCTAssertTrue(exists(dir, "static/app.js"))
        XCTAssertTrue(exists(dir, "static/logo.png"))
        XCTAssertFalse(site.requested.contains("https://app.example.com/app.js"))
        // The installed base keeps relative refs resolving to the same bundle paths.
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            #"<html><head><base href="/static/"></head><script src="app.js"></script><img src="logo.png"></html>"#
        )
    }

    func testDownloadIgnoresCrossOriginBaseHref() throws {
        let site = FakeSite()
        site.put("https://app.example.com/app.js", "export{}", "text/javascript")
        let html = #"<base href="https://cdn.evil.com/"><script src="app.js"></script>"#
        let dir = try download(site, html, "evilbase")
        XCTAssertTrue(exists(dir, "app.js"))
        XCTAssertTrue(site.requested.allSatisfy { $0.hasPrefix("https://app.example.com/") }, "\(site.requested)")
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8), html)
    }

    func testDownloadChargesBytesOfFailedOptionalTransfers() throws {
        let html = #"<img src="/a.png"><img src="/b.png">"#
        let site = FakeSite()
        site.transferErrors["https://app.example.com/a.png"] = ("Asset too large", 40)
        site.transferErrors["https://app.example.com/b.png"] = ("connection reset", 40)
        let updater = makeUpdater(site)
        updater.totalBytesBudget = html.utf8.count + 60
        XCTAssertThrowsError(try download(site, html, "chargefail", updater: updater)) { error in
            XCTAssertTrue(error.localizedDescription.contains("budget"), error.localizedDescription)
        }

        // A rejection that read no body (declared size, network error) charges nothing.
        let declared = FakeSite()
        declared.errors["https://app.example.com/a.png"] = "Asset too large"
        declared.transferErrors["https://app.example.com/b.png"] = ("Asset too large", 0)
        let zero = makeUpdater(declared)
        zero.totalBytesBudget = html.utf8.count
        let result = try zero.downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: URL(string: "https://app.example.com/")!,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("chargezero", isDirectory: true)
        )
        XCTAssertEqual(result.fileCount, 1)
    }

    func testSavedPathChecksAreCaseSensitive() throws {
        // Only assets/chunk-a.js exists; the required chunk ./Chunk-A.js is not that file.
        let site = FakeSite()
        site.put("https://app.example.com/assets/index.js", "import('./Chunk-A.js')", "text/javascript")
        site.put("https://app.example.com/assets/chunk-a.js", "export{}", "text/javascript")
        let html = #"<script src="/assets/index.js"></script><link rel=modulepreload href="/assets/chunk-a.js">"#
        XCTAssertThrowsError(try download(site, html, "case")) { error in
            XCTAssertTrue(error.localizedDescription.contains("Chunk-A.js"), error.localizedDescription)
        }

        // An absolute URL whose case differs from every written path is not rewritten into the bundle.
        let rewrite = FakeSite()
        rewrite.put("https://app.example.com/assets/index.js", "const a='https://app.example.com/assets/Logo.png'", "text/javascript")
        rewrite.put("https://app.example.com/assets/logo.png", "PNG", "image/png")
        let dir = try download(rewrite, #"<script src="/assets/index.js"></script><img src="/assets/logo.png">"#, "caserewrite")
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("assets/index.js"), encoding: .utf8),
            "const a='https://app.example.com/assets/Logo.png'"
        )
    }

    func testRelativeMediaRefsStayOnTheWebsiteOrigin() throws {
        let root = URL(string: "https://app.example.com/")!
        let page = URL(string: "https://app.example.com/docs/page.html")!
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                #"<video src="intro.mp4#t=5"></video><audio src='/a.mp3'>"#
                    + #"<video src="https://cdn.other.com/v.mp4"></video><img src="logo.png">"#,
                baseUrl: page,
                rootUrl: root
            ),
            #"<video src="https://app.example.com/docs/intro.mp4#t=5"></video><audio src='https://app.example.com/a.mp3'>"#
                + #"<video src="https://cdn.other.com/v.mp4"></video><img src="logo.png">"#
        )
        // Only rewritten to an HTTPS website origin.
        let local = URL(string: "http://localhost:8080/")!
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(#"<video src="/a.mp4">"#, baseUrl: local, rootUrl: local),
            #"<video src="/a.mp4">"#
        )

        let site = FakeSite()
        let dir = try download(site, #"<base href="/m/"><video src="intro.webm"></video>"#, "media")
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            #"<base href="/m/"><video src="https://app.example.com/m/intro.webm"></video>"#
        )
        XCTAssertTrue(site.requested.isEmpty)
    }

    func testDiscoveryFeedsAssetsIncrementally() throws {
        struct Limit: Error {}
        let root = URL(string: "https://app.example.com/")!
        let html = (0..<50).map { #"<img src="/a\#($0).png">"# }.joined()
        var seen: [String] = []
        XCTAssertThrowsError(
            try WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: false) { asset in
                seen.append(asset.url.absoluteString)
                if seen.count == 3 {
                    throw Limit()
                }
            }
        )
        XCTAssertEqual(seen, ["https://app.example.com/a0.png", "https://app.example.com/a1.png", "https://app.example.com/a2.png"])

        // Duplicates do not count toward the limit: 1000 unique assets referenced twice still download.
        let site = FakeSite()
        var many = ""
        for index in 0..<1000 {
            let path = "/a\(index).png"
            many += #"<img src="\#(path)"><img src="\#(path)">"#
            site.put("https://app.example.com\(path)", "p", "image/png")
        }
        let result = try makeUpdater(site).downloadWebsite(
            entryHtml: Data(many.utf8),
            websiteUrl: root,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("dupes", isDirectory: true)
        )
        XCTAssertEqual(result.fileCount, 1001)
    }

    func testSameOriginUrlKeepsEncodedPathAndQuery() {
        let root = URL(string: "https://app.example.com/")!
        XCTAssertEqual(
            WebsiteModeUpdater.sameOriginUrl("https://user:pw@app.example.com/assets/a%20b.js?q=a%26b&x=%2F#frag", baseUrl: root, rootUrl: root)?
                .absoluteString,
            "https://app.example.com/assets/a%20b.js?q=a%26b&x=%2F"
        )
    }

    func testEffectiveBaseUrlAcceptsUnquotedBaseHref() {
        let root = URL(string: "https://app.example.com/")!
        func base(_ html: String) -> String {
            WebsiteModeUpdater.effectiveBaseUrl(html, documentUrl: root, rootUrl: root).absoluteString
        }
        XCTAssertEqual(base("<base href=/app/>"), "https://app.example.com/app/")
        XCTAssertEqual(base("<BASE HREF=https://app.example.com/v2/ target=_self>"), "https://app.example.com/v2/")
        // Same-origin rule still applies to the unquoted form.
        XCTAssertEqual(base("<base href=https://cdn.evil.com/>"), "https://app.example.com/")
        XCTAssertEqual(base("<base href=//cdn.evil.com/x/>"), "https://app.example.com/")
        XCTAssertEqual(base("<base href=http://app.example.com/x/>"), "https://app.example.com/")
        XCTAssertEqual(base(#"<base href="">"#), "https://app.example.com/")
    }

    func testRewriteAbsoluteAssetUrlsRewritesUnquotedBaseHref() {
        let root = URL(string: "https://app.example.com/")!
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://app.example.com/static/>", baseUrl: root, rootUrl: root),
            "<base href=/static/>"
        )
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://app.example.com/static/ target=_self>", baseUrl: root, rootUrl: root),
            "<base href=/static/ target=_self>"
        )
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://cdn.evil.com/static/>", baseUrl: root, rootUrl: root),
            "<base href=https://cdn.evil.com/static/>"
        )
    }

    func testDownloadResolvesEntryAssetsAgainstUnquotedBaseHref() throws {
        let site = FakeSite()
        site.put("https://app.example.com/static/app.js", "export{}", "text/javascript")
        let html = #"<html><head><base href=https://app.example.com/static/></head><script src="app.js"></script></html>"#
        let dir = try download(site, html, "unquotedbase")
        XCTAssertTrue(exists(dir, "static/app.js"))
        XCTAssertFalse(site.requested.contains("https://app.example.com/app.js"))
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            #"<html><head><base href=/static/></head><script src="app.js"></script></html>"#
        )
    }

    func testLocalPathKeepsMalformedEscapesRaw() throws {
        // "100%.png" maps to the same bundle file on both platforms (Android keeps the malformed raw segment;
        // here URL parsing may already encode the stray '%' as %25, which decodes back to it).
        if let url = URL(string: "https://app.example.com/img/100%.png") {
            XCTAssertEqual(try WebsiteModeUpdater.localPath(for: url), "img/100%.png")
        }
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/img/100%25.png")!), "img/100%.png")
        // Bytes that are not valid UTF-8 keep the raw segment (Android does the same).
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/x/%FF.js")!), "x/%FF.js")
        // '+' is not a space in a path; valid escapes in the same segment still decode.
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/a+b%20c.js")!), "a+b c.js")
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/caf%C3%A9.js")!), "caf\u{e9}.js")
        // Supplementary characters (emoji) survive next to an escape; Android must decode them the same way.
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/%F0%9F%98%80%20a.png")!), "\u{1F600} a.png")
        XCTAssertEqual(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/%F0%9F%98%81%20a.png")!), "\u{1F601} a.png")
        // The per-segment decoder itself (Android percentDecodeOrRaw is asserted against these same strings).
        XCTAssertEqual("\u{1F600}%20a.png".removingPercentEncoding, "\u{1F600} a.png")
        XCTAssertEqual("\u{1F601}%20a.png".removingPercentEncoding, "\u{1F601} a.png")
        XCTAssertEqual("a%20\u{1F600}b%C3%A9".removingPercentEncoding, "a \u{1F600}b\u{e9}")
        XCTAssertThrowsError(try WebsiteModeUpdater.localPath(for: URL(string: "https://app.example.com/a/%2e%2e/%FF.js")!))
    }

    func testSameOriginUrlKeepsUnderscoreHostAndPort() throws {
        let root = URL(string: "https://my_app.example.com:8443/")!
        XCTAssertEqual(
            WebsiteModeUpdater.sameOriginUrl("https://u:p@my_app.example.com:8443/x.js?v=%3D1#f", baseUrl: root, rootUrl: root)?.absoluteString,
            "https://my_app.example.com:8443/x.js?v=%3D1"
        )
        XCTAssertNil(WebsiteModeUpdater.sameOriginUrl("https://other_app.example.com:8443/x.js", baseUrl: root, rootUrl: root))
        XCTAssertNil(WebsiteModeUpdater.sameOriginUrl("https://my_app.example.com/x.js", baseUrl: root, rootUrl: root))
    }
}

import CryptoKit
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
        /// Bodies rejected as larger than the limit, with the bytes received before.
        var tooLarge: [String: Int] = [:]
        /// Body limit passed by the crawl for each requested URL.
        var limits: [String: Int] = [:]

        func put(_ url: String, _ body: String, _ contentType: String, status: Int = 200) {
            responses[url] = WebsiteModeUpdater.FetchResponse(statusCode: status, data: Data(body.utf8), contentType: contentType)
        }

        /// `url` answered by `finalUrl` after a same-origin redirect.
        func redirect(_ url: String, to finalUrl: String, _ body: String, _ contentType: String) {
            responses[url] = WebsiteModeUpdater.FetchResponse(
                statusCode: 200, data: Data(body.utf8), contentType: contentType, finalUrl: URL(string: finalUrl)
            )
        }

        func fetch(_ url: URL, bypass: Bool, maxBytes: Int = Int.max) throws -> WebsiteModeUpdater.FetchResponse {
            requested.append(url.absoluteString)
            bypassCache[url.absoluteString] = bypass
            limits[url.absoluteString] = maxBytes
            if let message = errors[url.absoluteString] {
                throw WebsiteModeUpdater.WebsiteModeError.failed(message)
            }
            if let (message, received) = transferErrors[url.absoluteString] {
                throw WebsiteModeUpdater.WebsiteModeError.transferFailed(message, receivedBytes: received)
            }
            if let received = tooLarge[url.absoluteString] {
                throw WebsiteModeUpdater.WebsiteModeError.assetTooLarge(receivedBytes: received)
            }
            return responses[url.absoluteString] ?? WebsiteModeUpdater.FetchResponse(statusCode: 404, data: Data(), contentType: "text/plain")
        }
    }

    private func parse(_ json: String) -> WebsiteModeUpdater.LiveResponse? {
        WebsiteModeUpdater.LiveResponse.parse(Data(json.utf8))
    }

    private func makeUpdater(_ site: FakeSite) -> WebsiteModeUpdater {
        WebsiteModeUpdater(websiteLiveUrl: nil, limitedFetcher: { try site.fetch($0, bypass: $1, maxBytes: $2) }, defaults: defaults)
    }

    // MARK: - Response parsing

    func testParsesAllowedWebsiteResponse() throws {
        let res = try XCTUnwrap(
            parse(#"{"allowed":true,"mode":"website","website_url":"https://app.example.com/","check_interval_seconds":600,"extra":1}"#)
        )
        XCTAssertTrue(res.isWebsiteUpdateAllowed)
        XCTAssertFalse(res.isCapgoMode)
        XCTAssertEqual(res.websiteUrl, "https://app.example.com/")
        XCTAssertEqual(res.downloadBaseUrl, "")
        XCTAssertEqual(res.checkIntervalSeconds, 600)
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
        // Every injected failure was actually requested and skipped with its own reason.
        let expected: [(path: String, reason: String)] = [
            ("/manifest.webmanifest", "HTTP 500"),
            ("/icon.png", "Cross-origin redirect blocked"),
            ("/big.png", "Asset too large"),
            ("/assets/data.json", "timeout"),
            ("/assets/pdf.worker.js", "HTML fallback page served instead of the file")
        ]
        for (path, reason) in expected {
            XCTAssertTrue(site.requested.contains("https://app.example.com" + path), path)
            let log = "Skipping website asset \(path): \(reason)"
            XCTAssertTrue(logs.contains(log), "\(log) in \(logs)")
        }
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

    func testThrottleAndModeAreScopedToTheAppId() {
        let updater = makeUpdater(FakeSite())
        updater.recordCheck(
            nowMs: 1_000,
            response: parse(#"{"allowed":false,"mode":"capgo","check_interval_seconds":600}"#),
            appId: "com.example.a"
        )
        // Repeated checks of the same app ID stay throttled and keep its mode.
        XCTAssertTrue(updater.isThrottled(nowMs: 2_000, appId: "com.example.a"))
        XCTAssertTrue(updater.isLastKnownModeCapgo(appId: "com.example.a"))
        // After setAppId(B), A's decision neither throttles B nor switches B to Capgo mode.
        XCTAssertFalse(updater.isThrottled(nowMs: 2_000, appId: "com.example.b"))
        XCTAssertFalse(updater.isLastKnownModeCapgo(appId: "com.example.b"))
        updater.recordCheck(
            nowMs: 3_000,
            response: parse(#"{"allowed":true,"mode":"website","check_interval_seconds":600}"#),
            appId: "com.example.b"
        )
        XCTAssertTrue(updater.isThrottled(nowMs: 4_000, appId: "com.example.b"))
        XCTAssertFalse(updater.isLastKnownModeCapgo(appId: "com.example.b"))
        XCTAssertFalse(updater.isThrottled(nowMs: 4_000, appId: "com.example.a"))
    }

    func testRemembersFailedWebsiteVersions() {
        let updater = makeUpdater(FakeSite())
        // Fixed timestamps: eviction is by count, never by the TTL of a slow test run.
        let now: Int64 = 1_000_000
        updater.markFailedVersion("web-aaaaaaaaaaaa", nowMs: now)
        updater.markFailedVersion("1.0.0", nowMs: now)
        XCTAssertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: now))
        XCTAssertFalse(updater.isFailedVersion("1.0.0", nowMs: now))
        for index in 0..<(WebsiteModeUpdater.maxFailedVersions + 5) {
            updater.markFailedVersion(String(format: "web-%012d", index), nowMs: now + Int64(index) + 1)
        }
        let end = now + Int64(WebsiteModeUpdater.maxFailedVersions + 5)
        XCTAssertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", nowMs: end))
        XCTAssertTrue(updater.isFailedVersion(String(format: "web-%012d", WebsiteModeUpdater.maxFailedVersions + 4), nowMs: end))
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
        // A box only counts when it is non-empty and intersects the viewport (offscreen content is still blank).
        XCTAssertTrue(script.contains(
            "function sized(r){var d=document.documentElement,w=window.innerWidth||d.clientWidth,h=window.innerHeight||d.clientHeight;"
                + "return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<w&&r.top<h;}"
        ))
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
        // "<!-->" and "<!--->" are complete empty comments (abrupt closing): what follows is markup.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<!--><script src=\"/app.js\"></script>"), " <script src=\"/app.js\"></script>")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!--->b"), "a b")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!---->b"), "a b")
        // A genuine unterminated comment still runs to the end.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!-- -><script src=\"/x.js\">"), "a ")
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

    func testDownloadRejectsRelativeRequiredRefsUnderCrossOriginBaseHref() {
        // The browser would load relative code from the foreign base and absolute code from the live site, never the bundle.
        for (index, src) in ["app.js", "/app.js", "//app.example.com/app.js", "https://app.example.com/app.js"].enumerated() {
            let site = FakeSite()
            site.put("https://app.example.com/app.js", "export{}", "text/javascript")
            let html = #"<base href="https://cdn.evil.com/"><script src=""# + src + #""></script>"#
            XCTAssertThrowsError(try download(site, html, "evilbase\(index)")) { error in
                XCTAssertTrue(error.localizedDescription.contains("cross-origin <base href>"), error.localizedDescription)
            }
            XCTAssertTrue(site.requested.allSatisfy { $0.hasPrefix("https://app.example.com/") }, "\(site.requested)")
        }
    }

    func testDownloadKeepsCrossOriginBaseHrefWithoutRequiredCode() throws {
        let site = FakeSite()
        site.put("https://app.example.com/logo.png", "PNG", "image/png")
        // A foreign base alone is fine when the page has no required code: optional refs are best effort.
        let html = #"<base href="https://cdn.evil.com/"><img src="logo.png"><p>Hello</p>"#
        let dir = try download(site, html, "evilbase")
        XCTAssertTrue(site.requested.allSatisfy { $0.hasPrefix("https://app.example.com/") }, "\(site.requested)")
        // Not rewritten: root-relative refs would resolve against the foreign base.
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8), html)
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        XCTAssertTrue(WebsiteModeUpdater.hasForeignBase(#"<base href="https://cdn.evil.com/">"#, documentUrl: root, rootUrl: root))
        XCTAssertTrue(WebsiteModeUpdater.hasForeignBase("<base href=http://app.example.com/>", documentUrl: root, rootUrl: root))
        XCTAssertFalse(WebsiteModeUpdater.hasForeignBase(#"<base href="/static/">"#, documentUrl: root, rootUrl: root))
        XCTAssertFalse(WebsiteModeUpdater.hasForeignBase(#"<!-- <base href="https://cdn.evil.com/"> -->"#, documentUrl: root, rootUrl: root))
        XCTAssertFalse(WebsiteModeUpdater.hasForeignBase("<base target=_blank>", documentUrl: root, rootUrl: root))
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

    // MARK: - Review follow-ups

    func testDiscoversUnquotedAttributeValues() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let html = "<script src=/main.js></script><link rel=stylesheet href=/s.css><img srcset=/a.png\nalt=x>"
            + "<svg><use xlink:href=/sprite.svg#i></use></svg><img src=https://other.com/x.png>"
            + "<script>el.src=foo;var a=b<c&&d.src=e;if (i<n) {\n const src = item.js\n}a<b; var src = logo.png</script>"
            + "<IMG SRC=pic.png>"
        let assets = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true)
        let found = assets.map(\.url.absoluteString)
        XCTAssertEqual(
            Set(found),
            [
                "https://app.example.com/main.js",
                "https://app.example.com/s.css",
                "https://app.example.com/a.png",
                "https://app.example.com/sprite.svg",
                "https://app.example.com/pic.png"
            ]
        )
        XCTAssertEqual(found.count, 5)
        for asset in assets {
            XCTAssertEqual(asset.required, ["js", "css"].contains(asset.url.pathExtension), asset.url.absoluteString)
        }
    }

    func testDownloadSavesAndRewritesUnquotedRefs() throws {
        let site = FakeSite()
        site.put("https://app.example.com/main.js", "export{}", "text/javascript")
        site.put("https://app.example.com/a.css", "a{}", "text/css")
        let dir = try download(site, "<script src=https://app.example.com/main.js></script><link rel=stylesheet href=/a.css>", "unquoted")
        XCTAssertTrue(exists(dir, "main.js"))
        XCTAssertTrue(exists(dir, "a.css"))
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            "<script src=/main.js></script><link rel=stylesheet href=/a.css>"
        )
        // A missing unquoted script is required.
        XCTAssertThrowsError(try download(FakeSite(), "<script src=/main.js></script>", "unquotedmissing"))
    }

    func testRedirectedStylesheetAndScriptResolveAgainstTheFinalUrl() throws {
        let site = FakeSite()
        site.redirect(
            "https://app.example.com/style.css",
            to: "https://app.example.com/theme/main.css",
            #"@import "base.css";body{background:url(img/bg.png)}i{background:url(/root.png)}"#,
            "text/css"
        )
        site.put("https://app.example.com/theme/base.css", "b{}", "text/css")
        site.put("https://app.example.com/theme/img/bg.png", "PNG", "image/png")
        site.put("https://app.example.com/root.png", "PNG", "image/png")
        site.redirect("https://app.example.com/app.js", to: "https://app.example.com/js/app.js", "import('./chunk.js');", "text/javascript")
        site.put("https://app.example.com/js/chunk.js", "export{}", "text/javascript")
        let dir = try download(site, #"<link rel=stylesheet href="/style.css"><script src="/app.js"></script>"#, "redirected")
        // Dependencies are saved where the browser requests them on the website...
        XCTAssertTrue(exists(dir, "theme/base.css"))
        XCTAssertTrue(exists(dir, "theme/img/bg.png"))
        XCTAssertTrue(exists(dir, "js/chunk.js"))
        XCTAssertFalse(site.requested.contains("https://app.example.com/img/bg.png"))
        // ...and the relocated files point at them root-relative, since they are saved under the requested path.
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("style.css"), encoding: .utf8),
            #"@import "/theme/base.css";body{background:url(/theme/img/bg.png)}i{background:url(/root.png)}"#
        )
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("app.js"), encoding: .utf8), "import('/js/chunk.js');")
    }

    func testRedirectedStylesheetMapsDownloadBaseBackToTheSitePath() throws {
        let site = FakeSite()
        site.redirect(
            "https://cdn.example.com/v1/style.css?t=1",
            to: "https://cdn.example.com/v1/theme/main.css?t=1",
            "a{background:url(bg.png)}",
            "text/css"
        )
        site.put("https://cdn.example.com/v1/theme/bg.png?t=1", "PNG", "image/png")
        let dir = tempRoot.appendingPathComponent("redirectedcdn", isDirectory: true)
        try makeUpdater(site).downloadWebsite(
            entryHtml: Data(#"<link rel=stylesheet href="/style.css">"#.utf8),
            websiteUrl: try XCTUnwrap(URL(string: "https://app.example.com/")),
            downloadBase: URL(string: "https://cdn.example.com/v1?t=1"),
            targetDir: dir
        )
        XCTAssertTrue(exists(dir, "theme/bg.png"))
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("style.css"), encoding: .utf8), "a{background:url(/theme/bg.png)}")

        let page = try XCTUnwrap(URL(string: "https://app.example.com/style.css"))
        let base = try XCTUnwrap(URL(string: "https://cdn.example.com/v1?t=1"))
        let transport = WebsiteModeUpdater.rebase(page, downloadBase: base)
        func map(_ final: String?, _ downloadBase: URL?, transport: URL) -> String {
            WebsiteModeUpdater.siteUrlForResponse(
                siteUrl: page, transportUrl: transport, finalUrl: final.flatMap(URL.init(string:)), downloadBase: downloadBase
            ).absoluteString
        }
        XCTAssertEqual(map(nil, base, transport: transport), page.absoluteString)
        XCTAssertEqual(map(transport.absoluteString, base, transport: transport), page.absoluteString)
        XCTAssertEqual(map("https://cdn.example.com/v1/a/b.css?t=1&x=2", base, transport: transport), "https://app.example.com/a/b.css?x=2")
        // Outside the download base (or another origin): the requested site URL is kept.
        XCTAssertEqual(map("https://cdn.example.com/v2/a.css", base, transport: transport), page.absoluteString)
        XCTAssertEqual(map("https://evil.example.com/v1/a.css", base, transport: transport), page.absoluteString)
        XCTAssertEqual(map("https://app.example.com/theme/a.css", nil, transport: page), "https://app.example.com/theme/a.css")
    }

    func testFetchesAreLimitedToTheRemainingBudget() throws {
        let site = FakeSite()
        site.put("https://app.example.com/a.png", "0123456789", "image/png")
        site.put("https://app.example.com/b.png", "01234", "image/png")
        let html = #"<img src="/a.png"><img src="/b.png">"#
        let updater = makeUpdater(site)
        updater.maxAssetBytes = 30
        updater.totalBytesBudget = html.utf8.count + 25
        _ = try download(site, html, "limits", updater: updater)
        // The per-file cap while the budget is larger, then what the budget has left.
        XCTAssertEqual(site.limits["https://app.example.com/a.png"], 25)
        XCTAssertEqual(site.limits["https://app.example.com/b.png"], 15)
    }

    func testBodyOverTheRemainingBudgetFailsWithoutBeingBuffered() throws {
        let html = #"<img src="/a.png"><img src="/b.png">"#
        // Declared size over the remaining budget: rejected before reading, and the crawl is over budget.
        let declared = FakeSite()
        declared.put("https://app.example.com/a.png", "0123456789", "image/png")
        declared.tooLarge["https://app.example.com/b.png"] = 0
        let budget = makeUpdater(declared)
        budget.totalBytesBudget = html.utf8.count + 20
        XCTAssertThrowsError(try download(declared, html, "overbudget", updater: budget)) { error in
            XCTAssertTrue(error.localizedDescription.contains("budget"), error.localizedDescription)
        }

        // Over the per-file cap only (budget left): an optional asset is still skipped.
        let perFile = FakeSite()
        perFile.put("https://app.example.com/a.png", "0123456789", "image/png")
        perFile.tooLarge["https://app.example.com/b.png"] = 0
        let skip = makeUpdater(perFile)
        skip.maxAssetBytes = 20
        let result = try skip.downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: try XCTUnwrap(URL(string: "https://app.example.com/")),
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("perfile", isDirectory: true)
        )
        XCTAssertEqual(result.fileCount, 2)
    }

    private let threeImages = #"<img src="/a.png"><img src="/b.png"><img src="/c.png">"#

    private func makeThreeImageSite() -> FakeSite {
        let site = FakeSite()
        site.put("https://app.example.com/a.png", "A", "image/png")
        site.put("https://app.example.com/b.png", "B", "image/png")
        site.put("https://app.example.com/c.png", "C", "image/png")
        return site
    }

    private func isCancelled(_ error: Error) -> Bool {
        if case .cancelled? = error as? WebsiteModeUpdater.WebsiteModeError {
            return true
        }
        return false
    }

    func testCancellationStopsTheCrawlBeforeTheNextFetch() throws {
        let html = threeImages
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let makeSite = makeThreeImageSite

        // Cancelled once the first asset was fetched: no further fetch and no further progress.
        let site = makeSite()
        var progress: [Int] = []
        XCTAssertThrowsError(
            try makeUpdater(site).downloadWebsite(
                entryHtml: Data(html.utf8),
                websiteUrl: root,
                downloadBase: nil,
                targetDir: tempRoot.appendingPathComponent("cancel", isDirectory: true),
                progress: { progress.append($0) },
                isCancelled: { !site.requested.isEmpty }
            )
        ) { XCTAssertTrue(isCancelled($0), "\($0)") }
        XCTAssertEqual(site.requested, ["https://app.example.com/a.png"])
        XCTAssertEqual(progress.count, 1)

        // Cancelled from the progress callback: the fetch that follows it does not start.
        let during = makeSite()
        var cancelled = false
        XCTAssertThrowsError(
            try makeUpdater(during).downloadWebsite(
                entryHtml: Data(html.utf8),
                websiteUrl: root,
                downloadBase: nil,
                targetDir: tempRoot.appendingPathComponent("canceldirect", isDirectory: true),
                progress: { _ in cancelled = true },
                isCancelled: { cancelled }
            )
        ) { XCTAssertTrue(isCancelled($0), "\($0)") }
        XCTAssertTrue(during.requested.isEmpty)
    }

    func testCancellationChecksTheEntryFetchAndDefaultsToNoCancellation() throws {
        let html = threeImages
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))

        // Cancelled before anything: not even the entry is fetched.
        let entry = FakeSite()
        XCTAssertThrowsError(try makeUpdater(entry).fetchEntryHtml(websiteUrl: root, downloadBase: nil, isCancelled: { true })) {
            XCTAssertTrue(isCancelled($0), "\($0)")
        }
        XCTAssertTrue(entry.requested.isEmpty)

        // A check that stays false: the crawl completes as before.
        let result = try makeUpdater(makeThreeImageSite()).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: root,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("nocancel", isDirectory: true),
            isCancelled: { false }
        )
        XCTAssertEqual(result.fileCount, 4)
    }

    // MARK: - Review round: tokenizer parity, relocated entries/pages, installed-bytes version

    func testUnquotedAttributeValuesKeepEqualsAndQuotesAfterTheFirstCharacter() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let html = "<script src=/main.js?rev=42></script><img alt=a=b src=/c.png?x=1&y=2><link rel=stylesheet href=/s.css?v=1>"
        let found = WebsiteModeUpdater.discoverMarkupAssets(html, baseUrl: root, rootUrl: root, fromEntryHtml: true)
            .map(\.url.absoluteString)
        XCTAssertEqual(
            Set(found),
            [
                "https://app.example.com/main.js?rev=42",
                "https://app.example.com/c.png?x=1&y=2",
                "https://app.example.com/s.css?v=1"
            ]
        )
        XCTAssertEqual(found.count, 3)

        let site = FakeSite()
        site.put("https://app.example.com/main.js?rev=42", "export{}", "text/javascript")
        let dir = try download(site, "<script src=https://app.example.com/main.js?rev=42></script>", "unquotedequals")
        XCTAssertTrue(site.requested.contains("https://app.example.com/main.js?rev=42"))
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("index.html"), encoding: .utf8),
            "<script src=/main.js?rev=42></script>"
        )
    }

    func testEntryRedirectWithinTheSameDirectoryIsAcceptedOtherwiseRejected() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let same = FakeSite()
        same.redirect("https://app.example.com/", to: "https://app.example.com/index.html", "<p>hi</p>", "text/html")
        XCTAssertEqual(try makeUpdater(same).fetchEntryHtml(websiteUrl: root, downloadBase: nil), Data("<p>hi</p>".utf8))

        let moved = FakeSite()
        moved.redirect("https://app.example.com/", to: "https://app.example.com/release/index.html", "<p>hi</p>", "text/html")
        XCTAssertThrowsError(try makeUpdater(moved).fetchEntryHtml(websiteUrl: root, downloadBase: nil)) {
            XCTAssertTrue("\($0)".contains("another directory"), "\($0)")
        }

        // With download_base_url the transport URLs are compared.
        let base = try XCTUnwrap(URL(string: "https://cdn.example.com/v1?t=1"))
        let cdn = FakeSite()
        cdn.redirect("https://cdn.example.com/v1/?t=1", to: "https://cdn.example.com/v1/index.html?t=1", "<p>cdn</p>", "text/html")
        XCTAssertEqual(try makeUpdater(cdn).fetchEntryHtml(websiteUrl: root, downloadBase: base), Data("<p>cdn</p>".utf8))
        let cdnMoved = FakeSite()
        cdnMoved.redirect("https://cdn.example.com/v1/?t=1", to: "https://cdn.example.com/v2/index.html?t=1", "<p>cdn</p>", "text/html")
        XCTAssertThrowsError(try makeUpdater(cdnMoved).fetchEntryHtml(websiteUrl: root, downloadBase: base))

        func url(_ value: String) throws -> URL {
            try XCTUnwrap(URL(string: value))
        }
        XCTAssertTrue(WebsiteModeUpdater.isSameDirectory(root, finalUrl: nil))
        XCTAssertTrue(WebsiteModeUpdater.isSameDirectory(try url("https://app.example.com"), finalUrl: try url("https://app.example.com/?a=1")))
        XCTAssertTrue(WebsiteModeUpdater.isSameDirectory(try url("https://app.example.com/index.html"), finalUrl: root))
        XCTAssertFalse(WebsiteModeUpdater.isSameDirectory(root, finalUrl: try url("https://app.example.com/app/")))
        XCTAssertFalse(WebsiteModeUpdater.isSameDirectory(root, finalUrl: try url("https://other.example.com/")))
    }

    func testVersionRecordsHashTheInstalledBytes() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let html = #"<script src="https://app.example.com/main.js"></script>"#
        let site = FakeSite()
        site.put("https://app.example.com/main.js", "import('https://app.example.com/chunk.js')", "text/javascript")
        site.put("https://app.example.com/chunk.js", "export{}", "text/javascript")
        let dir = tempRoot.appendingPathComponent("installed", isDirectory: true)
        let result = try makeUpdater(site).downloadWebsite(entryHtml: Data(html.utf8), websiteUrl: root, downloadBase: nil, targetDir: dir)
        let installedHtml = try Data(contentsOf: dir.appendingPathComponent("index.html"))
        let installedJs = try Data(contentsOf: dir.appendingPathComponent("main.js"))
        XCTAssertEqual(String(bytes: installedHtml, encoding: .utf8), #"<script src="/main.js"></script>"#)
        XCTAssertEqual(String(bytes: installedJs, encoding: .utf8), "import('/chunk.js')")
        XCTAssertEqual(
            result.fileDigests,
            [
                WebsiteModeUpdater.fileRecord(path: "chunk.js", sha256: WebsiteModeUpdater.sha256Hex(Data("export{}".utf8))),
                WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(installedHtml)),
                WebsiteModeUpdater.fileRecord(path: "main.js", sha256: WebsiteModeUpdater.sha256Hex(installedJs))
            ]
        )
        // An identical crawl produces the same records, so the same version.
        let again = try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8),
            websiteUrl: root,
            downloadBase: nil,
            targetDir: tempRoot.appendingPathComponent("installedagain", isDirectory: true)
        )
        XCTAssertEqual(result.fileDigests, again.fileDigests)
        XCTAssertEqual(
            WebsiteModeUpdater.versionForWebsite(root, entryHtml: Data(html.utf8), fileDigests: result.fileDigests),
            WebsiteModeUpdater.versionForWebsite(root, entryHtml: Data(html.utf8), fileDigests: again.fileDigests)
        )
    }

    func testBaseHrefIsReadFromTheRealHrefAttribute() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        XCTAssertEqual(
            WebsiteModeUpdater.effectiveBaseUrl(
                #"<base data-href="https://cdn.evil.com/" href="/static/">"#, documentUrl: root, rootUrl: root
            ).absoluteString,
            "https://app.example.com/static/"
        )
        XCTAssertEqual(WebsiteModeUpdater.effectiveBaseUrl(#"<base data-href="/static/">"#, documentUrl: root, rootUrl: root), root)
        XCTAssertFalse(WebsiteModeUpdater.hasForeignBase(#"<base data-href="https://cdn.evil.com/" href="/">"#, documentUrl: root, rootUrl: root))
        XCTAssertFalse(WebsiteModeUpdater.hasForeignBase("<base data-href=https://cdn.evil.com/ href=/>", documentUrl: root, rootUrl: root))
        XCTAssertTrue(WebsiteModeUpdater.hasForeignBase(#"<base data-href="/" href="https://cdn.evil.com/">"#, documentUrl: root, rootUrl: root))
        XCTAssertTrue(WebsiteModeUpdater.hasForeignBase("<base target=_blank href=https://cdn.evil.com/>", documentUrl: root, rootUrl: root))
        XCTAssertTrue(WebsiteModeUpdater.hasForeignBase("<base href='https://cdn.evil.com/'>", documentUrl: root, rootUrl: root))
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                #"<base data-href="https://app.example.com/x/" href="https://app.example.com/static/">"#, baseUrl: root, rootUrl: root
            ),
            #"<base data-href="https://app.example.com/x/" href="/static/">"#
        )
    }

    func testHtmlCommentsEndAtTheFirstDashDashGreaterOrDashDashBangGreater() {
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!-- x --!>b"), "a b")
        XCTAssertEqual(
            WebsiteModeUpdater.stripHtmlComments(#"<!-- <script src="/x.js"></script> --!><script src="/y.js"></script>"#),
            #" <script src="/y.js"></script>"#
        )
        // Whichever comes first ends it.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<!-- a --!> b -->c"), "  b -->c")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<!-- a --> b --!>c"), "  b --!>c")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("<!----!>b"), " b")
        // "--!" without ">" does not end it; unterminated runs to the end.
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments("a<!-- --!x -->c"), "a c")
        XCTAssertEqual(WebsiteModeUpdater.stripHtmlComments(#"a<!-- --! <script src="/x.js">"#), "a ")
    }

    func testRedirectedLinkedPageResolvesAgainstItsFinalUrl() throws {
        let site = FakeSite()
        site.redirect(
            "https://app.example.com/docs.html",
            to: "https://app.example.com/guide/docs.html",
            #"<link rel=stylesheet href="style.css"><img src="img/a.png"><img src="/root.png">"#,
            "text/html"
        )
        site.put("https://app.example.com/guide/style.css", "a{}", "text/css")
        site.put("https://app.example.com/guide/img/a.png", "PNG", "image/png")
        site.put("https://app.example.com/root.png", "PNG", "image/png")
        site.put("https://app.example.com/plain.html", #"<img src="img/b.png">"#, "text/html")
        site.put("https://app.example.com/img/b.png", "PNG", "image/png")
        let dir = try download(site, #"<a href="docs.html">Docs</a><a href="plain.html">Plain</a>"#, "redirectedpage")
        XCTAssertTrue(exists(dir, "guide/style.css"))
        XCTAssertTrue(exists(dir, "guide/img/a.png"))
        XCTAssertFalse(site.requested.contains("https://app.example.com/style.css"))
        // Saved under the linked path, with relative refs made root-relative for that location.
        XCTAssertEqual(
            try String(contentsOf: dir.appendingPathComponent("docs.html"), encoding: .utf8),
            #"<link rel=stylesheet href="/guide/style.css"><img src="/guide/img/a.png"><img src="/root.png">"#
        )
        // A page that was not redirected is left as served.
        XCTAssertTrue(exists(dir, "img/b.png"))
        XCTAssertEqual(try String(contentsOf: dir.appendingPathComponent("plain.html"), encoding: .utf8), #"<img src="img/b.png">"#)
    }

    private func read(_ dir: URL, _ path: String) throws -> String {
        try String(contentsOf: dir.appendingPathComponent(path), encoding: .utf8)
    }

    func testDecodesHtmlCharacterReferencesOfAttributeValues() {
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("/a.js?v=1&amp;lang=en"), "/a.js?v=1&lang=en")
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("&#38;&#x26;&#X26&AMP;"), "&&&&")
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("&lt;&gt;&quot;&apos;&QUOT;"), "<>\"'\"")
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("&#233;1"), "é1")
        // Named references need their ";", unknown ones and lone "&" are kept.
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("a&amp b&nbsp;c&d&#;&#x;"), "a&amp b&nbsp;c&d&#;&#x;")
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("&#0;&#x110000;&#xD800;"), "\u{FFFD}\u{FFFD}\u{FFFD}")
        XCTAssertEqual(WebsiteModeUpdater.decodeHtmlAttribute("&#99999999999999999999;"), "\u{FFFD}")
        XCTAssertEqual(WebsiteModeUpdater.escapeHtmlAttribute("&\"'<>"), "&amp;&quot;&#39;&lt;&gt;")
    }

    func testHtmlAttributeUrlsAreFetchedDecodedButCssUrlsAreNot() throws {
        let site = FakeSite()
        site.put("https://app.example.com/main.js?v=1&lang=en", "console.log(1)", "text/javascript")
        site.put("https://app.example.com/s.css?a=1&b=2", "a{}", "text/css")
        site.put("https://app.example.com/abs.js?v=1&x=2", "1", "text/javascript")
        site.put("https://app.example.com/a.png?x=1&y=2", "PNG", "image/png")
        site.put("https://app.example.com/b.png", "PNG", "image/png")
        site.put("https://app.example.com/bg.png?a=1&amp;b=2", "PNG", "image/png")
        site.put("https://app.example.com/p.html?q=1&r=2", "<p>page</p>", "text/html")
        let html = #"<script src="/main.js?v=1&amp;lang=en"></script><link rel=stylesheet href=/s.css?a=1&#38;b=2>"#
            + #"<script src='https://app.example.com/abs.js?v=1&#x26;x=2'></script>"#
            + #"<img srcset="/a.png?x=1&amp;y=2 1x, /b.png 2x"><a href="/p.html?q=1&amp;r=2">p</a>"#
            + "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>"
        let dir = try download(site, html, "entities")
        for url in site.requested {
            XCTAssertFalse(url.contains("&amp;") && !url.contains("bg.png"), url)
        }
        XCTAssertTrue(site.requested.contains("https://app.example.com/main.js?v=1&lang=en"))
        XCTAssertTrue(site.requested.contains("https://app.example.com/a.png?x=1&y=2"))
        XCTAssertTrue(site.requested.contains("https://app.example.com/p.html?q=1&r=2"))
        // CSS url() is CSS, not an attribute value: the reference is used as written.
        XCTAssertTrue(site.requested.contains("https://app.example.com/bg.png?a=1&amp;b=2"))
        // A rewritten attribute value is written back escaped, so it still reads as the same URL.
        XCTAssertTrue(try read(dir, "index.html").contains("<script src='/abs.js?v=1&amp;x=2'></script>"))
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                #"<img src="https://app.example.com/i.png?a=1&#38;b=2">"#, baseUrl: root, rootUrl: root, html: true
            ) { _ in true },
            #"<img src="/i.png?a=1&amp;b=2">"#
        )
        // Without the html flag (CSS) the value is not decoded.
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "a{background:url(https://app.example.com/bg.png?a=1&amp;b=2)}", baseUrl: root, rootUrl: root, html: false
            ) { _ in true },
            "a{background:url(/bg.png?a=1&amp;b=2)}"
        )
        XCTAssertEqual(
            WebsiteModeUpdater.effectiveBaseUrl(#"<base href="/v2/?a=1&amp;b=2">"#, documentUrl: root, rootUrl: root).absoluteString,
            "https://app.example.com/v2/?a=1&b=2"
        )
    }

    func testReusedInstalledPathRequiresTheSameRedirectDirectory() throws {
        let conflict = FakeSite()
        conflict.redirect("https://app.example.com/style.css?v=1", to: "https://app.example.com/a/style.css", "b{background:url(./logo.png)}", "text/css")
        conflict.redirect("https://app.example.com/style.css?v=2", to: "https://app.example.com/b/style.css", "b{background:url(./logo.png)}", "text/css")
        conflict.put("https://app.example.com/a/logo.png", "A", "image/png")
        conflict.put("https://app.example.com/b/logo.png", "B", "image/png")
        let links = #"<link rel=stylesheet href="/style.css?v=1"><link rel=stylesheet href="/style.css?v=2">"#
        XCTAssertThrowsError(try download(conflict, links, "redirectconflict")) { error in
            XCTAssertTrue(
                error.localizedDescription.hasPrefix("Redirect conflict: /style.css is installed as style.css"), error.localizedDescription
            )
        }

        // Query variants served from the same directory (redirected or not) reuse the installed file.
        let same = FakeSite()
        same.put("https://app.example.com/style.css?v=1", "b{background:url(./logo.png)}", "text/css")
        same.redirect("https://app.example.com/style.css?v=2", to: "https://app.example.com/style.css", "b{background:url(./logo.png)}", "text/css")
        same.put("https://app.example.com/logo.png", "L", "image/png")
        let dir = tempRoot.appendingPathComponent("redirectsame", isDirectory: true)
        let result = try makeUpdater(same).downloadWebsite(
            entryHtml: Data(links.utf8), websiteUrl: try XCTUnwrap(URL(string: "https://app.example.com/")), downloadBase: nil, targetDir: dir
        )
        XCTAssertEqual(result.fileCount, 3)
        XCTAssertEqual(try read(dir, "style.css"), "b{background:url(./logo.png)}")

        // A non-parsed file (image) has no relative refs: its redirect directory does not matter.
        let image = FakeSite()
        image.redirect("https://app.example.com/i.png?v=1", to: "https://app.example.com/a/i.png", "PNG", "image/png")
        image.redirect("https://app.example.com/i.png?v=2", to: "https://app.example.com/b/i.png", "PNG", "image/png")
        XCTAssertNoThrow(try download(image, #"<img src="/i.png?v=1"><img src="/i.png?v=2">"#, "redirectimage"))
    }

    func testIntegrityIsRecomputedForRewrittenFilesAndKeptOtherwise() throws {
        let site = FakeSite()
        site.put("https://app.example.com/app.js", #"import("https://app.example.com/chunk.js");"#, "text/javascript")
        site.put("https://app.example.com/chunk.js", "export{}", "text/javascript")
        site.put("https://app.example.com/plain.css", "a{}", "text/css")
        site.put("https://app.example.com/theme.css", "a{background:url(https://app.example.com/bg.png)}", "text/css")
        site.put("https://app.example.com/bg.png", "PNG", "image/png")
        let html = #"<script type=module src="https://app.example.com/app.js" integrity="sha384-OLD" crossorigin></script>"#
            + #"<link rel=stylesheet href="/plain.css" integrity="sha256-KEEP">"#
            + "<link integrity='sha256-a sha512-b' rel=stylesheet href=/theme.css>"
            + #"<link rel=modulepreload href="/app.js" integrity="md5-x">"#
        let dir = tempRoot.appendingPathComponent("sri", isDirectory: true)
        let result = try makeUpdater(site).downloadWebsite(
            entryHtml: Data(html.utf8), websiteUrl: try XCTUnwrap(URL(string: "https://app.example.com/")), downloadBase: nil, targetDir: dir
        )
        let app = try Data(contentsOf: dir.appendingPathComponent("app.js"))
        let theme = try Data(contentsOf: dir.appendingPathComponent("theme.css"))
        XCTAssertEqual(String(bytes: app, encoding: .utf8), #"import("/chunk.js");"#)
        XCTAssertEqual(String(bytes: theme, encoding: .utf8), "a{background:url(/bg.png)}")
        let appSri = "sha384-" + Data(SHA384.hash(data: app)).base64EncodedString()
        let themeSri = "sha512-" + Data(SHA512.hash(data: theme)).base64EncodedString()
        let installed = try read(dir, "index.html")
        XCTAssertEqual(
            installed,
            #"<script type=module src="/app.js" integrity="\#(appSri)" crossorigin></script>"#
                + #"<link rel=stylesheet href="/plain.css" integrity="sha256-KEEP">"#
                + "<link integrity='\(themeSri)' rel=stylesheet href=/theme.css>"
                + #"<link rel=modulepreload href="/app.js" integrity="md5-x">"#
        )
        // The version records hash the installed index.html, integrity included.
        XCTAssertTrue(
            result.fileDigests.contains(
                WebsiteModeUpdater.fileRecord(path: "index.html", sha256: WebsiteModeUpdater.sha256Hex(Data(installed.utf8)))
            )
        )
    }

    func testIntegrityOfAnUnchangedFileIsKept() throws {
        let site = FakeSite()
        site.put("https://app.example.com/a.js", "1", "text/javascript")
        let html = #"<script src="/a.js" integrity="sha384-ORIGINAL"></script>"#
        let dir = try download(site, html, "srikeep")
        XCTAssertEqual(try read(dir, "index.html"), html)
    }

    func testIntegrityIsOnlyUpdatedInRealStartTags() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        let html = #"<textarea><script src="/app.js" integrity="sha384-OLD"></script></textarea>"#
            + #"<!-- <link rel=stylesheet href="/app.css" integrity="sha384-OLD"> -->"#
            + #"<script>var s='<script src="/app.js" integrity="sha384-OLD">';</script>"#
            + "<p>&lt;script src=/app.js integrity=sha384-OLD&gt;</p>"
            + #"<script src="/app.js" integrity="sha384-OLD"></script>"#
            + "<link href=/app.css rel=stylesheet integrity=sha256-OLD>"
        let updated = WebsiteModeUpdater.updateSubresourceIntegrity(html, baseUrl: root, rootUrl: root) { url, algorithm in
            algorithm + "-NEW" + url.path
        }
        XCTAssertEqual(
            updated,
            #"<textarea><script src="/app.js" integrity="sha384-OLD"></script></textarea>"#
                + #"<!-- <link rel=stylesheet href="/app.css" integrity="sha384-OLD"> -->"#
                + #"<script>var s='<script src="/app.js" integrity="sha384-OLD">';</script>"#
                + "<p>&lt;script src=/app.js integrity=sha384-OLD&gt;</p>"
                + #"<script src="/app.js" integrity="sha384-NEW/app.js"></script>"#
                + "<link href=/app.css rel=stylesheet integrity=sha256-NEW/app.css>"
        )
        let sample = "<a><!-- <b> --><textarea><i></textarea></x><!doctype html><p class='>'>"
        XCTAssertEqual(
            WebsiteModeUpdater.htmlStartTagRanges(sample).map { (sample as NSString).substring(with: $0) },
            ["<a>", "<textarea>", "<p class='>'>"]
        )
    }

    func testFileDigestStreamsTheFile() throws {
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        let file = tempRoot.appendingPathComponent("digest.bin")
        let data = Data((0..<(200 * 1024 + 7)).map { UInt8(truncatingIfNeeded: $0 * 31) })
        try data.write(to: file)
        XCTAssertEqual(try WebsiteModeUpdater.fileDigest(file, algorithm: "sha256"), Data(SHA256.hash(data: data)))
        XCTAssertEqual(try WebsiteModeUpdater.fileDigest(file, algorithm: "sha384"), Data(SHA384.hash(data: data)))
        XCTAssertEqual(try WebsiteModeUpdater.fileDigest(file, algorithm: "sha512"), Data(SHA512.hash(data: data)))
        XCTAssertEqual(WebsiteModeUpdater.strongestIntegrityAlgorithm("sha256-a  SHA512-b sha384-c"), "sha512")
        XCTAssertNil(WebsiteModeUpdater.strongestIntegrityAlgorithm("md5-a"))
    }

    func testUnquotedStyleAttributeKeepsItsDeclarationsAfterRewrite() throws {
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        // The decoded space must not end the unquoted value once written back.
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<div style=background:&#32;url(https://app.example.com/a.png)></div>"
                    + #"<p style="background:&#32;url(https://app.example.com/b.png)">"#,
                baseUrl: root, rootUrl: root, html: true
            ) { _ in true },
            #"<div style=background:&#32;url(/a.png)></div><p style="background: url(/b.png)">"#
        )
        XCTAssertEqual(WebsiteModeUpdater.escapeHtmlAttribute("a b\tc=d`&", unquoted: true), "a&#32;b&#9;c&#61;d&#96;&amp;")
        XCTAssertEqual(WebsiteModeUpdater.escapeHtmlAttribute("a b\tc=d`&", unquoted: false), "a b\tc=d`&amp;")
    }

    func testStyleAttributeCssIsDecodedButStyleElementsAreNot() throws {
        let site = FakeSite()
        site.put("https://app.example.com/hero.png?v=1&theme=dark", "PNG", "image/png")
        site.put("https://app.example.com/abs.png?a=1&b=2", "PNG", "image/png")
        site.put("https://app.example.com/bg.png?a=1&amp;b=2", "PNG", "image/png")
        let html = #"<div style="background:url(/hero.png?v=1&amp;theme=dark)"></div>"#
            + "<i style='background:url(https://app.example.com/abs.png?a=1&amp;b=2)'></i>"
            + "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>"
        let dir = try download(site, html, "styleattr")
        XCTAssertTrue(site.requested.contains("https://app.example.com/hero.png?v=1&theme=dark"))
        XCTAssertTrue(site.requested.contains("https://app.example.com/abs.png?a=1&b=2"))
        XCTAssertFalse(site.requested.contains("https://app.example.com/hero.png?v=1&amp;theme=dark"))
        XCTAssertTrue(site.requested.contains("https://app.example.com/bg.png?a=1&amp;b=2"))
        XCTAssertEqual(
            try read(dir, "index.html"),
            #"<div style="background:url(/hero.png?v=1&amp;theme=dark)"></div>"#
                + "<i style='background:url(/abs.png?a=1&amp;b=2)'></i>"
                + "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>"
        )
        let root = try XCTUnwrap(URL(string: "https://app.example.com/"))
        XCTAssertEqual(
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<style>a{background:url(https://app.example.com/x.png?a=1&amp;b=2)}</style>"
                    + #"<p style="background:url(https://app.example.com/y.png?a=1&#38;b=2)">"#,
                baseUrl: root, rootUrl: root, html: true
            ) { _ in true },
            #"<style>a{background:url(/x.png?a=1&amp;b=2)}</style><p style="background:url(/y.png?a=1&amp;b=2)">"#
        )
    }

    func testRedirectedCopiesWithTheSameDependenciesAreReused() throws {
        let site = FakeSite()
        site.redirect("https://app.example.com/style.css?v=1", to: "https://app.example.com/a/style.css", "body{color:red}", "text/css")
        site.redirect("https://app.example.com/style.css?v=2", to: "https://app.example.com/b/style.css", "body{color:red}", "text/css")
        site.redirect("https://app.example.com/root.css?v=1", to: "https://app.example.com/a/root.css", "i{background:url(/r.png)}", "text/css")
        site.redirect("https://app.example.com/root.css?v=2", to: "https://app.example.com/b/root.css", "i{background:url(/r.png)}", "text/css")
        site.put("https://app.example.com/r.png", "PNG", "image/png")
        let dir = try download(
            site,
            #"<link rel=stylesheet href="/style.css?v=1"><link rel=stylesheet href="/style.css?v=2">"#
                + #"<link rel=stylesheet href="/root.css?v=1"><link rel=stylesheet href="/root.css?v=2">"#,
            "redirectreuse"
        )
        XCTAssertEqual(try read(dir, "style.css"), "body{color:red}")
        XCTAssertTrue(exists(dir, "r.png"))
    }
}

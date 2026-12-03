import XCTest
@testable import CapacitorUpdaterPlugin

private final class StubProtocol: URLProtocol {
    static var handler: ((URLRequest) -> (HTTPURLResponse, Data))?

    override class func canInit(with _: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let handler = Self.handler, let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badURL))
            return
        }
        let (response, data) = handler(request)
        if let location = response.value(forHTTPHeaderField: "Location"), let target = URL(string: location, relativeTo: url) {
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: target), redirectResponse: response)
            return
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        // Deliver in chunks like a real download.
        var offset = 0
        while offset < data.count {
            let end = min(offset + 64 * 1024, data.count)
            client?.urlProtocol(self, didLoad: data.subdata(in: offset..<end))
            offset = end
        }
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

final class WebsiteFetchDelegateTests: XCTestCase {
    private struct FetchResult {
        var data: Data?
        var error: Error?
        var response: URLResponse?
    }

    private func fetch(_ url: URL, maxBytes: Int) -> (Data?, Error?) {
        let result = fetchResult(url, maxBytes: maxBytes)
        return (result.data, result.error)
    }

    private func fetchResult(_ url: URL, maxBytes: Int, taskMaxBytes: Int? = nil) -> FetchResult {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubProtocol.self]
        let delegate = WebsiteFetchDelegate(maxBytes: maxBytes)
        let session = URLSession(configuration: configuration, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let done = expectation(description: "fetch")
        var result = FetchResult()
        let task = session.dataTask(with: url)
        delegate.register(task, maxBytes: taskMaxBytes) { data, response, error in
            result = FetchResult(data: data, error: error, response: response)
            done.fulfill()
        }
        task.resume()
        wait(for: [done], timeout: 10)
        return result
    }

    override func tearDown() {
        StubProtocol.handler = nil
        super.tearDown()
    }

    func testReturnsBodyUnderTheLimit() {
        StubProtocol.handler = { request in
            (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data(count: 1000))
        }
        let (data, error) = fetch(URL(string: "https://app.example.com/a.js")!, maxBytes: 4096)
        XCTAssertNil(error)
        XCTAssertEqual(data?.count, 1000)
    }

    func testCancelsBodyOverTheLimitWhileStreaming() {
        StubProtocol.handler = { request in
            (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data(count: 512 * 1024))
        }
        let (data, error) = fetch(URL(string: "https://app.example.com/big.js")!, maxBytes: 100 * 1024)
        XCTAssertNil(data)
        XCTAssertNotNil(error)
    }

    private func receivedBytes(_ error: Error?) -> Int? {
        switch error as? WebsiteModeUpdater.WebsiteModeError {
        case .transferFailed(_, let received)?, .assetTooLarge(let received)?:
            return received
        default:
            return nil
        }
    }

    func testReportsReceivedBytesWhenStreamingBodyIsTooLarge() {
        StubProtocol.handler = { request in
            (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data(count: 512 * 1024))
        }
        let (data, error) = fetch(URL(string: "https://app.example.com/big.js")!, maxBytes: 100 * 1024)
        XCTAssertNil(data)
        XCTAssertEqual(error?.localizedDescription, "Asset too large")
        // The bytes streamed before the cancel are reported so the crawl can charge its budget.
        XCTAssertGreaterThan(receivedBytes(error) ?? 0, 100 * 1024)
    }

    func testDeclaredTooLargeReportsNoReceivedBytes() {
        StubProtocol.handler = { request in
            let headers = ["Content-Length": String(512 * 1024)]
            return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: headers)!, Data(count: 512 * 1024))
        }
        let (data, error) = fetch(URL(string: "https://app.example.com/big.js")!, maxBytes: 100 * 1024)
        XCTAssertNil(data)
        XCTAssertEqual(receivedBytes(error), 0)
    }

    func testBlocksCrossOriginRedirect() {
        StubProtocol.handler = { request in
            if request.url?.host == "app.example.com" {
                return (HTTPURLResponse(url: request.url!, statusCode: 302, httpVersion: nil, headerFields: ["Location": "https://evil.example.com/a.js"])!, Data())
            }
            return (HTTPURLResponse(url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil)!, Data("evil".utf8))
        }
        let (data, error) = fetch(URL(string: "https://app.example.com/a.js")!, maxBytes: 4096)
        XCTAssertNotEqual(data, Data("evil".utf8))
        XCTAssertNotNil(error)
        XCTAssertEqual((error as? WebsiteModeUpdater.WebsiteModeError)?.errorDescription, "Cross-origin redirect")
    }

    private static func reply(_ request: URLRequest, _ status: Int, _ headers: [String: String]? = nil) -> HTTPURLResponse {
        // swiftlint:disable:next force_unwrapping
        HTTPURLResponse(url: request.url ?? URL(fileURLWithPath: "/"), statusCode: status, httpVersion: nil, headerFields: headers)!
    }

    func testPerTaskLimitRejectsBodiesOverTheRemainingBudget() throws {
        StubProtocol.handler = { request in (Self.reply(request, 200, ["Content-Length": "2048"]), Data(count: 2048)) }
        let url = try XCTUnwrap(URL(string: "https://app.example.com/a.png"))
        // The delegate allows 4096, the crawl only has 1024 left: rejected from the declared size, nothing buffered.
        let rejected = fetchResult(url, maxBytes: 4096, taskMaxBytes: 1024)
        XCTAssertNil(rejected.data)
        guard case .assetTooLarge(let received)? = rejected.error as? WebsiteModeUpdater.WebsiteModeError else {
            return XCTFail("\(String(describing: rejected.error))")
        }
        XCTAssertEqual(received, 0)
        // A task limit never raises the delegate cap.
        let capped = fetchResult(url, maxBytes: 1024, taskMaxBytes: 4096)
        XCTAssertNil(capped.data)
        XCTAssertNotNil(capped.error)
        let allowed = fetchResult(url, maxBytes: 4096, taskMaxBytes: 2048)
        XCTAssertNil(allowed.error)
        XCTAssertEqual(allowed.data?.count, 2048)
    }

    func testErrorPageIsNotCappedAndReturnsItsStatus() throws {
        StubProtocol.handler = { request in (Self.reply(request, 404, ["Content-Length": "20480"]), Data(count: 20480)) }
        let url = try XCTUnwrap(URL(string: "https://app.example.com/missing.png"))
        // Like Android, a non-2xx body is never read, so an error page bigger than the remaining budget
        // reports its status instead of failing the crawl as too large.
        let result = fetchResult(url, maxBytes: 4096, taskMaxBytes: 1024)
        XCTAssertNil(result.error)
        XCTAssertEqual(result.data?.count, 0)
        XCTAssertEqual((result.response as? HTTPURLResponse)?.statusCode, 404)
    }

    func testSameOriginRedirectReportsTheFinalUrl() throws {
        StubProtocol.handler = { request in
            if request.url?.path == "/style.css" {
                return (Self.reply(request, 302, ["Location": "/theme/main.css"]), Data())
            }
            return (Self.reply(request, 200), Data("a{}".utf8))
        }
        let result = fetchResult(try XCTUnwrap(URL(string: "https://app.example.com/style.css")), maxBytes: 4096)
        XCTAssertNil(result.error)
        XCTAssertEqual(result.data, Data("a{}".utf8))
        // The plugin passes this URL as FetchResponse.finalUrl so the crawl resolves relative refs against it.
        XCTAssertEqual(result.response?.url?.absoluteString, "https://app.example.com/theme/main.css")
    }
}

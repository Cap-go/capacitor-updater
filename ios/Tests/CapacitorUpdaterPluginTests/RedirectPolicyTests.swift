import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

final class RedirectPolicyTests: XCTestCase {
    private func redirect(
        _ delegate: RedirectPolicyDelegate,
        from source: String,
        to target: String
    ) -> (URLRequest?, URLSessionTask) {
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: URL(string: source)!)
        let response = HTTPURLResponse(url: URL(string: source)!, statusCode: 302, httpVersion: "HTTP/1.1", headerFields: ["Location": target])!
        var result: URLRequest?
        delegate.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: URLRequest(url: URL(string: target)!)) { request in
            result = request
        }
        return (result, task)
    }

    func testDowngradeDetection() {
        XCTAssertTrue(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: URL(string: "https://a.com/x"), to: URL(string: "http://b.com/y")))
        XCTAssertTrue(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: URL(string: "HTTPS://a.com/x"), to: URL(string: "HTTP://a.com/x")))
        XCTAssertFalse(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: URL(string: "https://a.com/x"), to: URL(string: "https://b.com/y")))
        XCTAssertFalse(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: URL(string: "http://a.com/x"), to: URL(string: "http://b.com/y")))
        XCTAssertFalse(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: URL(string: "http://a.com/x"), to: URL(string: "https://b.com/y")))
        XCTAssertFalse(RedirectPolicyDelegate.isHttpsToHttpDowngrade(from: nil, to: URL(string: "http://b.com/y")))
    }

    func testBlocksHttpsToHttpRedirectByDefault() {
        let delegate = RedirectPolicyDelegate()
        var blocked = false
        delegate.onBlockedRedirect = { _, _ in blocked = true }
        let (request, task) = redirect(delegate, from: "https://api.capgo.app/updates", to: "http://evil.example/bundle.zip")
        XCTAssertNil(request)
        XCTAssertTrue(blocked)
        XCTAssertNotEqual(task.state, .suspended)
    }

    func testAllowsHttpsToHttpRedirectWhenEnabled() {
        let delegate = RedirectPolicyDelegate()
        delegate.httpsOnly = false
        delegate.allowHttpsToHttpRedirect = true
        let (request, _) = redirect(delegate, from: "https://api.capgo.app/updates", to: "http://example.com/bundle.zip")
        XCTAssertEqual(request?.url?.absoluteString, "http://example.com/bundle.zip")
    }

    func testAllowsSafeRedirects() {
        let delegate = RedirectPolicyDelegate()
        XCTAssertNotNil(redirect(delegate, from: "https://a.com/x", to: "https://b.com/y").0)
        delegate.httpsOnly = false
        XCTAssertNotNil(redirect(delegate, from: "http://a.com/x", to: "https://b.com/y").0)
        XCTAssertNotNil(redirect(delegate, from: "http://a.com/x", to: "http://b.com/y").0)
    }

    func testUpdaterBlocksDowngradeByDefault() {
        let updater = CapgoUpdater()
        XCTAssertFalse(updater.allowHttpsToHttpRedirect)
        updater.allowHttpsToHttpRedirect = true
        XCTAssertTrue(updater.allowHttpsToHttpRedirect)
    }

    /// Before iOS 15 a task cannot carry its own delegate, so the session delegate forwards to the registered one.
    func testDataDelegateReceivesOnlyItsOwnTaskUntilCompletion() {
        final class Recorder: NSObject, URLSessionDataDelegate {
            var events: [String] = []
            func urlSession(
                _: URLSession, dataTask _: URLSessionDataTask, didReceive _: URLResponse,
                completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
            ) {
                events.append("response")
                completionHandler(.cancel)
            }
            func urlSession(_: URLSession, dataTask _: URLSessionDataTask, didReceive data: Data) {
                events.append("data \(data.count)")
            }
            func urlSession(_: URLSession, task _: URLSessionTask, didCompleteWithError _: Error?) {
                events.append("complete")
            }
        }
        let policy = RedirectPolicyDelegate()
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let url = URL(string: "https://a.com/x")!
        let response = URLResponse(url: url, mimeType: nil, expectedContentLength: 3, textEncodingName: nil)
        let task = session.dataTask(with: url)
        let other = session.dataTask(with: url)
        let recorder = Recorder()
        policy.setDataDelegate(recorder, for: task)

        var dispositions: [URLSession.ResponseDisposition] = []
        for dataTask in [task, other] {
            policy.urlSession(session, dataTask: dataTask, didReceive: response) { dispositions.append($0) }
            policy.urlSession(session, dataTask: dataTask, didReceive: Data([1, 2, 3]))
            policy.urlSession(session, task: dataTask, didCompleteWithError: nil)
        }
        policy.urlSession(session, dataTask: task, didReceive: Data([4]))
        XCTAssertEqual(dispositions, [.cancel, .allow])
        XCTAssertEqual(recorder.events, ["response", "data 3", "complete"])
    }
}

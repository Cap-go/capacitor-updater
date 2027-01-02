import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Minimal loopback HTTP/1.1 server so the real URLSession transport can be exercised without the network.
///
/// It listens on a BSD socket that is bound and listening before `init` returns, so its port is known and the
/// kernel completes connections into the backlog even while this process is starved of CPU. An NWListener only
/// reports `.ready` asynchronously, and on loaded CI runners it was not ready within 5s, so a test could send its
/// request to port 0. `stop()` closes the socket synchronously, so later connections are refused at once.
final class LoopbackHTTPServer {
    struct Response {
        var status: Int
        var body: Data
        var headers: [String: String] = [:]
        /// Close the connection without a response, like a dropped mobile link.
        var dropConnection = false
        /// Send only this many body bytes, then close, while Content-Length announces the whole body.
        var truncateBodyAt: Int?
        /// Stream the response body in chunks of this size with `chunkDelay` between writes.
        var chunkSize: Int?
        var chunkDelay: TimeInterval = 0.01
        /// When set, waits nonblockingly until this returns true before sending the response headers.
        var waitBeforeResponse: (() -> Bool)?
        var waitBeforeResponseTimeout: TimeInterval = 2
        /// When set, waits nonblockingly until this returns true before sending each body chunk after the first.
        var waitBeforeContinuingBody: (() -> Bool)?
        var waitBeforeContinuingBodyTimeout: TimeInterval = 2
    }

    struct RecordedRequest {
        var method: String
        var path: String
        var headers: [String: String]
        var body: Data
    }

    enum SetupError: Error {
        case socket(String, Int32)
    }

    private let listenSocket: Int32
    private let port: UInt16
    private let acceptQueue = DispatchQueue(label: "capgo.loopback-http.accept")
    private let acceptSource: DispatchSourceRead
    private let lock = NSLock()
    private var handler: (RecordedRequest) -> Response = { _ in Response(status: 200, body: Data()) }
    private var recorded: [RecordedRequest] = []
    private var activeConnections = 0
    private var stopped = false
    private let listenerClosed = DispatchSemaphore(value: 0)

    init() throws {
        let socketFD = socket(AF_INET, SOCK_STREAM, 0)
        guard socketFD >= 0 else {
            throw SetupError.socket("socket", errno)
        }
        var reuse: Int32 = 1
        setsockopt(socketFD, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        do {
            port = try Self.bindLoopback(socketFD)
            guard listen(socketFD, 64) == 0 else {
                throw SetupError.socket("listen", errno)
            }
            try Self.setNonBlocking(socketFD)
        } catch {
            close(socketFD)
            throw error
        }
        listenSocket = socketFD
        acceptSource = DispatchSource.makeReadSource(fileDescriptor: socketFD, queue: acceptQueue)
        acceptSource.setEventHandler { [weak self] in
            self?.acceptPendingConnections()
        }
        acceptSource.setCancelHandler { [listenerClosed] in
            close(socketFD)
            listenerClosed.signal()
        }
        acceptSource.resume()
    }

    deinit {
        stop()
    }

    var baseURL: URL {
        return URL(string: "http://127.0.0.1:\(port)") ?? URL(fileURLWithPath: "/")
    }

    var requests: [RecordedRequest] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }

    func respond(_ handler: @escaping (RecordedRequest) -> Response) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    /// Stops accepting connections. The listening socket is closed before this returns, so a new connection to
    /// the old port is refused instead of reaching a listener that is still shutting down.
    func stop() {
        lock.lock()
        let wasStopped = stopped
        stopped = true
        lock.unlock()
        guard !wasStopped else {
            return
        }
        // The accept source's cancel handler closes the listening socket; wait for it so the port refuses
        // new connections once stop() returns.
        acceptSource.cancel()
        listenerClosed.wait()
    }

    /// Waits until accepted connections finish or `timeout` elapses (stray URLSession tasks after invalidate).
    func drain(timeout: TimeInterval = 2) {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            lock.lock()
            let active = activeConnections
            lock.unlock()
            if active == 0 {
                return
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.05))
        }
    }

    private static func bindLoopback(_ socketFD: Int32) throws -> UInt16 {
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        address.sin_port = 0
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        let bound = withUnsafeMutablePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { socketAddress in
                bind(socketFD, socketAddress, length) == 0 && getsockname(socketFD, socketAddress, &length) == 0
            }
        }
        guard bound else {
            throw SetupError.socket("bind", errno)
        }
        return UInt16(bigEndian: address.sin_port)
    }

    private static func setNonBlocking(_ socketFD: Int32) throws {
        let flags = fcntl(socketFD, F_GETFL)
        guard flags >= 0, fcntl(socketFD, F_SETFL, flags | O_NONBLOCK) == 0 else {
            throw SetupError.socket("fcntl", errno)
        }
    }

    private func acceptPendingConnections() {
        while true {
            let connectionFD = accept(listenSocket, nil, nil)
            guard connectionFD >= 0 else {
                return
            }
            var noSigPipe: Int32 = 1
            setsockopt(connectionFD, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
            // Accepted sockets inherit O_NONBLOCK from the listener on Darwin; the connection writes block.
            let flags = fcntl(connectionFD, F_GETFL)
            if flags >= 0 {
                _ = fcntl(connectionFD, F_SETFL, flags & ~O_NONBLOCK)
            }
            lock.lock()
            activeConnections += 1
            lock.unlock()
            LoopbackConnection(socketFD: connectionFD, server: self).start()
        }
    }

    fileprivate func connectionClosed() {
        lock.lock()
        activeConnections = max(0, activeConnections - 1)
        lock.unlock()
    }

    fileprivate func handle(_ request: RecordedRequest) -> Response {
        lock.lock()
        recorded.append(request)
        let handler = self.handler
        lock.unlock()
        return handler(request)
    }

    fileprivate static func parse(_ buffer: Data) -> RecordedRequest? {
        guard let headerEnd = buffer.range(of: Data("\r\n\r\n".utf8)),
              let head = String(data: buffer[buffer.startIndex..<headerEnd.lowerBound], encoding: .utf8) else {
            return nil
        }
        var lines = head.components(separatedBy: "\r\n")
        let requestLine = lines.removeFirst().components(separatedBy: " ")
        var headers: [String: String] = [:]
        for line in lines {
            guard let separator = line.firstIndex(of: ":") else {
                continue
            }
            let name = line[line.startIndex..<separator].lowercased()
            headers[name] = line[line.index(after: separator)...].trimmingCharacters(in: .whitespaces)
        }
        let contentLength = Int(headers["content-length"] ?? "0") ?? 0
        let body = buffer[headerEnd.upperBound...]
        guard body.count >= contentLength else {
            return nil
        }
        return RecordedRequest(
            method: requestLine.first ?? "",
            path: requestLine.count > 1 ? requestLine[1] : "",
            headers: headers,
            body: Data(body.prefix(contentLength))
        )
    }
}

/// One accepted connection: reads a request, then writes the configured response on its own serial queue,
/// so a slow or paused response never delays another connection.
private final class LoopbackConnection {
    private let socketFD: Int32
    private let server: LoopbackHTTPServer
    private let queue = DispatchQueue(label: "capgo.loopback-http.connection")
    private var readSource: DispatchSourceRead?
    private var buffer = Data()
    private var answered = false
    private var closed = false

    init(socketFD: Int32, server: LoopbackHTTPServer) {
        self.socketFD = socketFD
        self.server = server
    }

    func start() {
        let source = DispatchSource.makeReadSource(fileDescriptor: socketFD, queue: queue)
        source.setEventHandler { [self] in
            readAvailable()
        }
        readSource = source
        source.resume()
    }

    private func readAvailable() {
        var chunk = [UInt8](repeating: 0, count: 65536)
        let count = read(socketFD, &chunk, chunk.count)
        if count <= 0 {
            // The peer closed the connection (or it failed); nothing more can be sent.
            finish()
            return
        }
        // One request per connection: bytes after it are ignored.
        guard !answered else {
            return
        }
        buffer.append(contentsOf: chunk[0..<count])
        guard let request = LoopbackHTTPServer.parse(buffer) else {
            return
        }
        answered = true
        send(server.handle(request))
    }

    /// Polls `condition` on `queue` without blocking peer-close detection.
    private func waitThenContinue(
        condition: @escaping () -> Bool,
        deadline: Date,
        then action: @escaping () -> Void
    ) {
        guard !closed else {
            return
        }
        if condition() || Date() >= deadline {
            action()
            return
        }
        queue.asyncAfter(deadline: .now() + 0.01) { [self] in
            waitThenContinue(condition: condition, deadline: deadline, then: action)
        }
    }

    private func send(_ response: LoopbackHTTPServer.Response) {
        if let wait = response.waitBeforeResponse {
            let deadline = Date().addingTimeInterval(response.waitBeforeResponseTimeout)
            waitThenContinue(condition: wait, deadline: deadline) { [self] in
                var readyResponse = response
                readyResponse.waitBeforeResponse = nil
                send(readyResponse)
            }
            return
        }
        if response.dropConnection {
            finish()
            return
        }
        var head = "HTTP/1.1 \(response.status) Status\r\n"
        head += "Content-Length: \(response.body.count)\r\nConnection: close\r\n"
        for (name, value) in response.headers {
            head += "\(name): \(value)\r\n"
        }
        head += "\r\n"
        let bodyData = response.truncateBodyAt.map { Data(response.body.prefix($0)) } ?? response.body

        if let chunkSize = response.chunkSize, chunkSize > 0, bodyData.count > chunkSize {
            guard write(Data(head.utf8)) else {
                finish()
                return
            }
            sendChunks(of: bodyData, offset: 0, chunkSize: chunkSize, response: response)
            return
        }
        if response.truncateBodyAt != nil {
            // Headers and body go out in separate writes so a truncated body is a real mid-stream drop,
            // not one atomic read containing a short body with Content-Length still outstanding.
            if write(Data(head.utf8)) {
                _ = write(bodyData)
            }
            finish()
            return
        }
        var payload = Data(head.utf8)
        payload.append(bodyData)
        _ = write(payload)
        finish()
    }

    /// Writes slices of `body` separated by the response's chunk delay, then closes the connection.
    private func sendChunks(of body: Data, offset: Int, chunkSize: Int, response: LoopbackHTTPServer.Response) {
        let end = min(offset + chunkSize, body.count)
        guard write(body.subdata(in: offset..<end)), end < body.count else {
            finish()
            return
        }
        queue.asyncAfter(deadline: .now() + response.chunkDelay) { [self] in
            if let wait = response.waitBeforeContinuingBody {
                let deadline = Date().addingTimeInterval(response.waitBeforeContinuingBodyTimeout)
                waitThenContinue(condition: wait, deadline: deadline) { [self] in
                    sendChunks(of: body, offset: end, chunkSize: chunkSize, response: response)
                }
            } else {
                sendChunks(of: body, offset: end, chunkSize: chunkSize, response: response)
            }
        }
    }

    /// Blocking write of all of `data`; false once the peer has gone away.
    private func write(_ data: Data) -> Bool {
        guard !closed else {
            return false
        }
        return data.withUnsafeBytes { raw -> Bool in
            guard var pointer = raw.baseAddress else {
                return true
            }
            var remaining = raw.count
            while remaining > 0 {
                let written = Darwin.write(socketFD, pointer, remaining)
                if written < 0 {
                    if errno == EINTR {
                        continue
                    }
                    return false
                }
                remaining -= written
                pointer += written
            }
            return true
        }
    }

    private func finish() {
        guard !closed else {
            return
        }
        closed = true
        // Close the socket from the read source's cancel handler, so the source is gone before the descriptor
        // number can be reused by another connection.
        let socketFD = self.socketFD
        let server = self.server
        guard let source = readSource else {
            close(socketFD)
            server.connectionClosed()
            return
        }
        readSource = nil
        source.setCancelHandler {
            close(socketFD)
            server.connectionClosed()
        }
        source.cancel()
    }
}

/// Observes the real URLSession transport so the fixture can interrupt an established partial download.
private final class ProgressObservingCapgoUpdater: CapgoUpdater {
    private let progressLock = NSLock()
    private var partialBytesReceived: Int64 = 0
    private var transportAttempts: [String] = []

    var transportDiagnostics: [String] {
        progressLock.lock()
        defer { progressLock.unlock() }
        return transportAttempts
    }

    var partialDownloadBytes: Int64 {
        progressLock.lock()
        defer { progressLock.unlock() }
        return partialBytesReceived
    }

    /// Keeps the real request and resume behavior while forwarding progress to the test fixture.
    override func performDownloadRequest(
        _ request: URLRequest,
        label: String,
        resumeData: Data? = nil,
        onProgress: ((Int64, Int64) -> Void)? = nil
    ) -> DownloadRequestResult {
        let startedAt = Date()
        let result = super.performDownloadRequest(request, label: label, resumeData: resumeData) { received, expected in
            if received > 0 && received < expected {
                self.progressLock.lock()
                self.partialBytesReceived = max(self.partialBytesReceived, received)
                self.progressLock.unlock()
            }
            onProgress?(received, expected)
        }
        let failure: NSError?
        if case let .sessionTaskFailed(underlying)? = result.error as? CapgoUpdater.NetworkError {
            failure = underlying as NSError
        } else {
            failure = result.error as NSError?
        }
        progressLock.lock()
        transportAttempts.append(
            "resumeIn=\(resumeData?.count ?? 0) resumeOut=\(result.resumeData?.count ?? 0) " +
                "status=\(result.response?.statusCode ?? 0) " +
                "contentRange=\(result.response?.value(forHTTPHeaderField: "Content-Range") ?? "none") " +
                "timedOut=\(result.timedOut) error=\(failure?.domain ?? "none"):\(failure?.code ?? 0) " +
                "elapsedMs=\(Int(Date().timeIntervalSince(startedAt) * 1000))"
        )
        progressLock.unlock()
        return result
    }
}

final class NetworkTransportTests: XCTestCase {
    private final class CountingDownloadUpdater: CapgoUpdater {
        private(set) var downloadAttempts = 0
        private(set) var failedTransportAttempts = 0
        private(set) var injectedConnectionLosses = 0
        private(set) var summaries: [[String: String]] = []

        override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata: [String: String]) {
            if action == "download_manifest_file_fail" { summaries.append(metadata) }
        }

        var initialConnectionLosses = 0
        var responseAfterConnectionLosses: DownloadRequestResult?

        override func performDownloadRequest(
            _ request: URLRequest, label: String, resumeData: Data? = nil,
            onProgress: ((Int64, Int64) -> Void)? = nil
        ) -> DownloadRequestResult {
            downloadAttempts += 1
            let result: DownloadRequestResult
            if downloadAttempts <= initialConnectionLosses {
                injectedConnectionLosses += 1
                result = DownloadRequestResult(
                    fileURL: nil, response: nil,
                    error: NetworkError.sessionTaskFailed(URLError(.networkConnectionLost)), timedOut: false
                )
            } else if let responseAfterConnectionLosses {
                result = responseAfterConnectionLosses
            } else {
                result = super.performDownloadRequest(request, label: label, resumeData: resumeData, onProgress: onProgress)
            }
            if result.error != nil || result.timedOut {
                failedTransportAttempts += 1
            }
            return result
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    private final class NoGetAfterSuccessGuard {
        private let lock = NSLock()
        private(set) var attempts = 0
        private(set) var postSuccessAttempts = 0
        private var servedSuccess = false

        enum Phase {
            case rejectPostSuccess
            case attempt(number: Int)
        }

        func next() -> Phase {
            lock.lock()
            defer { lock.unlock() }
            if servedSuccess {
                postSuccessAttempts += 1
                return .rejectPostSuccess
            }
            attempts += 1
            return .attempt(number: attempts)
        }

        func markSuccess() {
            lock.lock()
            servedSuccess = true
            lock.unlock()
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    // swiftlint:disable:next implicitly_unwrapped_optional
    private var server: LoopbackHTTPServer!
    private var activeUpdaters: [CapgoUpdater] = []
    private var pendingStatsDirs: [URL] = []

    override func setUpWithError() throws {
        try super.setUpWithError()
        server = try LoopbackHTTPServer()
        activeUpdaters = []
        pendingStatsDirs = []
    }

    override func tearDownWithError() throws {
        finishAllUpdaters()
        for dir in pendingStatsDirs {
            try? FileManager.default.removeItem(at: dir)
        }
        pendingStatsDirs = []
        server.drain(timeout: 0.25)
        server.stop()
        server = nil
        try super.tearDownWithError()
    }

    private func makeUpdater(_ updater: CapgoUpdater = CapgoUpdater()) -> CapgoUpdater {
        updater.setLogger(Logger(withTag: "network-transport-tests", options: Logger.Options(level: .silent)))
        updater.timeout = 5
        // The loopback test server is plain http.
        updater.httpsOnly = false
        let statsDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("capgo-stats-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: statsDir, withIntermediateDirectories: true)
        updater.pendingStatsDirectoryOverride = statsDir
        pendingStatsDirs.append(statsDir)
        activeUpdaters.append(updater)
        return updater
    }

    /// Shutdown and drop references before URLSession invalidation so the loopback port is not reused mid-flight.
    private func releaseUpdater(_ updater: CapgoUpdater) {
        updater.shutdown()
        activeUpdaters.removeAll { $0 === updater }
        server.drain(timeout: 0.25)
        RunLoop.current.run(until: Date().addingTimeInterval(0.05))
    }

    private func finishAllUpdaters() {
        for updater in activeUpdaters {
            updater.shutdown()
        }
        activeUpdaters.removeAll()
    }

    func testDeleteBurstPreservesEarlierStatsAtCapacity() throws {
        let updater = makeUpdater()
        updater.statsUrl = server.baseURL.absoluteString
        let statsDir = try XCTUnwrap(updater.pendingStatsDirectoryOverride)
        updater.sendStats(action: "download_fail", versionName: "previous")
        for index in 0..<250 {
            updater.sendStats(action: "delete", versionName: "obsolete-\(index)")
        }

        releaseUpdater(updater)
        let data = try Data(contentsOf: statsDir.appendingPathComponent("capgo_pending_stats.json"))
        let events = try JSONDecoder().decode([StatsEvent].self, from: data)
        XCTAssertEqual(events.count, 200)
        XCTAssertEqual(events.first?.action, "download_fail")
        XCTAssertEqual(events.filter { $0.action == "delete" }.count, 199)
    }

    func testReleasedUpdaterDoesNotRecreatePendingStatsDirectory() throws {
        var updater: CapgoUpdater? = makeUpdater()
        weak var releasedUpdater = updater
        let statsDir = try XCTUnwrap(updater?.pendingStatsDirectoryOverride)
        updater?.statsUrl = server.baseURL.absoluteString
        updater?.sendStats(action: "download_complete", versionName: "shutdown-test")

        releaseUpdater(try XCTUnwrap(updater))
        let persistedData = try Data(contentsOf: statsDir.appendingPathComponent("capgo_pending_stats.json"))
        let events = try JSONDecoder().decode([StatsEvent].self, from: persistedData)
        XCTAssertEqual(events.map(\.action), ["download_complete"], "shutdown must persist queued stats before returning")
        try FileManager.default.removeItem(at: statsDir)
        updater = nil

        XCTAssertNil(releasedUpdater)
        XCTAssertFalse(FileManager.default.fileExists(atPath: statsDir.path), "deinit must not persist stats again after shutdown")
    }

    func testManifestRecoversFromTransientStatusWithoutRestartingBundle() throws {
        let body = Data("<html>recovered \(UUID().uuidString)</html>".utf8)
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let hash = CryptoCipher.calcChecksum(filePath: file)
        let attemptGuard = NoGetAfterSuccessGuard()
        server.respond { _ in
            switch attemptGuard.next() {
            case .rejectPostSuccess:
                return .init(status: 500, body: Data())
            case .attempt(let number):
                let status = number == 1 ? 503 : 200
                if status == 200 {
                    attemptGuard.markSuccess()
                }
                return .init(status: status, body: status == 200 ? body : Data())
            }
        }
        let updater = makeUpdater()
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "manifest-retry-test", options: Logger.Options(level: .silent)))
        let installed = try updater.downloadManifest(manifest: [ManifestEntry(
            file_name: "index.html", file_hash: hash,
            download_url: server.baseURL.appendingPathComponent(UUID().uuidString).absoluteString
        )], version: UUID().uuidString, sessionKey: "")
        defer { _ = updater.delete(id: installed.getId()) }
        server.drain(timeout: 0.25)
        // URLSession may issue an extra GET after 503 before surfacing the failure to our retry loop,
        // so expect at least one 503 and a final 200, and at most three hits on the test server.
        XCTAssertGreaterThanOrEqual(attemptGuard.attempts, 2)
        XCTAssertLessThanOrEqual(attemptGuard.attempts, 3)
        XCTAssertEqual(attemptGuard.postSuccessAttempts, 0, "unexpected GET after successful download")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    /// Verifies recovery and exact installed content after two dropped connections, allowing internal URLSession retries.
    func testManifestRetriesDroppedConnections() throws {
        let body = Data("<html>reconnected \(UUID().uuidString)</html>".utf8)
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let hash = CryptoCipher.calcChecksum(filePath: file)
        let attemptGuard = NoGetAfterSuccessGuard()
        // Two drops: URLSession may replay a GET once by itself, so success needs the plugin retry.
        server.respond { _ in
            switch attemptGuard.next() {
            case .rejectPostSuccess:
                return .init(status: 500, body: Data())
            case .attempt(let number):
                let drop = number <= 2
                if !drop {
                    attemptGuard.markSuccess()
                }
                return .init(status: 200, body: body, dropConnection: drop)
            }
        }
        let updater = makeUpdater()
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "manifest-drop-test", options: Logger.Options(level: .silent)))
        let installed = try updater.downloadManifest(manifest: [ManifestEntry(
            file_name: "index.html", file_hash: hash,
            download_url: server.baseURL.appendingPathComponent(UUID().uuidString).absoluteString
        )], version: UUID().uuidString, sessionKey: "")
        defer { _ = updater.delete(id: installed.getId()) }
        // Two drops plus URLSession's own replays can hit the server more than three times before success.
        XCTAssertGreaterThanOrEqual(attemptGuard.attempts, 3)
        XCTAssertLessThanOrEqual(attemptGuard.attempts, 5)
        XCTAssertEqual(attemptGuard.postSuccessAttempts, 0, "unexpected GET after successful download")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    /// Verifies the resumed offset and assembled content while allowing URLSession's internal request retries.
    func testManifestResumesInterruptedTransferInsteadOfRestarting() throws {
        var body = Data()
        for index in 0..<4096 {
            body.append(contentsOf: Array("line \(index) \(UUID().uuidString)\n".utf8))
        }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let hash = CryptoCipher.calcChecksum(filePath: file)
        let cut = body.count / 2
        let chunkSize = 32_768
        let progressUpdater = ProgressObservingCapgoUpdater()
        defer {
            let requests = server.requests.map {
                "\($0.method) range=\($0.headers["range"] ?? "none") ifRange=\($0.headers["if-range"] ?? "none")"
            }
            print("Manifest resume requests: \(requests)")
            print("Manifest resume transport: \(progressUpdater.transportDiagnostics)")
        }
        let lock = NSLock()
        var attempts = 0
        var resumedFrom: String?
        var receivedChunkBeforeDrop = false
        server.respond { request in
            lock.lock()
            attempts += 1
            let first = attempts == 1
            if !first { resumedFrom = request.headers["range"] }
            lock.unlock()
            let validators = ["ETag": "\"capgo-resume\"", "Accept-Ranges": "bytes"]
            if first {
                // A completed server write does not mean URLSession has received the bytes yet.
                // Wait for a full chunk before sending the remaining truncated body and closing.
                return .init(
                    status: 200, body: body, headers: validators, truncateBodyAt: cut,
                    chunkSize: chunkSize,
                    waitBeforeContinuingBody: {
                        let received = progressUpdater.partialDownloadBytes >= Int64(chunkSize)
                        if received {
                            lock.lock()
                            receivedChunkBeforeDrop = true
                            lock.unlock()
                        }
                        return received
                    }
                )
            }
            guard let range = request.headers["range"], range.hasPrefix("bytes="),
                  let start = Int(range.dropFirst("bytes=".count).split(separator: "-").first ?? "") else {
                return .init(status: 200, body: body, headers: validators)
            }
            var headers = validators
            headers["Content-Range"] = "bytes \(start)-\(body.count - 1)/\(body.count)"
            return .init(status: 206, body: body.subdata(in: start..<body.count), headers: headers)
        }
        let updater = makeUpdater(progressUpdater)
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "manifest-resume-test", options: Logger.Options(level: .silent)))
        let installed = try updater.downloadManifest(manifest: [ManifestEntry(
            file_name: "app.js", file_hash: hash,
            download_url: server.baseURL.appendingPathComponent(UUID().uuidString).absoluteString
        )], version: UUID().uuidString, sessionKey: "")
        defer { _ = updater.delete(id: installed.getId()) }
        lock.lock()
        let attemptCount = attempts
        let range = resumedFrom
        let didReceiveChunkBeforeDrop = receivedChunkBeforeDrop
        lock.unlock()
        XCTAssertTrue(didReceiveChunkBeforeDrop, "fixture disconnected before the client received a partial download")
        // URLSession can retry a request internally, so the wire count is not the plugin retry count.
        XCTAssertGreaterThanOrEqual(attemptCount, 2)
        // The final retry continued the interrupted transfer rather than fetching from byte 0.
        let start = Int(range?.dropFirst("bytes=".count).split(separator: "-").first ?? "") ?? 0
        XCTAssertGreaterThan(start, 0, "retry did not resume: \(range ?? "no Range header")")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("app.js")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    func testContentRangeStartParsing() {
        XCTAssertEqual(CapgoUpdater.contentRangeStart("bytes 100-199/200"), 100)
        XCTAssertEqual(CapgoUpdater.contentRangeStart("bytes 0-9/10"), 0)
        XCTAssertNil(CapgoUpdater.contentRangeStart(nil))
        XCTAssertNil(CapgoUpdater.contentRangeStart("bytes */200"))
        XCTAssertNil(CapgoUpdater.contentRangeStart("items 1-2/3"))
    }

    func testManifestRetryClassificationUnwrapsTransportErrors() {
        typealias NetworkError = CapgoUpdater.NetworkError
        for code in [URLError.Code.networkConnectionLost, .notConnectedToInternet, .cannotConnectToHost, .timedOut] {
            XCTAssertTrue(CapgoUpdater.isRetryableManifestError(NetworkError.sessionTaskFailed(URLError(code))), "\(code)")
        }
        XCTAssertFalse(CapgoUpdater.isRetryableManifestError(NetworkError.sessionTaskFailed(URLError(.cancelled))))
        XCTAssertFalse(CapgoUpdater.isRetryableManifestError(NetworkError.sessionTaskFailed(URLError(.serverCertificateUntrusted))))
        XCTAssertTrue(CapgoUpdater.isRetryableManifestError(NSError(domain: "StatusCodeError", code: 503)))
        XCTAssertTrue(CapgoUpdater.isRetryableManifestError(NSError(domain: "StatusCodeError", code: 408)))
        XCTAssertFalse(CapgoUpdater.isRetryableManifestError(NSError(domain: "StatusCodeError", code: 429)))
        XCTAssertFalse(CapgoUpdater.isRetryableManifestError(NSError(domain: "StatusCodeError", code: 404)))
        XCTAssertFalse(CapgoUpdater.isRetryableManifestError(NSError(domain: "ChecksumError", code: 1)))
        XCTAssertTrue(CapgoUpdater.isRetryableManifestError(NSError(domain: CapgoUpdater.manifestResumeErrorDomain, code: 1)))
    }

    func testManifestSummaryCountsRejectedEntriesBeforeScheduling() throws {
        let updater = CountingDownloadUpdater()
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        let version = UUID().uuidString
        defer {
            for bundle in updater.list(raw: true) where bundle.getVersionName() == version {
                _ = updater.delete(id: bundle.getId())
            }
        }
        let entries = [nil, "first.js", "second.js"].map {
            ManifestEntry(file_name: $0, file_hash: "", download_url: server.baseURL.absoluteString)
        }
        XCTAssertThrowsError(try updater.downloadManifest(manifest: entries, version: version, sessionKey: ""))
        let summary = try XCTUnwrap(updater.summaries.first)
        XCTAssertEqual(updater.summaries.count, 1)
        XCTAssertEqual(summary["files_failed"], "3")
        XCTAssertEqual(summary["error_code"], "1")
        XCTAssertEqual(summary["first_file"], "first.js")
        XCTAssertEqual(summary["failure_stage"], "prepare_or_schedule")
        XCTAssertEqual(updater.downloadAttempts, 0)
    }

    func testManifestSummaryPreservesTransportDomainAndCode() throws {
        let updater = CountingDownloadUpdater()
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        updater.initialConnectionLosses = ManifestRetries.maxAttempts
        updater.manifestRetryPause = { _ in /* No real waiting in tests. */ }
        let version = UUID().uuidString
        defer {
            for bundle in updater.list(raw: true) where bundle.getVersionName() == version {
                _ = updater.delete(id: bundle.getId())
            }
        }
        XCTAssertThrowsError(try updater.downloadManifest(manifest: [ManifestEntry(
            file_name: UUID().uuidString, file_hash: String(repeating: "a", count: 64),
            download_url: server.baseURL.absoluteString
        )], version: version, sessionKey: ""))
        XCTAssertEqual(updater.summaries.count, 1)
        let summary = try XCTUnwrap(updater.summaries.first)
        XCTAssertEqual(summary["error_type"], NSURLErrorDomain)
        XCTAssertEqual(summary["error_code"], String(NSURLErrorNetworkConnectionLost))
        XCTAssertNil(summary["http_status"])
    }

    func testManifestPermanentFailuresAndRetryBudget() throws {
        try assertManifestRetryBudget(dropFirstConnection: false)
    }

    func testManifestRetryBudgetExcludesURLSessionReplay() throws {
        try assertManifestRetryBudget(dropFirstConnection: true)
    }

    func testManifestRetryBudgetIncludesSurfacedConnectionLoss() throws {
        for initialConnectionLosses in 1...2 {
            try assertManifestRetryBudget(dropFirstConnection: false, initialConnectionLosses: initialConnectionLosses)
        }
    }

    private func assertManifestRetryBudget(dropFirstConnection: Bool, initialConnectionLosses: Int = 0) throws {
        for status in [404, 429, 503, 200] {
            let updater = CountingDownloadUpdater()
            updater.initialConnectionLosses = initialConnectionLosses
            updater.manifestRetryPause = { _ in /* No real waiting in tests. */ }
            _ = makeUpdater(updater)
            defer { releaseUpdater(updater) }
            CryptoCipher.setLogger(Logger(withTag: "manifest-failure-test", options: Logger.Options(level: .silent)))
            let version = UUID().uuidString
            defer {
                for bundle in updater.list(raw: true) where bundle.getVersionName() == version {
                    _ = updater.delete(id: bundle.getId())
                }
            }
            let expected = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            try Data(UUID().uuidString.utf8).write(to: expected)
            defer { try? FileManager.default.removeItem(at: expected) }
            let hash = CryptoCipher.calcChecksum(filePath: expected)
            var responseCount = 0
            server.respond { _ in
                responseCount += 1
                return .init(status: status, body: Data("incorrect".utf8), dropConnection: dropFirstConnection && responseCount == 1)
            }
            let downloadURL = server.baseURL.appendingPathComponent(UUID().uuidString)
            let downloadedFile = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: downloadedFile) }
            if initialConnectionLosses > 0 {
                // Keep the injected-loss cases deterministic even when the runner's loopback transport stalls.
                if status == 200 {
                    try Data("incorrect".utf8).write(to: downloadedFile)
                }
                updater.responseAfterConnectionLosses = CapgoUpdater.DownloadRequestResult(
                    fileURL: status == 200 ? downloadedFile : nil,
                    response: try XCTUnwrap(HTTPURLResponse(url: downloadURL, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)),
                    error: nil, timedOut: false
                )
            }
            XCTAssertThrowsError(try updater.downloadManifest(manifest: [ManifestEntry(
                file_name: "index.html", file_hash: hash,
                download_url: downloadURL.absoluteString
            )], version: version, sessionKey: "")) { error in
                let failure = error as NSError
                XCTAssertEqual(failure.domain, status == 200 ? "ChecksumError" : "StatusCodeError")
                XCTAssertEqual(failure.code, status == 200 ? 1 : status)
            }
            XCTAssertEqual(updater.summaries.count, 1)
            let summary = try XCTUnwrap(updater.summaries.first)
            XCTAssertEqual(summary["first_file"], "index.html")
            XCTAssertEqual(summary["files_completed"], "0")
            XCTAssertEqual(summary["files_failed"], "1")
            XCTAssertEqual(summary["files_total"], "1")
            XCTAssertEqual(summary["http_status"], status == 200 ? nil : String(status))
            XCTAssertFalse((summary["attempt_id"] ?? "").isEmpty)
            // Internal URLSession replays do not consume plugin attempts; surfaced transport
            // errors do. A permanent response must never earn another attempt of its own.
            XCTAssertEqual(updater.injectedConnectionLosses, initialConnectionLosses)
            if initialConnectionLosses > 0 {
                XCTAssertEqual(updater.failedTransportAttempts, initialConnectionLosses)
            }
            let expectedAttempts = status == 503 ? ManifestRetries.quickAttempts : 1 + updater.failedTransportAttempts
            XCTAssertEqual(updater.downloadAttempts, expectedAttempts, "HTTP status \(status)")
            XCTAssertLessThanOrEqual(updater.downloadAttempts, ManifestRetries.quickAttempts, "HTTP status \(status)")
        }
    }

    /// Answers manifest requests from a script. Waits advance a virtual clock, so nothing sleeps.
    private final class OutageUpdater: CapgoUpdater {
        private let lock = NSLock()
        private var time: TimeInterval = 0
        private var requestCount = 0
        /// Status of one request from its file name and the virtual time; nil is a request without an answer.
        var status: (String, TimeInterval) -> Int? = { _, _ in 200 }
        /// The error of a request without an answer.
        var dropCode: URLError.Code = .networkConnectionLost
        /// Returns drops as the resume failure a resumed request reports.
        var wrapDropsAsResumeFailures = false
        var bodyError: URLError.Code?
        var onPause: (TimeInterval) -> Void = { _ in /* Nothing to observe by default. */ }

        var now: TimeInterval {
            lock.lock()
            defer { lock.unlock() }
            return time
        }

        var requests: Int {
            lock.lock()
            defer { lock.unlock() }
            return requestCount
        }

        func advance(_ seconds: TimeInterval) {
            lock.lock()
            time += seconds
            lock.unlock()
        }

        func useVirtualTime() {
            manifestRetryClock = { [weak self] in self?.now ?? 0 }
            manifestRetryPause = { [weak self] seconds in
                self?.advance(seconds)
                self?.onPause(seconds)
            }
        }

        override func performDownloadRequest(
            _ request: URLRequest, label _: String, resumeData _: Data? = nil,
            onProgress _: ((Int64, Int64) -> Void)? = nil
        ) -> DownloadRequestResult {
            lock.lock()
            requestCount += 1
            lock.unlock()
            guard let url = request.url, let status = status(url.lastPathComponent, now) else {
                let drop = NetworkError.sessionTaskFailed(URLError(dropCode))
                let error: Error = wrapDropsAsResumeFailures ? NSError(
                    domain: CapgoUpdater.manifestResumeErrorDomain, code: 2, userInfo: [NSUnderlyingErrorKey: drop]
                ) : drop
                return DownloadRequestResult(fileURL: nil, response: nil, error: error, timedOut: false)
            }
            let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: nil)
            if let bodyError {
                let failure = NetworkError.sessionTaskFailed(URLError(bodyError))
                return DownloadRequestResult(fileURL: nil, response: response, error: failure, timedOut: false)
            }
            var file: URL?
            if status == 200 {
                let body = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
                try? Data(url.path.utf8).write(to: body)
                file = body
            }
            return DownloadRequestResult(fileURL: file, response: response, error: nil, timedOut: false)
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    private func withOutageUpdater(files: Int, _ body: (OutageUpdater, @escaping () throws -> BundleInfo) throws -> Void) throws {
        let updater = OutageUpdater()
        updater.useVirtualTime()
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "manifest-outage-test", options: Logger.Options(level: .silent)))
        let version = UUID().uuidString
        defer {
            for bundle in updater.list(raw: true) where bundle.getVersionName() == version {
                _ = updater.delete(id: bundle.getId())
            }
        }
        let manifest = (0..<files).map { index -> ManifestEntry in
            let url = server.baseURL.appendingPathComponent(version).appendingPathComponent("file-\(index).js")
            let checksum = CryptoCipher.RunningChecksum()
            checksum.update(Data(url.path.utf8))
            return ManifestEntry(file_name: "file-\(index).js", file_hash: checksum.hex(), download_url: url.absoluteString)
        }
        try body(updater) { try updater.downloadManifest(manifest: manifest, version: version, sessionKey: "") }
    }

    private func makeRetries(
        now: @escaping () -> TimeInterval = { 0 }, pause: @escaping (TimeInterval) -> Void = { _ in /* No real waiting. */ },
        launchWaiting: @escaping () -> Bool = { false }
    ) -> ManifestRetries {
        ManifestRetries(clock: now, pause: pause, shouldStop: { false }, launchWaiting: launchWaiting)
    }

    func testManifestRidesOutShortDropsAndOffline() throws {
        for (code, seconds) in [(URLError.Code.networkConnectionLost, 1.0), (.networkConnectionLost, 5.0), (.timedOut, 3.0),
                                (.notConnectedToInternet, 3.0), (.cannotConnectToHost, 3.0)] {
            try withOutageUpdater(files: 1) { updater, download in
                updater.dropCode = code
                updater.status = { _, now in now < seconds ? nil : 200 }
                let installed = try download()
                XCTAssertEqual(installed.getStatus(), BundleStatus.PENDING.storedValue)
                // Doubling waits: the next try comes at most about one outage length after the network is back.
                XCTAssertLessThanOrEqual(updater.now, 2.5 * seconds + 0.5, "\(code)")
            }
        }
    }

    func testManifestManyFilesRideOutADrop() throws {
        try withOutageUpdater(files: 40) { updater, download in
            // Concurrent waits overlap. Adding each worker's delay would exhaust the shared deadline artificially.
            let start = ProcessInfo.processInfo.systemUptime
            updater.manifestRetryClock = { ProcessInfo.processInfo.systemUptime }
            updater.manifestRetryPause = { Thread.sleep(forTimeInterval: $0) }
            updater.status = { _, _ in ProcessInfo.processInfo.systemUptime - start < 3 ? nil : 200 }
            XCTAssertEqual(try download().getStatus(), BundleStatus.PENDING.storedValue)
            XCTAssertGreaterThan(updater.requests, 40)
        }
    }

    func testManifestCancellationTakesPrecedenceOverStalledErrorBody() throws {
        try withOutageUpdater(files: 1) { updater, download in
            updater.status = { _, _ in 503 }
            updater.bodyError = .cancelled
            XCTAssertThrowsError(try download()) { error in
                let cause = CapgoUpdater.manifestFailureCause(error)
                XCTAssertEqual(cause.domain, NSURLErrorDomain)
                XCTAssertEqual(cause.code, NSURLErrorCancelled)
            }
            XCTAssertEqual(updater.requests, 1)
        }
    }

    func testInterruptedManifestBodyKeepsHTTPFailureStatus() throws {
        for status in [503, 200] {
            try withOutageUpdater(files: 1) { updater, download in
                updater.status = { _, _ in status }
                updater.bodyError = .networkConnectionLost
                XCTAssertThrowsError(try download())
                XCTAssertEqual(updater.requests, status == 503 ? ManifestRetries.quickAttempts : ManifestRetries.maxAttempts)
            }
        }
    }

    func testLateSuccessfulManifestProbeCannotInstallAFile() throws {
        try withOutageUpdater(files: 1) { updater, download in
            updater.status = { [weak updater] _, _ in
                guard let updater, updater.requests > ManifestRetries.quickAttempts else { return nil }
                updater.advance(ManifestRetries.longWaitWindow)
                return 200
            }
            XCTAssertThrowsError(try download())
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts + 1)
        }
    }

    func testInFlightManifestProbeExpiresAtSharedDeadline() {
        var now: TimeInterval = 0
        let retries = makeRetries(now: { now }, pause: { now += $0 })
        XCTAssertTrue(retries.wait(afterAttempt: 3, retryable: true, networkDrop: true))
        XCTAssertEqual(retries.remainingProbeTime(), ManifestRetries.longWaitWindow - now)
        now = ManifestRetries.longWaitWindow
        let done = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            XCTAssertFalse(retries.beforeRequest())
            done.signal()
        }
        XCTAssertEqual(done.wait(timeout: .now() + 5), .success)
        XCTAssertFalse(retries.succeeded())
        XCTAssertFalse(retries.beforeRequest())
    }

    func testManifestRetryableAnswerAndRejectedResumeReleaseSiblings() {
        for clean in [false, true] {
            var now: TimeInterval = 0
            var launch = false
            let retries = makeRetries(now: { now }, pause: { now += $0 }, launchWaiting: { launch })
            XCTAssertTrue(retries.wait(afterAttempt: 3, retryable: true, networkDrop: true))
            let start = now
            XCTAssertTrue(retries.wait(afterAttempt: clean ? 4 : 1, retryable: true, networkDrop: false, cleanGetFallback: clean))
            XCTAssertEqual(now - start, clean ? 0.75 : 0.25, accuracy: 0.001)
            launch = true
            let done = DispatchSemaphore(value: 0)
            DispatchQueue.global().async {
                XCTAssertTrue(retries.beforeRequest())
                done.signal()
            }
            XCTAssertEqual(done.wait(timeout: .now() + 5), .success)
        }
    }

    func testManifestServerErrorKeepsTheQuickAttemptsOnly() throws {
        // HTTP errors are answers from the server: they never start the longer waits.
        for status in [500, 503, 504, 408] {
            try withOutageUpdater(files: 1) { updater, download in
                updater.status = { _, now in now < 3 ? status : 200 }
                XCTAssertThrowsError(try download())
                XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts, "HTTP status \(status)")
                XCTAssertEqual(updater.now, 0.75, accuracy: 0.001, "HTTP status \(status)")
            }
        }
    }

    func testManifestDeadServerGetsNoMoreRequestsThanBefore() throws {
        try withOutageUpdater(files: 200) { updater, download in
            updater.status = { _, _ in 503 }
            XCTAssertThrowsError(try download())
            XCTAssertLessThanOrEqual(updater.requests, CapgoUpdater.manifestMaxConcurrentFiles * ManifestRetries.quickAttempts)
        }
    }

    func testManifestDeadNetworkCostsAtMostThreeProbes() throws {
        try withOutageUpdater(files: 1) { updater, download in
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts + ManifestRetries.maxProbes)
            // 0.75 s of quick waits, then 1, 2 and 4 s with up to 25% jitter.
            XCTAssertGreaterThanOrEqual(updater.now, 7.74)
            XCTAssertLessThanOrEqual(updater.now, 9.5)
        }
    }

    func testManifestDeadNetworkWithManyFilesCostsAtMostThreeProbes() throws {
        try withOutageUpdater(files: 200) { updater, download in
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            let before = CapgoUpdater.manifestMaxConcurrentFiles * ManifestRetries.quickAttempts
            XCTAssertLessThanOrEqual(updater.requests, before + ManifestRetries.maxProbes)
        }
    }

    func testManifestServerErrorAfterADropEndsTheOutage() throws {
        try withOutageUpdater(files: 1) { updater, download in
            updater.status = { _, now in now < 1 ? nil : 503 }
            XCTAssertThrowsError(try download())
            // Three quick tries in the drop, then the first probe gets a 503 and the download fails.
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts + 1)
        }
    }

    func testManifestSlowTimeoutsAddOneProbeAtMost() throws {
        try withOutageUpdater(files: 1) { updater, download in
            // Every request hangs until a 20 s timeout.
            updater.dropCode = .timedOut
            updater.status = { [weak updater] _, _ in
                updater?.advance(20)
                return nil
            }
            XCTAssertThrowsError(try download())
            // The first probe wait opens the window and the next timeout uses it up.
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts + 1)
        }
    }

    func testManifestPermanentErrorFailsWithoutWaiting() throws {
        for status in [404, 403, 429] {
            try withOutageUpdater(files: 1) { updater, download in
                updater.status = { _, _ in status }
                XCTAssertThrowsError(try download())
                XCTAssertEqual(updater.requests, 1)
                XCTAssertEqual(updater.now, 0)
            }
        }
    }

    func testManifestPermanentErrorOfOneFileEndsTheProbeOfAnother() throws {
        final class FailureLogger: Logger {
            let recorded = DispatchSemaphore(value: 0)

            override func error(_ message: String) {
                // The worker logs the failed file after publishing its failure and cancelling siblings.
                if message.contains("file-1.js") { recorded.signal() }
            }

            deinit {
                // No owned resources to release.
            }
        }

        try withOutageUpdater(files: 2) { updater, download in
            let started = DispatchSemaphore(value: 0)
            let probing = DispatchSemaphore(value: 0)
            let logger = FailureLogger(withTag: "manifest-failure", options: Logger.Options(level: .silent))
            updater.setLogger(logger)
            var waitingForFailure = true
            updater.onPause = { [weak updater] _ in
                guard let updater, updater.now > 1, waitingForFailure else { return }
                waitingForFailure = false
                probing.signal()
                XCTAssertEqual(logger.recorded.wait(timeout: .now() + 10), .success)
            }
            updater.status = { file, now in
                if file == "file-1.js" {
                    started.signal()
                    XCTAssertEqual(probing.wait(timeout: .now() + 10), .success)
                    return 404
                }
                // Admit the sibling before the first drop. A probe would block any new requests.
                if now == 0 { XCTAssertEqual(started.wait(timeout: .now() + 10), .success) }
                return nil
            }
            XCTAssertThrowsError(try download()) { XCTAssertEqual(($0 as NSError).code, 404) }
            XCTAssertEqual(updater.requests, 1 + ManifestRetries.quickAttempts)
        }
    }

    func testManifestProbeWaitEndsWithinOneStepOfShutdown() throws {
        try withOutageUpdater(files: 1) { updater, download in
            var pausesAfterShutdown = 0
            var isShutDown = false
            updater.onPause = { [weak updater] seconds in
                guard let updater else { return }
                XCTAssertLessThanOrEqual(seconds, 0.051)
                if isShutDown { pausesAfterShutdown += 1 }
                if updater.now > 1, !isShutDown {
                    isShutDown = true
                    updater.shutdown()
                }
            }
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertTrue(isShutDown)
            XCTAssertEqual(pausesAfterShutdown, 0)
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts)
        }
    }

    func testManifestKeepsQuickAttemptsWhileALaunchWaits() throws {
        try withOutageUpdater(files: 1) { updater, download in
            var asked = 0
            updater.isLaunchWaitingForUpdate = {
                asked += 1
                return true
            }
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertEqual(asked, 1)
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts)
        }
    }

    func testManifestLaunchThatJoinsDuringAProbeWaitEndsItWithinOneStep() {
        for probe in 0..<ManifestRetries.maxProbes {
            // First step, mid wait, and the last full step of the shortest wait.
            for joinsAfter in [0.001, 0.5, pow(2, Double(probe)) - 0.001] {
                var now: TimeInterval = 0
                var joinAt = TimeInterval.infinity
                let retries = makeRetries(now: { now }, pause: { now += $0 }, launchWaiting: { now >= joinAt })
                // Use up the earlier probes of this download.
                for _ in 0..<probe {
                    XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
                    retries.succeeded()
                }
                let start = now
                joinAt = start + joinsAfter
                XCTAssertFalse(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
                XCTAssertGreaterThanOrEqual(now - start, joinsAfter - 0.0001)
                XCTAssertLessThan(now - start, joinsAfter + 0.051)
            }
        }
    }

    func testManifestLaunchThatJoinsDuringAProbeWaitSendsNoMoreRequests() throws {
        try withOutageUpdater(files: 1) { updater, download in
            var isLaunchWaiting = false
            var pausesAfterJoin = 0
            updater.isLaunchWaitingForUpdate = { isLaunchWaiting }
            updater.onPause = { [weak updater] _ in
                guard let updater else { return }
                if isLaunchWaiting { pausesAfterJoin += 1 }
                // Past the two quick waits: the file probes the outage.
                if updater.now > 1 { isLaunchWaiting = true }
            }
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertTrue(isLaunchWaiting)
            XCTAssertEqual(pausesAfterJoin, 0)
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts)
        }
    }

    func testManifestQuickWaitsAndServerErrorsNeverReadTheLaunch() {
        var asked = 0
        let retries = makeRetries(launchWaiting: {
            asked += 1
            return true
        })
        for attempt in 1..<ManifestRetries.quickAttempts {
            XCTAssertTrue(retries.wait(afterAttempt: attempt, retryable: true, networkDrop: true))
        }
        XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: false, cleanGetFallback: true))
        XCTAssertFalse(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: false))
        XCTAssertTrue(retries.beforeRequest())
        XCTAssertEqual(asked, 0)
    }

    func testManifestQuickWaitsKeepTheirLengthAndProbesDouble() {
        var now: TimeInterval = 0
        let retries = makeRetries(now: { now }, pause: { now += $0 })
        for attempt in 1..<ManifestRetries.quickAttempts {
            let start = now
            XCTAssertTrue(retries.wait(afterAttempt: attempt, retryable: true, networkDrop: true))
            // Exactly the waits from before this change, without jitter.
            XCTAssertEqual(now - start, 0.25 * Double(attempt), accuracy: 0.0001)
        }
        for probe in 0..<ManifestRetries.maxProbes {
            let start = now
            XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts + probe, retryable: true, networkDrop: true))
            let base = pow(2, Double(probe))
            XCTAssertGreaterThanOrEqual(now - start, base - 0.001)
            XCTAssertLessThanOrEqual(now - start, base * 1.25 + 0.051)
        }
        XCTAssertFalse(retries.wait(afterAttempt: ManifestRetries.maxAttempts, retryable: true, networkDrop: true))
    }

    func testManifestFilesWaitForTheProbeWithoutRequests() {
        let owner = Thread.current
        let holding = DispatchSemaphore(value: 0)
        let resume = DispatchSemaphore(value: 0)
        let released = DispatchSemaphore(value: 0)
        let retries = makeRetries(pause: { _ in
            guard Thread.current !== owner else { return }
            holding.signal()
            XCTAssertEqual(resume.wait(timeout: .now() + 5), .success)
        })
        XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
        DispatchQueue.global().async {
            XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
            XCTAssertTrue(retries.beforeRequest())
            released.signal()
        }
        XCTAssertEqual(holding.wait(timeout: .now() + 5), .success)
        XCTAssertTrue(retries.beforeRequest())
        retries.succeeded()
        resume.signal()
        XCTAssertEqual(released.wait(timeout: .now() + 5), .success)
    }

    func testRecoveredProbeLosesItsDeadlineWhileStreaming() {
        var now: TimeInterval = 0
        let retries = makeRetries(now: { now }, pause: { now += $0 })
        XCTAssertTrue(retries.wait(afterAttempt: 3, retryable: true, networkDrop: true))
        XCTAssertNotNil(retries.remainingProbeTime())
        XCTAssertTrue(retries.succeeded())
        now += ManifestRetries.longWaitWindow
        XCTAssertNil(retries.remainingProbeTime())
        XCTAssertTrue(retries.succeeded())
    }

    func testManifestAdmissionReportsSiblingCancellationInsteadOfPreviousFailure() {
        let retries = ManifestRetries(clock: { 0 }, pause: { _ in XCTFail("unexpected wait") },
                                      shouldStop: { true }, launchWaiting: { false })
        for previous in [nil, URLError(.networkConnectionLost)] {
            XCTAssertThrowsError(try retries.requireAdmission(lastError: previous)) { error in
                XCTAssertEqual((error as? URLError)?.code, .cancelled)
            }
        }
    }

    func testManifestProbesAreSharedByAllFiles() {
        let retries = makeRetries()
        var probes = 0
        for _ in 0..<50 {
            for attempt in 1..<ManifestRetries.quickAttempts {
                XCTAssertTrue(retries.wait(afterAttempt: attempt, retryable: true, networkDrop: true))
            }
            // Each file probes, gets an answer, and fails again in a new drop.
            guard retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true) else { break }
            XCTAssertTrue(retries.beforeRequest())
            retries.succeeded()
            probes += 1
        }
        XCTAssertEqual(probes, ManifestRetries.maxProbes)
    }

    func testManifestClockJumpDuringAProbeWaitSendsNoMoreRequests() throws {
        try withOutageUpdater(files: 1) { updater, download in
            updater.onPause = { [weak updater] _ in
                if updater?.requests == ManifestRetries.quickAttempts { updater?.advance(20) }
            }
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts)
        }
    }

    func testManifestClockJumpKeepsQuickWaitsAndTheCleanGetFallback() {
        var now: TimeInterval = 0
        let retries = makeRetries(now: { now }, pause: { _ in now += 20 })
        XCTAssertTrue(retries.wait(afterAttempt: 1, retryable: true, networkDrop: true))
        XCTAssertFalse(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
        let fresh = makeRetries(now: { now }, pause: { _ in now += 20 })
        XCTAssertTrue(fresh.wait(afterAttempt: 2, retryable: true, networkDrop: true))
        XCTAssertTrue(fresh.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: false, cleanGetFallback: true))
    }

    func testManifestOnlyRequestsWithoutAnAnswerAreDrops() {
        let lost = NSError(domain: NSURLErrorDomain, code: NSURLErrorNetworkConnectionLost)
        XCTAssertTrue(ManifestRetries.isNetworkDrop(lost))
        XCTAssertTrue(ManifestRetries.isNetworkDrop(NSError(domain: NSURLErrorDomain, code: NSURLErrorNotConnectedToInternet)))
        XCTAssertFalse(ManifestRetries.isNetworkDrop(NSError(domain: "StatusCodeError", code: 503)))
        XCTAssertFalse(ManifestRetries.isNetworkDrop(NSError(domain: NSURLErrorDomain, code: NSURLErrorServerCertificateUntrusted)))
        // A resumed request that lost its connection is wrapped as a resume failure.
        let resumedDrop = NSError(
            domain: CapgoUpdater.manifestResumeErrorDomain, code: 2,
            userInfo: [NSUnderlyingErrorKey: CapgoUpdater.NetworkError.sessionTaskFailed(URLError(.networkConnectionLost))]
        )
        XCTAssertTrue(ManifestRetries.isNetworkDrop(resumedDrop))
        XCTAssertFalse(ManifestRetries.isNetworkDrop(NSError(domain: CapgoUpdater.manifestResumeErrorDomain, code: 1)))
    }

    func testManifestAnswerDuringAProbeWaitEndsItAndALaterLaunchKeepsTheFilesGoing() {
        var now: TimeInterval = 0
        var isLaunchWaiting = false
        var retries: ManifestRetries?
        retries = makeRetries(now: { now }, pause: { seconds in
            now += seconds
            // Another file's request gets an answer 200 ms into the probe wait; then a launch joins.
            if now >= 0.95 && now < 1 {
                retries?.succeeded()
                isLaunchWaiting = true
            }
        }, launchWaiting: { isLaunchWaiting })
        guard let retries else { return XCTFail("no retries") }
        for attempt in 1..<ManifestRetries.quickAttempts {
            XCTAssertTrue(retries.wait(afterAttempt: attempt, retryable: true, networkDrop: true))
        }
        XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
        XCTAssertLessThan(now, 1.1)
        XCTAssertTrue(retries.beforeRequest())
    }

    func testManifestHeldFileGivesUpAfterABoundedWaitOnceTheOutageIsLost() {
        var pauses = 0
        let retries = makeRetries(pause: { _ in pauses += 1 })
        XCTAssertTrue(retries.wait(afterAttempt: ManifestRetries.quickAttempts, retryable: true, networkDrop: true))
        // The probe gets a 503: the outage is lost.
        XCTAssertFalse(retries.wait(afterAttempt: ManifestRetries.quickAttempts + 1, retryable: true, networkDrop: false))
        pauses = 0
        let done = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            XCTAssertFalse(retries.beforeRequest())
            done.signal()
        }
        XCTAssertEqual(done.wait(timeout: .now() + 5), .success)
        XCTAssertEqual(pauses, 20)
    }

    func testManifestRejectedResumeDuringAnOutageGetsOneCleanGet() {
        var now: TimeInterval = 0
        let retries = makeRetries(now: { now }, pause: { now += $0 })
        let start = now
        XCTAssertTrue(retries.wait(
            afterAttempt: ManifestRetries.quickAttempts + 1, retryable: true, networkDrop: false, cleanGetFallback: true
        ))
        XCTAssertEqual(now - start, 0.75, accuracy: 0.0001)
    }

    func testManifestResumedDropRidesOutTheOutageInsteadOfACleanGet() throws {
        try withOutageUpdater(files: 1) { updater, download in
            // Every request fails like a resumed request that cannot connect: wrapped as a resume failure.
            updater.wrapDropsAsResumeFailures = true
            updater.status = { _, now in now < 5 ? nil : 200 }
            XCTAssertEqual(try download().getStatus(), BundleStatus.PENDING.storedValue)
        }
    }

    func testManifestShutdownInTheLastPauseSendsNoMoreRequests() throws {
        try withOutageUpdater(files: 1) { updater, download in
            var isShutDown = false
            updater.onPause = { [weak updater] seconds in
                // Only the last pause of a wait is shorter than a full step.
                guard let updater, updater.requests == ManifestRetries.quickAttempts, seconds < 0.05 else { return }
                isShutDown = true
                updater.shutdown()
            }
            updater.status = { _, _ in nil }
            XCTAssertThrowsError(try download())
            XCTAssertTrue(isShutDown)
            XCTAssertEqual(updater.requests, ManifestRetries.quickAttempts)
        }
    }

    private func request(_ path: String, method: String = "GET") -> URLRequest {
        var request = URLRequest(url: server.baseURL.appendingPathComponent(path))
        request.httpMethod = method
        request.timeoutInterval = 5
        return request
    }

    func testPerformRequestReturnsBodyStatusAndSendsUserAgent() throws {
        server.respond { _ in .init(status: 200, body: Data("{\"ok\":true}".utf8), headers: ["Content-Type": "application/json"]) }
        let updater = makeUpdater()
        updater.appId = "com.capgo.test"

        let result = updater.performRequest(request("latest"), label: "test")

        XCTAssertFalse(result.timedOut)
        XCTAssertNil(result.error)
        XCTAssertEqual(result.response?.statusCode, 200)
        XCTAssertEqual(result.data, Data("{\"ok\":true}".utf8))
        let userAgent = try XCTUnwrap(server.requests.first?.headers["user-agent"])
        XCTAssertTrue(userAgent.hasPrefix("CapacitorUpdater/"), userAgent)
        XCTAssertTrue(userAgent.contains("(com.capgo.test)"), userAgent)
    }

    func testPerformRequestKeepsErrorBodiesWithoutFailing() {
        server.respond { _ in .init(status: 400, body: Data("{\"error\":\"channel_not_found\"}".utf8)) }
        let result = makeUpdater().performRequest(request("channel"), label: "test")
        XCTAssertNil(result.error, "non-2xx responses are not transport errors")
        XCTAssertEqual(result.response?.statusCode, 400)
        XCTAssertEqual(result.data, Data("{\"error\":\"channel_not_found\"}".utf8))
    }

    func testPerformRequestTreatsEmptyBodyLikeAlamofireResponseData() {
        server.respond { request in
            .init(status: request.path.hasSuffix("no-content") ? 204 : 200, body: Data())
        }
        let updater = makeUpdater()

        let noContent = updater.performRequest(request("no-content"), label: "test")
        XCTAssertNil(noContent.error)
        XCTAssertNil(noContent.data)
        XCTAssertEqual(noContent.response?.statusCode, 204)

        let emptyOk = updater.performRequest(request("empty"), label: "test")
        XCTAssertNil(emptyOk.data)
        XCTAssertEqual(emptyOk.response?.statusCode, 200)
        XCTAssertEqual(emptyOk.error?.localizedDescription, "Response could not be serialized, input data was nil or zero length.")
    }

    func testPerformRequestWrapsTransportErrors() throws {
        // Exercise a real URLSession failure without racing a loopback connection against the request timeout.
        var components = try XCTUnwrap(URLComponents(url: server.baseURL, resolvingAgainstBaseURL: false))
        components.scheme = "capgo-unsupported"
        let url = try XCTUnwrap(components.url)
        var request = URLRequest(url: url)
        request.timeoutInterval = 5

        let result = makeUpdater().performRequest(request, label: "test")

        XCTAssertFalse(result.timedOut)
        XCTAssertNil(result.response)
        let wrapped = try XCTUnwrap(result.error as? CapgoUpdater.NetworkError)
        guard case let .sessionTaskFailed(underlying) = wrapped else {
            return XCTFail("Expected a wrapped URLSession error")
        }
        XCTAssertEqual((underlying as NSError).code, NSURLErrorUnsupportedURL)
        let description = try XCTUnwrap(result.error?.localizedDescription)
        XCTAssertTrue(description.hasPrefix("URLSessionTask failed with error: "), description)
    }

    func testPerformRequestClassifiesURLSessionTimeouts() {
        server.respond { _ in
            Thread.sleep(forTimeInterval: 2)
            return .init(status: 200, body: Data("late".utf8))
        }
        var slowRequest = request("slow")
        slowRequest.timeoutInterval = 0.2

        let result = makeUpdater().performRequest(slowRequest, label: "test")

        XCTAssertTrue(result.timedOut, "a wrapped NSURLErrorTimedOut must be reported as a timeout")
        XCTAssertNotNil(result.error, "a timed-out request must still carry its error")
    }

    func testPerformDownloadRequestMovesBodyToTemporaryFile() throws {
        let payload = Data((0..<200_000).map { UInt8($0 % 251) })
        server.respond { _ in .init(status: 200, body: payload) }

        let result = makeUpdater().performDownloadRequest(request("bundle.zip"), label: "test")
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }

        XCTAssertFalse(result.timedOut)
        XCTAssertNil(result.error)
        XCTAssertEqual(result.response?.statusCode, 200)
        let fileURL = try XCTUnwrap(result.fileURL)
        XCTAssertEqual(try Data(contentsOf: fileURL), payload)
    }

    /// Verifies that chunked download responses report intermediate byte progress samples.
    func testPerformDownloadRequestReportsProgressCallbacks() throws {
        let payload = Data((0..<250_000).map { UInt8($0 % 251) })
        server.respond { _ in .init(status: 200, body: payload, chunkSize: 50_000, chunkDelay: 0.01) }

        let lock = NSLock()
        var samples: [(Int64, Int64)] = []
        let result = makeUpdater().performDownloadRequest(request("bundle-progress.zip"), label: "test") { received, expected in
            lock.lock()
            samples.append((received, expected))
            lock.unlock()
        }
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }

        XCTAssertNil(result.error)
        XCTAssertTrue(
            samples.contains(where: { $0.0 > 0 && $0.0 < $0.1 }),
            "expected at least one intermediate sample with 0 < received < expected, got \(samples)"
        )
        if let lastSample = samples.last {
            XCTAssertEqual(lastSample.1, Int64(payload.count))
            XCTAssertGreaterThan(lastSample.0, 0)
            XCTAssertLessThanOrEqual(lastSample.0, lastSample.1)
        }
    }

    /// Verifies that HTTP error bodies are preserved on disk without reporting download progress.
    func testPerformDownloadRequestKeepsHttpErrorsAsResponses() throws {
        server.respond { _ in .init(status: 404, body: Data(repeating: 0x41, count: 64_000), chunkSize: 16_000, chunkDelay: 0.01) }

        let lock = NSLock()
        var samples: [(Int64, Int64)] = []
        var errorRequest = request("missing.zip")
        errorRequest.timeoutInterval = 30
        let updater = makeUpdater()
        updater.timeout = 30
        let result = updater.performDownloadRequest(errorRequest, label: "test") { received, expected in
            lock.lock()
            samples.append((received, expected))
            lock.unlock()
        }
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }

        XCTAssertNil(result.error)
        XCTAssertEqual(result.response?.statusCode, 404)
        XCTAssertNotNil(result.fileURL)
        XCTAssertTrue(samples.isEmpty, "non-2xx responses must not report download progress")
    }

    /// Verifies that `downloadVerified` emits rising intermediate percentages in `10..<70` before `70%` and `100%`.
    func testDownloadZipEmitsProgressEventsFromZeroThroughOneHundred() throws {
        if let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first {
            try FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        }
        var writer = TestZipWriter()
        writer.addFile("index.html", Data("<html>zip-progress</html>".utf8))
        writer.addFile("assets/bundle.bin", Data((0..<300_000).map { UInt8($0 % 251) }))
        let zipPayload = writer.build()
        let tempZip = FileManager.default.temporaryDirectory.appendingPathComponent("capgo-zip-\(UUID().uuidString).zip")
        try zipPayload.write(to: tempZip)
        defer { try? FileManager.default.removeItem(at: tempZip) }
        let expectedChecksum = CryptoCipher.calcChecksum(filePath: tempZip)
        server.respond { _ in .init(status: 200, body: zipPayload, chunkSize: 60_000, chunkDelay: 0.01) }

        let updater = makeUpdater()
        CryptoCipher.setLogger(Logger(withTag: "zip-progress-test", options: Logger.Options(level: .silent)))
        var percents: [Int] = []
        updater.notifyDownloadRaw = { _, percent, _, _ in
            percents.append(percent)
        }

        let done = expectation(description: "zip download complete")
        var downloadedBundle: BundleInfo?
        var downloadError: Error?
        let downloadURL = server.baseURL.appendingPathComponent("bundle-\(UUID().uuidString).zip")
        let version = UUID().uuidString
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                downloadedBundle = try updater.downloadVerified(
                    url: downloadURL,
                    version: version,
                    sessionKey: "",
                    expectedChecksum: expectedChecksum
                )
            } catch {
                downloadError = error
            }
            DispatchQueue.main.async {
                done.fulfill()
            }
        }
        let waitResult = XCTWaiter.wait(for: [done], timeout: 10)
        XCTAssertEqual(waitResult, .completed, "zip download did not finish before teardown")
        defer {
            if let installed = downloadedBundle {
                _ = updater.delete(id: installed.getId())
            }
            releaseUpdater(updater)
        }
        XCTAssertNil(downloadError)
        XCTAssertEqual(percents.first, 0)
        XCTAssertTrue(percents.contains(where: { (10..<70).contains($0) }), "expected transfer progress in 10..<70, got \(percents)")
        XCTAssertTrue(percents.contains(70), "expected 70% completion tick, got \(percents)")
        XCTAssertTrue(percents.contains(75), "expected 75% unzip start tick, got \(percents)")
        XCTAssertTrue(percents.contains(90), "expected 90% wrap-up tick, got \(percents)")
        XCTAssertEqual(percents.last, 100)
        XCTAssertEqual(percents, percents.sorted(), "progress percentages must be non-decreasing: \(percents)")
    }

    /// Verifies that `Range` requests offset progress only when the server responds with `206 Partial Content`.
    func testPerformDownloadRequestSendsRangeHeader() {
        let tail = Data(repeating: 0x42, count: 100_000)
        let expectedTotal = Int64(10 + tail.count)
        let flowLock = NSLock()
        var resumeBody = false
        server.respond { _ in
            var response = LoopbackHTTPServer.Response(status: 206, body: tail, chunkSize: 5_000, chunkDelay: 0.01)
            response.waitBeforeContinuingBodyTimeout = 8
            response.waitBeforeContinuingBody = {
                flowLock.lock()
                let go = resumeBody
                flowLock.unlock()
                return go
            }
            return response
        }
        var rangeRequest = request("partial.zip")
        rangeRequest.setValue("bytes=10-", forHTTPHeaderField: "Range")
        rangeRequest.timeoutInterval = 45

        let updater = makeUpdater()
        updater.timeout = 45
        let sampleLock = NSLock()
        var partialSamples: [(Int64, Int64)] = []
        let result = updater.performDownloadRequest(rangeRequest, label: "test") { received, expected in
            sampleLock.lock()
            partialSamples.append((received, expected))
            if received > 0 {
                flowLock.lock()
                resumeBody = true
                flowLock.unlock()
            }
            sampleLock.unlock()
        }
        if let fileURL = result.fileURL {
            try? FileManager.default.removeItem(at: fileURL)
        }
        releaseUpdater(updater)

        XCTAssertEqual(result.response?.statusCode, 206)
        XCTAssertEqual(server.requests.first?.headers["range"], "bytes=10-")
        XCTAssertFalse(partialSamples.isEmpty)
        XCTAssertTrue(partialSamples.contains(where: { $0.0 > 10 }), "expected resumed bytes beyond the 10 byte offset, got \(partialSamples)")
        for sample in partialSamples {
            XCTAssertLessThanOrEqual(sample.0, sample.1)
            XCTAssertEqual(sample.1, expectedTotal)
        }
        if let lastPartial = partialSamples.last {
            XCTAssertEqual(lastPartial.1, expectedTotal)
            XCTAssertGreaterThan(lastPartial.0, 10)
        }

        server.respond { _ in .init(status: 200, body: tail, chunkSize: 50_000, chunkDelay: 0.01) }
        var fullSamples: [(Int64, Int64)] = []
        let fullUpdater = makeUpdater()
        fullUpdater.timeout = 45
        rangeRequest.timeoutInterval = 45
        let fullResult = fullUpdater.performDownloadRequest(rangeRequest, label: "test") { received, expected in
            sampleLock.lock()
            fullSamples.append((received, expected))
            sampleLock.unlock()
        }
        if let fileURL = fullResult.fileURL {
            try? FileManager.default.removeItem(at: fileURL)
        }
        releaseUpdater(fullUpdater)
        XCTAssertFalse(fullSamples.isEmpty)
        if let lastFull = fullSamples.last {
            XCTAssertEqual(lastFull.1, Int64(tail.count))
        }
    }

    func testMakeJSONPostRequestMatchesJSONEncoding() throws {
        let updater = makeUpdater()
        let built = updater.makeJSONPostRequest(urlString: "https://example.com/stats") {
            try JSONSerialization.data(withJSONObject: ["action": "set"])
        }
        let request = try built.get()
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
        XCTAssertEqual(request.timeoutInterval, 5)
        let body = try XCTUnwrap(request.httpBody)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: body) as? [String: String], ["action": "set"])

        let invalid = updater.makeJSONPostRequest(urlString: "") { Data() }
        XCTAssertThrowsError(try invalid.get()) { error in
            XCTAssertEqual(error.localizedDescription, "URL is not valid: ")
        }
    }

    func testPreferHTTP3MarksOnlyHttpsDownloadsWhenEnabled() throws {
        let https = URLRequest(url: try XCTUnwrap(URL(string: "https://cdn.example.com/bundle.zip")))
        XCTAssertFalse(https.assumesHTTP3Capable)
        XCTAssertTrue(CapgoUpdater.preferHTTP3(https, enabled: true).assumesHTTP3Capable)
        // http3: false keeps the default negotiation (HTTP/2 unless Alt-Svc was already seen in this session).
        XCTAssertFalse(CapgoUpdater.preferHTTP3(https, enabled: false).assumesHTTP3Capable)

        // HTTP/3 needs TLS: plain http (local dev servers) is left untouched.
        let plain = URLRequest(url: try XCTUnwrap(URL(string: "http://127.0.0.1:3192/bundle.zip")))
        XCTAssertFalse(CapgoUpdater.preferHTTP3(plain, enabled: true).assumesHTTP3Capable)

        var ranged = https
        ranged.setValue("bytes=10-", forHTTPHeaderField: "Range")
        ranged.timeoutInterval = 42
        let marked = CapgoUpdater.preferHTTP3(ranged, enabled: true)
        XCTAssertEqual(marked.value(forHTTPHeaderField: "Range"), "bytes=10-")
        XCTAssertEqual(marked.timeoutInterval, 42)
    }

    func testPlainHttpDownloadsKeepTheSessionWithoutMetricsCollection() throws {
        XCTAssertTrue(CapgoUpdater.isHTTPS(URL(string: "HTTPS://cdn.example.com/a.zip")))
        XCTAssertFalse(CapgoUpdater.isHTTPS(URL(string: "http://127.0.0.1:3192/a.zip")))
        XCTAssertFalse(CapgoUpdater.isHTTPS(nil))
        // URLSession only collects metrics for tasks whose delegate implements didFinishCollecting. The session
        // delegate must not, so plain http downloads and API calls run exactly as before; only https download
        // tasks get the metrics task delegate.
        let selector = #selector(URLSessionTaskDelegate.urlSession(_:task:didFinishCollecting:))
        XCTAssertFalse(RedirectPolicyDelegate().responds(to: selector))
        XCTAssertTrue(DownloadMetricsDelegate().responds(to: selector))
    }

    func testUpdaterEnablesHTTP3ByDefault() {
        XCTAssertTrue(CapgoUpdater().http3Enabled)
    }

    func testNetworkProtocolUsesLastTransactionThatHitTheNetwork() {
        XCTAssertEqual(CapgoUpdater.networkProtocol(of: ["h2", "h3"]), "h3")
        // A redirect hop over h3 followed by a local-cache transaction with no protocol keeps "h3".
        XCTAssertEqual(CapgoUpdater.networkProtocol(of: ["h3", nil]), "h3")
        XCTAssertEqual(CapgoUpdater.networkProtocol(of: ["http/1.1", ""]), "http/1.1")
        XCTAssertNil(CapgoUpdater.networkProtocol(of: []))
        XCTAssertNil(CapgoUpdater.networkProtocol(of: [nil]))
    }

    func testPlainHttpDownloadStillWorksWithHTTP3Enabled() throws {
        server.respond { _ in .init(status: 200, body: Data("zip-bytes".utf8)) }
        let updater = makeUpdater()
        XCTAssertTrue(updater.http3Enabled)
        let result = updater.performDownloadRequest(request("h3-fallback.zip"), label: "test")
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }
        XCTAssertNil(result.error)
        XCTAssertEqual(result.response?.statusCode, 200)
        let fileURL = try XCTUnwrap(result.fileURL)
        XCTAssertEqual(try Data(contentsOf: fileURL), Data("zip-bytes".utf8))
    }

    func testPerformDownloadRequestInactivityTimeoutAllowsActiveSlowStream() throws {
        // A busy simulator can deschedule both loopback endpoints longer than 450 ms.
        // Advance only after URLSession has acknowledged each preceding chunk.
        let payload = Data((0..<200_000).map { UInt8($0 % 251) })
        let chunkSize = 50_000
        let progress = ProgressObservingCapgoUpdater()
        let clockLock = NSLock()
        var acknowledged = 0
        var checkedBeyondIdleLimit = false
        let waiter = Thread.current
        let canSendNextChunk = {
            let received = progress.partialDownloadBytes
            return clockLock.withLock {
                if acknowledged < 3 {
                    guard received >= Int64((acknowledged + 1) * chunkSize) else { return false }
                    acknowledged += 1
                }
                // Hold back the final bytes until the timeout loop checks the third interval.
                return acknowledged < 3 || checkedBeyondIdleLimit
            }
        }
        server.respond { _ in
            .init(
                status: 200, body: payload, chunkSize: chunkSize, chunkDelay: 0.2,
                waitBeforeContinuingBody: canSendNextChunk
            )
        }

        let updater = makeUpdater(progress)
        updater.downloadActivityClockOverride = {
            clockLock.withLock {
                if acknowledged == 3 && Thread.current === waiter { checkedBeyondIdleLimit = true }
                return Double(acknowledged) * 0.2
            }
        }
        updater.downloadInactivityTimeoutOverride = 0.45
        updater.downloadOverallTimeoutOverride = 10
        defer { releaseUpdater(updater) }

        var slowRequest = request("slow-stream.zip")
        slowRequest.timeoutInterval = 10
        let result = updater.performDownloadRequest(slowRequest, label: "slow-stream")
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }

        XCTAssertTrue(clockLock.withLock { checkedBeyondIdleLimit }, "the waiter must check at 0.6s, beyond the 0.45s idle limit")
        XCTAssertFalse(result.timedOut, "actively streaming download must not be killed by wall-clock timeout")
        XCTAssertNil(result.error)
        let fileURL = try XCTUnwrap(result.fileURL)
        XCTAssertEqual(try Data(contentsOf: fileURL), payload)
    }

    func testPerformDownloadRequestInactivityTimeoutCancelsStalledTransferWithoutTempLeak() throws {
        let payload = Data(repeating: 0x55, count: 128_000)
        server.respond { _ in
            var response = LoopbackHTTPServer.Response(status: 200, body: payload, chunkSize: 16_000, chunkDelay: 0.01)
            response.waitBeforeContinuingBodyTimeout = 4
            response.waitBeforeContinuingBody = { false }
            return response
        }

        let updater = makeUpdater()
        updater.downloadInactivityTimeoutOverride = 0.35
        updater.downloadOverallTimeoutOverride = 10
        defer { releaseUpdater(updater) }

        var stalledRequest = request("stalled.zip")
        stalledRequest.timeoutInterval = 10
        let startedAt = ProcessInfo.processInfo.systemUptime
        let result = updater.performDownloadRequest(stalledRequest, label: "stalled")
        let elapsed = ProcessInfo.processInfo.systemUptime - startedAt

        XCTAssertTrue(result.timedOut)
        XCTAssertNil(result.fileURL, "timed-out download must not leave a temp file behind")
        XCTAssertLessThan(
            elapsed,
            3.0,
            "stalled download must be cancelled by the 0.35s inactivity timeout before the first body wait or 10s overall timeout"
        )
    }

    func testGetLatestPreservesHTTPErrorBeforeManifestVerification() {
        server.respond { _ in
            let body = #"{"error":"unavailable","message":"Try later","kind":"failed","manifest_checksum":"invalid","manifest":[{}]}"#
            return .init(status: 503, body: Data(body.utf8))
        }
        let updater = makeUpdater()
        defer { releaseUpdater(updater) }
        let latest = updater.getLatest(url: server.baseURL.appendingPathComponent("latest"), channel: nil)
        XCTAssertEqual(latest.statusCode, 503)
        XCTAssertEqual(latest.error, "unavailable")
        XCTAssertEqual(latest.message, "Try later")
        XCTAssertEqual(latest.kind, "failed")
    }

    func testGetLatestWrongChecksumTypePreservesOnlyHTTPFailures() {
        for status in [503, 200] {
            server.respond { _ in
                let body = #"{"error":"unavailable","message":"Try later","manifest_checksum":false}"#
                return .init(status: status, body: Data(body.utf8))
            }
            let updater = makeUpdater()
            defer { releaseUpdater(updater) }
            let latest = updater.getLatest(url: server.baseURL.appendingPathComponent("latest"), channel: nil)
            XCTAssertEqual(latest.statusCode, status)
            XCTAssertEqual(latest.error, status == 503 ? "unavailable" : "decode_error")
            XCTAssertEqual(latest.message, status == 503 ? "Try later" : "Error getting Latest")
            XCTAssertEqual(latest.kind, "failed")
        }
    }

    func testGetLatestHandles429RateLimitWithEmptyBody() {
        defer { CapgoUpdater.resetRateLimitStateForTesting() }
        CapgoUpdater.resetRateLimitStateForTesting()
        server.respond { _ in
            .init(status: 429, body: Data(), headers: ["Retry-After": "60"])
        }

        let updater = makeUpdater()
        defer { releaseUpdater(updater) }
        let latest = updater.getLatest(url: server.baseURL.appendingPathComponent("latest"), channel: nil)

        XCTAssertEqual(latest.statusCode, 429)
        XCTAssertEqual(latest.error, "too_many_requests", "empty-body 429 must be classified as rate limit, not response_error")
    }

    func testManifestFallsBackToCleanGetWhenResumeDataAttemptFails() throws {
        final class ResumeFallbackUpdater: CapgoUpdater {
            var calls: [Bool] = []
            var payload = Data()
            var targetURL: URL!

            override func performDownloadRequest(
                _ _: URLRequest,
                label _: String,
                resumeData: Data? = nil,
                onProgress _: ((Int64, Int64) -> Void)? = nil
            ) -> DownloadRequestResult {
                calls.append(resumeData != nil)
                switch calls.count {
                case 1:
                    // Attempt 1: interrupted transfer producing resumeData.
                    return DownloadRequestResult(
                        fileURL: nil,
                        response: nil,
                        error: NetworkError.sessionTaskFailed(URLError(.networkConnectionLost)),
                        timedOut: false,
                        resumeData: Data("stale-resume-data".utf8)
                    )
                case 2:
                    // Attempt 2: resumed transfer fails with 416 Range Not Satisfiable (or NSURLErrorFileDoesNotExist).
                    let resp = HTTPURLResponse(url: targetURL, statusCode: 416, httpVersion: "HTTP/1.1", headerFields: nil)
                    return DownloadRequestResult(fileURL: nil, response: resp, error: nil, timedOut: false, resumeData: nil)
                default:
                    // Attempt 3: clean GET succeeds.
                    let fileURL = FileManager.default.temporaryDirectory.appendingPathComponent("clean-get-\(UUID().uuidString)")
                    try? payload.write(to: fileURL)
                    let resp = HTTPURLResponse(url: targetURL, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)
                    return DownloadRequestResult(fileURL: fileURL, response: resp, error: nil, timedOut: false, resumeData: nil)
                }
            }

            deinit {
                // SwiftLint required_deinit; no owned resources to release.
            }
        }

        let body = Data("<html>clean-get-recovery-\(UUID().uuidString)</html>".utf8)
        let hashFile = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: hashFile)
        defer { try? FileManager.default.removeItem(at: hashFile) }
        let hash = CryptoCipher.calcChecksum(filePath: hashFile)

        let updater = ResumeFallbackUpdater()
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "resume-fallback-test", options: Logger.Options(level: .silent)))
        let url = server.baseURL.appendingPathComponent("resume-fallback.html")
        updater.payload = body
        updater.targetURL = url

        let installed = try updater.downloadManifest(
            manifest: [ManifestEntry(file_name: "index.html", file_hash: hash, download_url: url.absoluteString)],
            version: UUID().uuidString,
            sessionKey: ""
        )
        defer { _ = updater.delete(id: installed.getId()) }

        XCTAssertEqual(updater.calls, [false, true, false], "attempt 3 must retry with clean GET (resumeData == nil)")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    private final class ScriptedResumeFallbackUpdater: CapgoUpdater {
        var calls: [Bool] = []
        var payload = Data()
        var targetURL: URL
        var outcomes: [Int: DownloadRequestResult] = [:]

        init(targetURL: URL) {
            self.targetURL = targetURL
            super.init()
        }

        override func performDownloadRequest(
            _ _: URLRequest,
            label _: String,
            resumeData: Data? = nil,
            onProgress _: ((Int64, Int64) -> Void)? = nil
        ) -> DownloadRequestResult {
            calls.append(resumeData != nil)
            if let scripted = outcomes[calls.count] {
                return scripted
            }
            let fileURL = FileManager.default.temporaryDirectory.appendingPathComponent("clean-get-\(UUID().uuidString)")
            try? payload.write(to: fileURL)
            let resp = HTTPURLResponse(url: targetURL, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)
            return DownloadRequestResult(fileURL: fileURL, response: resp, error: nil, timedOut: false, resumeData: nil)
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    func testFreshManifestIsolatesVerifiedBytesFromDownloadWriter() throws {
        let body = Data(UUID().uuidString.utf8)
        let manager = FileManager.default
        let source = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: source)
        defer { try? manager.removeItem(at: source) }
        let writer = try FileHandle(forWritingTo: source)
        defer { try? writer.close() }
        let hash = CryptoCipher.calcChecksum(filePath: source)
        let cache = manager.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("capgo_downloads/\(hash)_index.html")
        defer { try? manager.removeItem(at: cache) }
        let url = server.baseURL.appendingPathComponent("index.html")
        let updater = ScriptedResumeFallbackUpdater(targetURL: url)
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)
        updater.outcomes[1] = CapgoUpdater.DownloadRequestResult(
            fileURL: source, response: response, error: nil, timedOut: false, resumeData: nil
        )
        let installed = try updater.downloadManifest(
            manifest: [ManifestEntry(file_name: "index.html", file_hash: hash, download_url: url.absoluteString)],
            version: UUID().uuidString, sessionKey: ""
        )
        defer { _ = updater.delete(id: installed.getId()) }
        XCTAssertFalse(manager.fileExists(atPath: source.path))
        try writer.write(contentsOf: Data("changed".utf8))
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
        XCTAssertEqual(try Data(contentsOf: cache), body)
    }

    func testFreshManifestRejectsWrongChecksumBeforeCaching() throws {
        let url = server.baseURL.appendingPathComponent("index.html")
        let updater = ScriptedResumeFallbackUpdater(targetURL: url)
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        updater.payload = Data("wrong bytes".utf8)
        let hash = CryptoCipher.RunningChecksum()
        hash.update(Data(UUID().uuidString.utf8))
        let expected = hash.hex()
        let cache = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("capgo_downloads/\(expected)_index.html")
        defer { try? FileManager.default.removeItem(at: cache) }
        XCTAssertThrowsError(try updater.downloadManifest(
            manifest: [ManifestEntry(file_name: "index.html", file_hash: expected, download_url: url.absoluteString)],
            version: UUID().uuidString, sessionKey: ""
        ))
        XCTAssertEqual(updater.calls, [false])
        XCTAssertFalse(FileManager.default.fileExists(atPath: cache.path))
    }

    func testManifestFallsBackToCleanGetWhenAttempt3ResumeIsRejectedWith416() throws {
        let body = Data("<html>attempt3-clean-get-recovery-\(UUID().uuidString)</html>".utf8)
        let hashFile = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: hashFile)
        defer { try? FileManager.default.removeItem(at: hashFile) }
        let hash = CryptoCipher.calcChecksum(filePath: hashFile)

        let url = server.baseURL.appendingPathComponent("resume-a3-fallback.html")
        let updater = ScriptedResumeFallbackUpdater(targetURL: url)
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "resume-a3-fallback-test", options: Logger.Options(level: .silent)))
        updater.payload = body
        let lostError = CapgoUpdater.NetworkError.sessionTaskFailed(URLError(.networkConnectionLost))
        let rejected416 = HTTPURLResponse(url: url, statusCode: 416, httpVersion: "HTTP/1.1", headerFields: nil)
        updater.outcomes = [
            1: CapgoUpdater.DownloadRequestResult(fileURL: nil, response: nil, error: lostError, timedOut: false, resumeData: nil),
            2: CapgoUpdater.DownloadRequestResult(fileURL: nil, response: nil, error: lostError, timedOut: false, resumeData: Data("stale-a2".utf8)),
            3: CapgoUpdater.DownloadRequestResult(fileURL: nil, response: rejected416, error: nil, timedOut: false, resumeData: nil)
        ]

        let installed = try updater.downloadManifest(
            manifest: [ManifestEntry(file_name: "index.html", file_hash: hash, download_url: url.absoluteString)],
            version: UUID().uuidString,
            sessionKey: ""
        )
        defer { _ = updater.delete(id: installed.getId()) }

        XCTAssertEqual(
            updater.calls,
            [false, false, true, false],
            "attempt 3 resume rejection (416) must leave room for one bounded clean GET"
        )
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    func testManifestCancelsSiblingDownloadsWhenOneFileFails() throws {
        let updater = ProgressObservingCapgoUpdater()
        _ = makeUpdater(updater)
        updater.timeout = 12
        updater.statsUrl = server.baseURL.appendingPathComponent("stats").absoluteString
        let statsFile = try XCTUnwrap(updater.pendingStatsDirectoryOverride).appendingPathComponent("capgo_pending_stats.json")
        defer { releaseUpdater(updater) }
        CryptoCipher.setLogger(Logger(withTag: "sibling-cancel-test", options: Logger.Options(level: .silent)))

        // Use a first chunk large enough (>= 96 KB) to flush past URLSessionDownloadTask's internal buffer
        // so didWriteData reliably reports partialDownloadBytes > 0 before the body gate stalls.
        let bigBody = Data(repeating: 0x33, count: 256_000)
        server.respond { req in
            if req.path.hasSuffix("stats") {
                return .init(status: 200, body: Data("ok".utf8))
            }
            if req.path.hasSuffix("missing.js") {
                // Wait nonblockingly until the sibling download has confirmed active data transfer before returning 404.
                var notFound = LoopbackHTTPServer.Response(status: 404, body: Data("not found".utf8))
                notFound.waitBeforeResponseTimeout = 6
                notFound.waitBeforeResponse = { updater.partialDownloadBytes > 0 }
                return notFound
            }
            var stalled = LoopbackHTTPServer.Response(status: 200, body: bigBody, chunkSize: 96_000, chunkDelay: 0.01)
            stalled.waitBeforeContinuingBodyTimeout = 12
            stalled.waitBeforeContinuingBody = { false }
            return stalled
        }

        let version = UUID().uuidString
        defer {
            for bundle in updater.list(raw: true) where bundle.getVersionName() == version {
                _ = updater.delete(id: bundle.getId())
            }
        }
        let started = ProcessInfo.processInfo.systemUptime
        let manifest = [
            ManifestEntry(
                file_name: "missing.js",
                file_hash: String(repeating: "a", count: 64),
                download_url: server.baseURL.appendingPathComponent("missing.js").absoluteString
            ),
            ManifestEntry(
                file_name: "stalled.js",
                file_hash: String(repeating: "b", count: 64),
                download_url: server.baseURL.appendingPathComponent("stalled.js").absoluteString
            )
        ]

        XCTAssertThrowsError(try updater.downloadManifest(manifest: manifest, version: version, sessionKey: ""))
        let elapsed = ProcessInfo.processInfo.systemUptime - started
        XCTAssertGreaterThan(
            updater.partialDownloadBytes,
            0,
            "sibling download must have actively started receiving data before the 404 triggered cancellation"
        )
        XCTAssertLessThan(elapsed, 6.0, "sibling download must be cancelled promptly instead of waiting for full 12s timeout")

        updater.persistPendingStats()
        let persistedEvents = try JSONDecoder().decode([StatsEvent].self, from: Data(contentsOf: statsFile))
        let failureEvent = try XCTUnwrap(persistedEvents.first(where: { $0.action == "download_manifest_file_fail" }))
        XCTAssertEqual(failureEvent.metadata?["files_failed"], "1", "cancelled sibling download must not increment files_failed")
    }

    private func readPersistedStatsActions(from fileURL: URL) throws -> [String?] {
        let data = try Data(contentsOf: fileURL)
        return try JSONDecoder().decode([StatsEvent].self, from: data).map(\.action)
    }

    private func waitForPersistedStatsActions(
        _ expected: [String?],
        from fileURL: URL,
        timeout: TimeInterval
    ) -> [String?] {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let actions = try? readPersistedStatsActions(from: fileURL), actions == expected {
                return actions
            }
            RunLoop.current.run(until: Date().addingTimeInterval(0.025))
        }
        return (try? readPersistedStatsActions(from: fileURL)) ?? []
    }

    func testStatsQueueTimeoutBoundsWaitAndRequeuesWithoutBlockingMainThread() throws {
        let stateLock = NSLock()
        var requestCount = 0
        var secondPostActions: [String?] = []
        var allowSecondPostResponse = false
        let firstPostReceived = expectation(description: "first stats POST received")
        let secondPostReceived = expectation(description: "second stats POST received after requeue")
        let delivered = expectation(description: "requeued stats event delivered")

        server.respond { req in
            stateLock.lock()
            requestCount += 1
            let attempt = requestCount
            stateLock.unlock()

            if attempt == 1 {
                firstPostReceived.fulfill()
                var stalled = LoopbackHTTPServer.Response(status: 200, body: Data("ok".utf8))
                stalled.waitBeforeResponseTimeout = 8.0
                stalled.waitBeforeResponse = { false }
                return stalled
            }
            if let events = try? JSONDecoder().decode([StatsEvent].self, from: req.body) {
                stateLock.lock()
                secondPostActions = events.map(\.action)
                stateLock.unlock()
            }
            if attempt == 2 {
                secondPostReceived.fulfill()
            }
            var response = LoopbackHTTPServer.Response(status: 200, body: Data("ok".utf8))
            response.waitBeforeResponseTimeout = 8.0
            response.waitBeforeResponse = {
                stateLock.lock()
                defer { stateLock.unlock() }
                return allowSecondPostResponse
            }
            return response
        }

        let updater = makeUpdater()
        updater.statsUrl = server.baseURL.appendingPathComponent("stats").absoluteString
        updater.statsRequestWaitTimeoutOverride = 0.8
        let statsFile = try XCTUnwrap(updater.pendingStatsDirectoryOverride).appendingPathComponent("capgo_pending_stats.json")

        let started = ProcessInfo.processInfo.systemUptime
        updater.sendStats(action: "timeout_requeue_test", versionName: "1.0.0", oldVersionName: "", metadata: [:]) {
            delivered.fulfill()
        }
        updater.flushStatsQueue()
        wait(for: [firstPostReceived], timeout: 4.0)

        let persisted = waitForPersistedStatsActions(["timeout_requeue_test"], from: statsFile, timeout: 4.0)
        XCTAssertEqual(persisted, ["timeout_requeue_test"])

        stateLock.lock()
        allowSecondPostResponse = true
        stateLock.unlock()

        let retryTimer = DispatchSource.makeTimerSource(queue: .global())
        retryTimer.schedule(deadline: .now(), repeating: .milliseconds(50))
        retryTimer.setEventHandler { updater.flushStatsQueue() }
        retryTimer.resume()
        defer { retryTimer.cancel() }

        wait(for: [secondPostReceived, delivered], timeout: 5.0)
        retryTimer.cancel()
        XCTAssertLessThan(ProcessInfo.processInfo.systemUptime - started, 6.0)
        stateLock.lock()
        let retriedActions = secondPostActions
        stateLock.unlock()
        XCTAssertEqual(retriedActions, ["timeout_requeue_test"], "second POST must receive the requeued event while updater is running")

        releaseUpdater(updater)
        XCTAssertTrue(try readPersistedStatsActions(from: statsFile).isEmpty)
    }

    func testStaleUpdaterTempFileClassificationAndZipFailureCleanup() throws {
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("package_abc123.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("update_abc123.dat"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("partial_owner_hash_tok.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("capgo-aes-1234.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("capgo-br-1234.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("capgo-cache-1234.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("capgo-link-1234.tmp"))
        XCTAssertTrue(CapgoUpdater.isStaleUpdaterTempFileName("work_1234_index.html"))
        XCTAssertFalse(CapgoUpdater.isStaleUpdaterTempFileName("\(String(repeating: "a", count: 64))_index.html"))
        XCTAssertTrue(CapgoUpdater.isLegacyDocumentsUpdaterTempFileName("package_abc123.tmp"))
        XCTAssertTrue(CapgoUpdater.isLegacyDocumentsUpdaterTempFileName("update_abc123.dat"))
        XCTAssertFalse(CapgoUpdater.isLegacyDocumentsUpdaterTempFileName("work_projects"))

        server.respond { _ in .init(status: 404, body: Data("missing".utf8)) }
        let updater = makeUpdater()
        defer { releaseUpdater(updater) }
        let cacheFolder = try XCTUnwrap(FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first)
            .appendingPathComponent("capgo_downloads")
        try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
        let beforeFiles = Set(try FileManager.default.contentsOfDirectory(atPath: cacheFolder.path))

        XCTAssertThrowsError(
            try updater.downloadVerified(
                url: server.baseURL.appendingPathComponent("404.zip"),
                version: UUID().uuidString,
                sessionKey: "",
                expectedChecksum: String(repeating: "a", count: 64)
            )
        ) { error in
            let nsError = error as NSError
            XCTAssertEqual(nsError.domain, "DownloadError", "expected DownloadError domain, got \(nsError)")
            XCTAssertEqual(nsError.code, 404, "expected HTTP 404 failure, got \(nsError)")
        }
        XCTAssertEqual(server.requests.count, 1, "downloadVerified must reach the 404 HTTP endpoint")

        let afterFiles = Set(try FileManager.default.contentsOfDirectory(atPath: cacheFolder.path))
        let leaked = afterFiles.subtracting(beforeFiles).filter {
            ($0.hasPrefix("package_") && $0.hasSuffix(".tmp")) || ($0.hasPrefix("update_") && $0.hasSuffix(".dat"))
        }
        XCTAssertTrue(leaked.isEmpty, "failed downloadZip must clean up package_*.tmp and update_*.dat, leaked: \(leaked)")
    }
}

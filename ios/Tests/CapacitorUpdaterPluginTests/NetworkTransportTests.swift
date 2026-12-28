import Foundation
import XCTest
@testable import CapacitorUpdaterPlugin

/// Minimal loopback HTTP/1.1 server so the real URLSession transport can be exercised without the network.
///
/// It listens on a BSD socket that is bound and listening before `init` returns, so its port is known and the
/// kernel completes connections into the backlog even while this process is starved of CPU. An NWListener only
/// reports `.ready` asynchronously, and on loaded CI runners it was not ready within 5s, so a test could send its
/// request to port 0. `stop()` closes the socket synchronously, so later connections are refused at once.
private final class LoopbackHTTPServer {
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
        /// When set, waits nonblockingly until this returns true before sending each body chunk after the first.
        var waitBeforeContinuingBody: (() -> Bool)?
        var waitBeforeContinuingBodyTimeout: TimeInterval = 2
        var waitForReadEOF = false
        var onChunkWritten: ((_ end: Int, _ sawEOF: Bool) -> Void)?
        var onDrop: (() -> Void)?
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
    private let acceptQueue = DispatchQueue(label: "capgo.loopback-http.accept", qos: .userInitiated)
    private let acceptSource: DispatchSourceRead
    private let lock = NSLock()
    private var handler: (RecordedRequest) -> Response = { _ in Response(status: 200, body: Data()) }
    private var recorded: [RecordedRequest] = []
    private var connections: [Int32: LoopbackConnection] = [:]
    private let connectionGroup = DispatchGroup()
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
        // The final reference may be released on the accept queue itself.
        acceptSource.cancel()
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
        XCTAssertEqual(listenerClosed.wait(timeout: .now() + 5), .success, "Loopback listener did not close")

        drain(timeout: 0.25)
        // Keep the descriptor registry locked across shutdown so a concurrent cancel
        // handler cannot close and recycle a descriptor before we interrupt its I/O.
        lock.lock()
        for (fd, connection) in connections {
            _ = Darwin.shutdown(fd, SHUT_RDWR)
            connection.cancel()
        }
        lock.unlock()
        XCTAssertEqual(connectionGroup.wait(timeout: .now() + 2), .success, "Loopback clients did not close")
    }

    /// Waits until accepted connections finish or `timeout` elapses (stray URLSession tasks after invalidate).
    func drain(timeout: TimeInterval = 2) {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            lock.lock()
            let active = connections.count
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
            guard !stopped else {
                lock.unlock()
                close(connectionFD)
                return
            }
            let connection = LoopbackConnection(socketFD: connectionFD, server: self)
            connections[connectionFD] = connection
            connectionGroup.enter()
            connection.start()
            lock.unlock()
        }
    }

    fileprivate func closeConnection(_ fd: Int32) {
        lock.lock()
        connections.removeValue(forKey: fd)
        close(fd)
        lock.unlock()
        connectionGroup.leave()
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
    private let queue = DispatchQueue(label: "capgo.loopback-http.connection", qos: .userInitiated)
    private var readSource: DispatchSourceRead?
    private var buffer = Data()
    private var answered = false
    private var readSuspended = false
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
        guard !closed, !readSuspended else { return }
        var chunk = [UInt8](repeating: 0, count: 65536)
        let count = read(socketFD, &chunk, chunk.count)
        if count == 0 && answered {
            // A client that sent FIN may still be reading our delayed response.
            // Suspend the source so persistent EOF cannot spin the connection queue.
            readSuspended = true
            readSource?.suspend()
            return
        }
        if count <= 0 {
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
        if response.dropConnection {
            response.onDrop?()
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
        guard write(body.subdata(in: offset..<end)) else {
            finish()
            return
        }
        response.onChunkWritten?(end, readSuspended)
        guard end < body.count else {
            finish()
            return
        }
        queue.asyncAfter(deadline: .now() + response.chunkDelay) { [self] in
            let wait = response.waitBeforeContinuingBody
            if response.waitForReadEOF || wait != nil {
                let deadline = Date().addingTimeInterval(response.waitBeforeContinuingBodyTimeout)
                waitThenContinue(condition: { [self] in
                    (!response.waitForReadEOF || readSuspended) && (wait?() ?? true)
                }, deadline: deadline) { [self] in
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

    func cancel() {
        queue.async { self.finish() }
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
            server.closeConnection(socketFD)
            return
        }
        readSource = nil
        source.setCancelHandler {
            server.closeConnection(socketFD)
        }
        source.cancel()
        if readSuspended {
            source.resume() // Balance suspend so the cancellation handler can close the socket.
        }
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
        private let traceLock = NSLock()
        private var trace: [String] = []
        private var activeBundleID: String?

        var manifestTrace: [String] {
            traceLock.lock()
            defer { traceLock.unlock() }
            return trace
        }

        func recordManifestGET() {
            traceLock.lock()
            defer { traceLock.unlock() }
            trace.append("GET " + (activeBundleID ?? "missing"))
        }

        override func sendStats(action: String, versionName _: String?, oldVersionName _: String?, metadata: [String: String]) {
            if action == "download_manifest_file_fail" { summaries.append(metadata) }
            traceLock.lock()
            defer { traceLock.unlock() }
            let id = metadata["attempt_id"] ?? "missing"
            if action == "download_manifest_start" {
                activeBundleID = id
                trace.append("start " + id)
            } else if action == "download_manifest_complete" {
                trace.append("complete " + id)
                activeBundleID = nil
            }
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
        private var count = 0
        private let successAttempt: Int

        init(successAttempt: Int) {
            self.successAttempt = successAttempt
        }

        enum Phase {
            case transientFailure
            case success
            case rejectPostSuccess
        }

        func next() -> Phase {
            lock.lock()
            defer { lock.unlock() }
            count += 1
            if count > successAttempt {
                return .rejectPostSuccess
            }
            return count == successAttempt ? .success : .transientFailure
        }

        var attempts: Int {
            lock.lock()
            defer { lock.unlock() }
            return count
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
        XCTAssertGreaterThan(try XCTUnwrap(server.baseURL.port), 0)
        activeUpdaters = []
        pendingStatsDirs = []
    }

    override func tearDownWithError() throws {
        finishAllUpdaters()
        for dir in pendingStatsDirs {
            try? FileManager.default.removeItem(at: dir)
        }
        pendingStatsDirs = []
        server?.stop()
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

    func testLoopbackResponseSurvivesClientWriteShutdown() throws {
        let body = Data("abcdefgh".utf8)
        let chunks = expectation(description: "four successful writes with the tail after EOF")
        chunks.expectedFulfillmentCount = 4
        server.respond { _ in
            .init(status: 200, body: body, chunkSize: 2, waitForReadEOF: true, onChunkWritten: { end, sawEOF in
                if end == body.count { XCTAssertTrue(sawEOF, "Last chunk preceded client EOF") }
                chunks.fulfill()
            })
        }
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return XCTFail("Cannot create loopback client") }
        defer { close(fd) }
        var timeout = timeval(tv_sec: 5, tv_usec: 0)
        guard setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size)) == 0 else {
            return XCTFail("Cannot bound client reads")
        }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        address.sin_port = UInt16(try XCTUnwrap(server.baseURL.port)).bigEndian
        let result = withUnsafePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard result == 0 else { return XCTFail("Cannot connect to loopback server") }
        let request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n"
        let sent = request.withCString { Darwin.write(fd, $0, request.utf8.count) }
        guard sent == request.utf8.count, Darwin.shutdown(fd, SHUT_WR) == 0 else {
            return XCTFail("Cannot send request and close write side")
        }
        var response = Data()
        var buffer = [UInt8](repeating: 0, count: 512)
        while true {
            let count = Darwin.read(fd, &buffer, buffer.count)
            guard count >= 0 else { return XCTFail("Response read failed or timed out") }
            if count == 0 { break }
            response.append(contentsOf: buffer.prefix(count))
        }
        wait(for: [chunks], timeout: 1)
        let separator = try XCTUnwrap(response.range(of: Data("\r\n\r\n".utf8)))
        XCTAssertEqual(Data(response[separator.upperBound...]), body)
    }

    func testManifestRecoversFromTransientStatusWithoutRestartingBundle() throws {
        let body = Data("<html>recovered \(UUID().uuidString)</html>".utf8)
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let hash = CryptoCipher.calcChecksum(filePath: file)
        let updater = CountingDownloadUpdater()
        _ = makeUpdater(updater)
        defer { releaseUpdater(updater) }
        let attemptGuard = NoGetAfterSuccessGuard(successAttempt: 2)
        server.respond { request in
            XCTAssertEqual(request.method, "GET")
            updater.recordManifestGET()
            switch attemptGuard.next() {
            case .rejectPostSuccess:
                return .init(status: 500, body: Data())
            case .transientFailure:
                return .init(status: 503, body: Data())
            case .success:
                return .init(status: 200, body: body)
            }
        }
        CryptoCipher.setLogger(Logger(withTag: "manifest-retry-test", options: Logger.Options(level: .silent)))
        let installed = try updater.downloadManifest(manifest: [ManifestEntry(
            file_name: "index.html", file_hash: hash,
            download_url: server.baseURL.appendingPathComponent(UUID().uuidString).absoluteString
        )], version: UUID().uuidString, sessionKey: "")
        defer { _ = updater.delete(id: installed.getId()) }
        server.drain(timeout: 0.25)
        let id = installed.getId()
        XCTAssertEqual(updater.manifestTrace, ["start " + id, "GET " + id, "GET " + id, "complete " + id])
        XCTAssertEqual(attemptGuard.attempts, 2, "Expected exactly 1 transient failure, one success and no additional GETs")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

    func testManifestRetriesDroppedConnections() throws {
        let body = Data("<html>reconnected \(UUID().uuidString)</html>".utf8)
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try body.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let hash = CryptoCipher.calcChecksum(filePath: file)
        let attemptGuard = NoGetAfterSuccessGuard(successAttempt: 3)
        // Two drops: URLSession may replay a GET once by itself, so success needs the plugin retry.
        server.respond { _ in
            switch attemptGuard.next() {
            case .rejectPostSuccess:
                return .init(status: 500, body: Data())
            case .transientFailure:
                return .init(status: 200, body: body, dropConnection: true)
            case .success:
                return .init(status: 200, body: body)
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
        server.drain(timeout: 0.25)
        XCTAssertEqual(attemptGuard.attempts, 3, "Expected exactly 2 transient failures, one success and no additional GETs")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
        XCTAssertEqual(try Data(contentsOf: target), body)
    }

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
            file_name: "index.html", file_hash: hash,
            download_url: server.baseURL.appendingPathComponent(UUID().uuidString).absoluteString
        )], version: UUID().uuidString, sessionKey: "")
        defer { _ = updater.delete(id: installed.getId()) }
        lock.lock()
        let attemptCount = attempts
        let range = resumedFrom
        let didReceiveChunkBeforeDrop = receivedChunkBeforeDrop
        lock.unlock()
        XCTAssertTrue(didReceiveChunkBeforeDrop, "fixture disconnected before the client received a partial download")
        XCTAssertEqual(attemptCount, 2)
        // The retry continued the interrupted transfer rather than fetching from byte 0.
        let start = Int(range?.dropFirst("bytes=".count).split(separator: "-").first ?? "") ?? 0
        XCTAssertGreaterThan(start, 0, "retry did not resume: \(range ?? "no Range header")")
        let target = try updater.getBundleDirectory(id: installed.getId()).appendingPathComponent("index.html")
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
        updater.initialConnectionLosses = 3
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
            let responseLock = NSLock()
            let downloadURL = server.baseURL.appendingPathComponent(UUID().uuidString)
            var responseCount = 0
            var droppedRequests: [Int] = []
            server.respond { request in
                guard request.method == "GET", request.path == downloadURL.path else {
                    return .init(status: 400, body: Data())
                }
                responseLock.lock()
                responseCount += 1
                let number = responseCount
                responseLock.unlock()
                return .init(status: status, body: Data("incorrect".utf8), dropConnection: dropFirstConnection && number == 1, onDrop: {
                    responseLock.lock()
                    droppedRequests.append(number)
                    responseLock.unlock()
                })
            }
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
            if dropFirstConnection {
                responseLock.lock()
                let drops = droppedRequests
                let requests = responseCount
                responseLock.unlock()
                XCTAssertEqual(drops, [1], "Only the first GET should be dropped for HTTP \(status)")
                XCTAssertGreaterThanOrEqual(requests, 2, "Expected a later GET for the terminal response")
            }
            // Internal URLSession replays do not consume plugin attempts; surfaced transport
            // errors do. A permanent response must never earn another attempt of its own.
            XCTAssertEqual(updater.injectedConnectionLosses, initialConnectionLosses)
            if initialConnectionLosses > 0 {
                XCTAssertEqual(updater.failedTransportAttempts, initialConnectionLosses)
            }
            let expectedAttempts = status == 503 ? 3 : 1 + updater.failedTransportAttempts
            XCTAssertEqual(updater.downloadAttempts, expectedAttempts, "HTTP status \(status)")
            XCTAssertLessThanOrEqual(updater.downloadAttempts, 3, "HTTP status \(status)")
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

    func testPerformRequestWrapsTransportErrors() async throws {
        // A refused connection can time out in CFNetwork before it delivers the socket error.
        // Drop an accepted request before sending any headers to exercise a real non-timeout failure.
        server.respond { _ in .init(status: 200, body: Data(), dropConnection: true) }
        // Use a non-idempotent request so URLSession cannot transparently retry a dropped GET.
        let droppedRequest = request("dropped", method: "POST")
        let expectedPath = try XCTUnwrap(droppedRequest.url).path
        let updater = makeUpdater()
        // Keep XCTest's main run loop available while the synchronous wrapper
        // waits for URLSession to deliver the connection loss.
        let result = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                continuation.resume(returning: updater.performRequest(droppedRequest, label: "test"))
            }
        }

        XCTAssertEqual(server.requests.first?.path, expectedPath)
        XCTAssertFalse(result.timedOut)
        XCTAssertNil(result.response)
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
        guard #available(iOS 14.5, *) else {
            throw XCTSkip("HTTP/3 requires iOS 14.5+")
        }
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
}

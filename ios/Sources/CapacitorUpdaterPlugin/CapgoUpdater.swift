/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import Foundation
import Darwin
import CommonCrypto
import Compression
import UIKit

@objc public class CapgoUpdater: NSObject {
    private var logger: Logger!

    private let versionCode: String = Bundle.main.versionCode ?? ""
    private let versionOs = UIDevice.current.systemVersion
    private let libraryDir: URL = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first!
    private let DEFAULT_FOLDER: String = ""
    private let bundleDirectory: String = "NoCloud/ionic_built_snapshots"
    private let INFO_SUFFIX: String = "_info"
    private let FALLBACK_VERSION: String = "pastVersion"
    private let NEXT_VERSION: String = "nextVersion"
    #if CAPGO_UPDATER_PREVIEW
    private let PREVIEW_FALLBACK_VERSION: String = "previewFallbackVersion"
    #endif
    private let pendingDeletes = PendingDeleteStore(defaults: .standard)
    private let TEMP_UNZIP_PREFIX: String = "capgo_unzip_"
    /// Dedicated updater-owned trash directory created next to the deleted tree (same volume for atomic rename).
    internal static let trashDirectoryName: String = "capgo_trash"
    private static let asyncDeleteQueueKey = DispatchSpecificKey<UInt8>()
    private static let asyncDeleteQueue: DispatchQueue = {
        let queue = DispatchQueue(label: "com.capgo.asyncBundleDelete", qos: .utility)
        queue.setSpecific(key: asyncDeleteQueueKey, value: 1)
        return queue
    }()
    private static let asyncDeleteGroup = DispatchGroup()
    private static let asyncDeleteLock = NSLock()
    /// Serializes reservation transitions with background-assertion acquisition/release, so no reservation can
    /// observe an active count before the assertion for that count is held.
    private static let asyncDeleteAssertionGate = NSLock()
    private static var inFlightTrashPaths = Set<String>()
    private static var pendingAsyncDeleteCount = 0
    private static var asyncDeleteActiveEpoch: UInt64 = 0
    private static let asyncDeleteBgTaskLock = NSLock()
    private static var asyncDeleteBgTaskId: UIBackgroundTaskIdentifier = .invalid
    private static var asyncDeleteBgTaskGeneration: UInt64 = 0
    internal static var asyncDeleteBackgroundTaskBegin: ((String, @escaping () -> Void) -> UIBackgroundTaskIdentifier)?
    internal static var asyncDeleteBackgroundTaskEnd: ((UIBackgroundTaskIdentifier) -> Void)?
    internal static var asyncDeleteRenameOverrideForTesting: ((URL, URL) -> Int32)?
    internal static var asyncDeleteBeforeUnlinkHookForTesting: ((URL) -> Void)?
    internal static var asyncDeleteReserveHookForTesting: (() -> Void)?
    /// 32 files in flight on every device. Fewer leaves 2-core phones waiting on per-request latency;
    /// capping by CPU count (8 on 4 cores) was 2-4x slower on emulators limited to 2, 4 and 8 cores.
    static let manifestMaxConcurrentFiles = 32
    /// Raised cap once the host answers over HTTP/2 or HTTP/3; see ManifestConcurrencyPolicy for why it stops at 64.
    static let manifestMultiplexedConcurrentFiles = 64
    /// Cap concurrent CPU/RAM-heavy AES/Brotli decoding while keeping HTTP downloads concurrent.
    static let manifestMaxConcurrentDecodes = min(4, max(2, ProcessInfo.processInfo.activeProcessorCount))
    private let manifestDecodeSemaphore = DispatchSemaphore(value: CapgoUpdater.manifestMaxConcurrentDecodes)
    /// Overall resource timeout cap for a single download (10 minutes per timeout policy).
    static let maxDownloadResourceTimeout: TimeInterval = 600
    internal var downloadInactivityTimeoutOverride: TimeInterval?
    internal var downloadActivityClockOverride: (() -> TimeInterval)?
    internal var downloadOverallTimeoutOverride: TimeInterval?
    internal var statsRequestWaitTimeoutOverride: TimeInterval?
    /// Upper bounds for ZIP and Brotli decompression to defend against decompression bombs.
    static let maxZipEntryCount = 50_000
    static let maxZipTotalUncompressedBytes: UInt64 = 1024 * 1024 * 1024
    static let maxBrotliDecompressedBytes: UInt64 = 512 * 1024 * 1024
    internal var maxZipEntryCountOverride: Int?
    internal var maxZipTotalUncompressedBytesOverride: UInt64?
    internal var maxBrotliDecompressedBytesOverride: UInt64?
    private static let manifestTaskTrackerKey = "com.capgo.activeManifestTaskTracker"
    private static let manifestProbeKey = "com.capgo.manifestProbe"
    private static let streamingTransferPlanKey = "com.capgo.streamingTransferPlan"
    private static let currentBundleHashBufferKey = "com.capgo.currentBundleHashBuffer"
    private static let currentBundleHashBufferBytes = 64 * 1024
    private static let reuseTempPrefix = String(UUID().uuidString.prefix(8))
    private static let reuseTempSeqLock = NSLock()
    private static var reuseTempSeq: UInt64 = 0
    internal var currentBundleLinkOverrideForTesting: ((String, String) -> Int32)?
    internal var currentBundleAfterHashHookForTesting: (() -> Void)?
    static let manifestInlineMaxBytes = 512 * 1024
    static let streamBlockBytes = 256 * 1024
    /// Largest buffer one manifest transfer holds: the inline body, or a hashing writer's two blocks.
    static let manifestTransferBufferBytes = max(manifestInlineMaxBytes, 2 * streamBlockBytes)
    /// Block size of the writer a transfer uses when the memory budget is spent.
    static let manifestLeanBlockBytes = 16 * 1024
    private static let emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private let deleteLock = NSLock()
    private let bundleInfoCache = BundleInfoCache()
    /// Guards every write of the stored next bundle so a compare-and-clear cannot drop a concurrent `next(B)`.
    private let nextBundleLock = NSRecursiveLock()
    private let rejectedBelowFloorNextBundleIdKey: String = "capgo_rejected_below_floor_next_bundle_id"
    private static let retryAccountingLock = NSLock()
    private let decryptFailureLock = NSLock()
    /// Bundle IDs whose current manifest attempt hit a file decryption failure (attempt-local classification).
    private var decryptFailedBundleIds = Set<String>()

    // Add this line to declare cacheFolder
    private let cacheFolder: URL = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first!.appendingPathComponent("capgo_downloads")

    public let CAP_SERVER_PATH: String = "serverBasePath"
    public var versionBuild: String = ""
    public var customId: String = ""
    public var pluginVersion: String = ""
    public var timeout: Double = 20
    public var statsUrl: String = "" {
        didSet {
            if statsUrl != oldValue {
                resetStatsBackoff()
            }
        }
    }
    /// Optional gate run before any download touches disk (e.g. wait for launch cleanup).
    public var beforeDownload: (() throws -> Void)?
    public var channelUrl: String = ""
    public var defaultChannel: String = ""
    public var appId: String = ""
    public var deviceID = ""
    #if CAPGO_UPDATER_PREVIEW
    public var previewSession = false
    #endif
    public var publicKey: String = ""
    /// When true (default) every URL the updater talks to must be https, including redirect hops. Config `httpsOnly`.
    /// Config `http3` (default true): bundle and manifest downloads may use HTTP/3 (see `preferHTTP3`).
    public var http3Enabled: Bool = true

    public var httpsOnly: Bool = true {
        didSet { redirectPolicy.httpsOnly = httpsOnly }
    }
    /// When true (default) a bundle whose version is lower than the native app version is refused. Config `builtinMinimum`.
    public var builtinMinimum: Bool = true
    private let versionFloorRejectionLock = NSLock()
    private var lastVersionFloorRejection: String?
    /// Error raised when `httpsOnly` is set and a URL is not https.
    public static func httpsOnlyError(_ url: URL) -> NSError {
        return NSError(
            domain: "CapgoUpdater",
            code: 7,
            userInfo: [NSLocalizedDescriptionKey: "httpsOnly is enabled and \(url.absoluteString) is not https"]
        )
    }

    /// Returns nil when the URL may be requested, or the `httpsOnly` error to fail with.
    func checkAllowedScheme(_ url: URL?) -> Error? {
        guard self.httpsOnly, let url else {
            return nil
        }
        if url.scheme?.lowercased() == "https" {
            return nil
        }
        logger.error("httpsOnly is enabled and \(url.absoluteString) is not https")
        return Self.httpsOnlyError(url)
    }

    func assertAllowedScheme(_ url: URL) throws {
        if let error = checkAllowedScheme(url) {
            throw error
        }
    }

    // Cached key ID calculated once from publicKey
    private var cachedKeyId: String?

    // Temporary 429 block until this epoch ms (Retry-After / rateLimitResetAt). No sticky latch.
    // Guarded by rateLimitStateLock so concurrent 429s cannot shorten the window or mix metadata.
    private static let rateLimitStateLock = NSLock()
    private static var rateLimitBlockedUntilMs: Double = 0
    private static var rateLimitBlockedError: String = "too_many_requests"
    private static var rateLimitBlockedMessage: String = "Too many requests"

    // Flag to track if we've already sent the rate limit statistic - prevents infinite loop.
    // Released again when the send fails, so a later 429 can retry it.
    private static var rateLimitStatisticSent = false

    // Upper bound for a client-side 429 block, so a bogus Retry-After cannot block the app for days.
    private static let maxRateLimitWindowMs: Double = 24 * 60 * 60 * 1000

    // Stats batching - queue events and send max once per second
    private var statsQueue: [QueuedStatsEvent] = []
    private var statsInFlight: [QueuedStatsEvent] = []
    private let statsQueueLock = NSLock()
    private let statsPersistLock = NSLock()
    private let statsPersistQueue = DispatchQueue(label: "com.capgo.statsPersist", qos: .default)
    private var statsFlushTimer: Timer?
    private var statsStopped = false
    private static let statsFlushInterval: TimeInterval = 1.0
    private static let maxPendingStats = 200
    // Failed sends wait about 1, 2, 4 ... s, up to this cap. A server Retry-After can be longer.
    private static let statsBackoffMax: TimeInterval = 60
    // Guarded by statsQueueLock.
    private var statsFailedAttempts = 0
    private var statsRetryAt: TimeInterval = 0
    /// Monotonic clock for the retry backoff, so wall clock changes cannot stretch it. Replaced in unit tests only.
    internal var statsBackoffClock: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }
    /// Runs between the pending stats restore read and its second stamp. Unit tests only.
    internal var afterPendingStatsReadForTests: (() -> Void)?
    // Replaced in unit tests only.
    internal var manifestRetryClock: () -> TimeInterval = { ProcessInfo.processInfo.systemUptime }
    internal var manifestRetryPause: (TimeInterval) -> Void = { Thread.sleep(forTimeInterval: $0) }
    /// Set once by the plugin; see `ManifestRetries`. Read from download threads.
    internal var isLaunchWaitingForUpdate: () -> Bool = { false }
    // Guarded by statsQueueLock. True when the queue may hold events that the last file write did not include.
    private var statsUnsaved = false
    private let pendingStatsFileName = "capgo_pending_stats.json"
    /// When set, pending stats persist under this directory instead of `libraryDir` (unit tests only).
    internal var pendingStatsDirectoryOverride: URL?
    /// When set, ZIP extraction stages under this directory instead of `libraryDir` (unit tests only).
    internal var unzipStagingRootOverride: URL?
    // Guarded by statsPersistLock.
    private var pendingStatsDiskState: PendingStatsDiskState = .unknown
    private let statsJSONEncoder = JSONEncoder()

    private struct PendingStatsFileStamp: Equatable {
        let directory: URL
        let path: String
        let writeGeneration: UInt64
        let device: dev_t
        let inode: ino_t
        let size: off_t
        let mtimeSec: Int
        let mtimeNsec: Int
    }

    private enum PendingStatsDiskState {
        case unknown
        // content holds the bytes behind the stamp. Metadata alone misses in-place edits that keep size and mtime.
        case cleanEmpty(stamp: PendingStatsFileStamp?, content: Data?)
        case cleanNonEmpty(PendingStatsFileStamp, content: Data)
    }

    /// Caller must hold pendingStatsFileWriteLock.
    private static func pendingStatsFileContentMatches(path: String, expected: Data?) -> Bool {
        guard let expected else { return false }
        return (try? Data(contentsOf: URL(fileURLWithPath: path))) == expected
    }

    // Leaf lock shared across all CapgoUpdater instances in the process to serialize
    // pending-stats file replacement, generation updates, and stamp reads.
    // Lock order: statsPersistLock -> pendingStatsFileWriteLock (never acquire instance locks inside).
    private static let pendingStatsFileWriteLock = NSLock()
    private static var pendingStatsWriteGeneration: UInt64 = 0

    private static func readPendingStatsFileStamp(
        directory: URL,
        path: String,
        writeGeneration: UInt64
    ) -> PendingStatsFileStamp? {
        var fileStat = stat()
        guard stat(path, &fileStat) == 0 else {
            return nil
        }
        return PendingStatsFileStamp(
            directory: directory,
            path: path,
            writeGeneration: writeGeneration,
            device: fileStat.st_dev,
            inode: fileStat.st_ino,
            size: fileStat.st_size,
            mtimeSec: fileStat.st_mtimespec.tv_sec,
            mtimeNsec: fileStat.st_mtimespec.tv_nsec
        )
    }

    private struct QueuedStatsEvent {
        let event: StatsEvent
        let onSent: (() -> Void)?
    }

    private static func sanitizeHeaderValue(_ value: String) -> String {
        if value.isEmpty {
            return "unknown"
        }

        let filteredScalars = value.unicodeScalars.filter { scalar in
            let cp = scalar.value
            let isVisibleAscii = (0x20...0x7E).contains(cp)
            let isIso88591 = (0xA0...0xFF).contains(cp)
            return isVisibleAscii || isIso88591
        }

        let sanitized = String(String.UnicodeScalarView(filteredScalars)).trimmingCharacters(in: .whitespacesAndNewlines)
        return sanitized.isEmpty ? "unknown" : sanitized
    }

    static func buildUserAgent(appId: String, pluginVersion: String, versionOs: String) -> String {
        let safePluginVersion = sanitizeHeaderValue(pluginVersion)
        let safeAppId = sanitizeHeaderValue(appId)
        let safeVersionOs = sanitizeHeaderValue(versionOs)
        return "CapacitorUpdater/\(safePluginVersion) (\(safeAppId)) ios/\(safeVersionOs)"
    }

    private var userAgent: String {
        CapgoUpdater.buildUserAgent(appId: appId, pluginVersion: pluginVersion, versionOs: versionOs)
    }

    struct RequestResult {
        let data: Data?
        let response: HTTPURLResponse?
        let error: Error?
        let timedOut: Bool
    }

    struct DownloadRequestResult {
        let fileURL: URL?
        let response: HTTPURLResponse?
        let error: Error?
        let timedOut: Bool
        /// Bytes URLSession kept from an interrupted transfer, usable with downloadTask(withResumeData:).
        var resumeData: Data?
    }

    /// Resume data carried between the retry attempts of one manifest file.
    final class ManifestResumeState {
        var data: Data?
    }

    enum SecurePathError: Error {
        case emptyPath
        case windowsPath
        case absolutePath
        case pathTraversal
    }

    static func containsPathTraversalSegment(_ relativePath: String) -> Bool {
        return relativePath.utf8.split(separator: UInt8(ascii: "/")).contains { segment in
            segment.elementsEqual("..".utf8)
        }
    }

    /// Path prefixes must be compared as UTF-8 bytes: a `/` plus a combining mark is one Swift `Character`.
    static func pathHasUTF8Prefix(_ path: String, prefix: String) -> Bool {
        path.utf8.starts(with: prefix.utf8)
    }

    private struct PathRoot {
        let canonicalBase: URL
        let normalizedBasePath: String

        init(_ directory: URL) {
            canonicalBase = directory.standardizedFileURL
            let path = canonicalBase.path
            normalizedBasePath = path.hasSuffix("/") ? path : "\(path)/"
        }
    }

    private struct LexicalScanResult {
        let needsNormalize: Bool
        let isASCII: Bool
    }

    private static func scanLexicalRelativePath(_ utf8: String.UTF8View) throws -> LexicalScanResult {
        guard let firstByte = utf8.first else {
            throw SecurePathError.emptyPath
        }
        let isLeadingAbsolute = firstByte == 0x2F || firstByte == 0x7E
        var hasDotDot = false
        var needsNormalize = false
        var isASCII = true
        var segmentCount = 0
        var segLen = 0
        var dotCount = 0

        func finishSegment() {
            if segLen == 0 || (segLen == 1 && dotCount == 1) {
                needsNormalize = true
            } else if segLen == 2 && dotCount == 2 {
                hasDotDot = true
            } else {
                segmentCount += 1
            }
            segLen = 0
            dotCount = 0
        }

        for byte in utf8 {
            if byte >= 0x80 { isASCII = false }
            if byte == 0x5C || byte == 0x00 { throw SecurePathError.windowsPath }
            if byte == 0x2F {
                finishSegment()
            } else {
                segLen += 1
                if byte == 0x2E { dotCount += 1 }
            }
        }
        finishSegment()
        if hasDotDot { throw SecurePathError.pathTraversal }
        if isLeadingAbsolute { throw SecurePathError.absolutePath }
        guard segmentCount > 0 else { throw SecurePathError.pathTraversal }
        return LexicalScanResult(needsNormalize: needsNormalize, isASCII: isASCII)
    }

    private static func rebuildNormalizedRelativePath(_ utf8: String.UTF8View) -> String {
        var outBytes: [UInt8] = []
        outBytes.reserveCapacity(utf8.count)
        var segStart = utf8.startIndex
        var idx = utf8.startIndex
        while true {
            let atEnd = idx == utf8.endIndex
            if atEnd || utf8[idx] == 0x2F {
                let len = utf8.distance(from: segStart, to: idx)
                if len > 0 && !(len == 1 && utf8[segStart] == 0x2E) {
                    if !outBytes.isEmpty { outBytes.append(0x2F) }
                    outBytes.append(contentsOf: utf8[segStart..<idx])
                }
                if atEnd { break }
                idx = utf8.index(after: idx)
                segStart = idx
            } else {
                idx = utf8.index(after: idx)
            }
        }
        return String(bytes: outBytes, encoding: .utf8) ?? ""
    }

    /// Validates and lexically normalizes a relative path using raw UTF-8 bytes so
    /// combining marks following `/` (e.g. `/\u{0301}`) cannot bypass `/` splitting.
    static func normalizeLexicalRelativePath(_ relativePath: String) throws -> (path: String, isASCII: Bool) {
        let utf8 = relativePath.utf8
        let scan = try scanLexicalRelativePath(utf8)
        let normalized = scan.needsNormalize ? rebuildNormalizedRelativePath(utf8) : relativePath
        return (normalized, scan.isASCII)
    }

    private static func asciiLowercasedIfAllASCII(_ value: String, assumeASCII: Bool) -> String? {
        let utf8 = value.utf8
        var hasUpper = false
        for byte in utf8 {
            if !assumeASCII && byte >= 0x80 {
                return nil
            }
            if byte >= 0x41 && byte <= 0x5A {
                hasUpper = true
            }
        }
        if !hasUpper {
            return value
        }
        return String(unsafeUninitializedCapacity: utf8.count) { buffer in
            var writeIndex = 0
            for byte in utf8 {
                buffer[writeIndex] = (byte >= 0x41 && byte <= 0x5A) ? (byte | 0x20) : byte
                writeIndex += 1
            }
            return writeIndex
        }
    }

    /// ASCII fast-path equivalent of `String.lowercased()`, falling back to ICU for non-ASCII.
    static func fastLowercased(_ value: String, knownASCII: Bool = false) -> String {
        if let ascii = asciiLowercasedIfAllASCII(value, assumeASCII: knownASCII) {
            return ascii
        }
        return value.lowercased()
    }

    /// ASCII fast-path equivalent of `folding(options: .caseInsensitive, locale: nil)`, falling back to ICU for non-ASCII.
    static func fastCaseFolded(_ value: String, knownASCII: Bool = false) -> String {
        if let ascii = asciiLowercasedIfAllASCII(value, assumeASCII: knownASCII) {
            return ascii
        }
        return value.folding(options: .caseInsensitive, locale: nil)
    }

    private static func isAlreadyStandardizedASCIIAbsolutePath(_ path: String) -> Bool {
        let utf8 = path.utf8
        guard let first = utf8.first, first == 0x2F else { return false }
        if utf8.starts(with: "/private/".utf8) { return false }
        if utf8.count == 1 { return true }
        var prevSlash = true
        var segLen = 0
        var dotCount = 0
        for byte in utf8.dropFirst() {
            if byte >= 0x80 { return false }
            if byte == 0x2F {
                if prevSlash || (segLen == 1 && dotCount == 1) || (segLen == 2 && dotCount == 2) {
                    return false
                }
                prevSlash = true
                segLen = 0
                dotCount = 0
            } else {
                prevSlash = false
                segLen += 1
                if byte == 0x2E { dotCount += 1 }
            }
        }
        if prevSlash || (segLen == 1 && dotCount == 1) || (segLen == 2 && dotCount == 2) {
            return false
        }
        return true
    }

    static func standardizedPathFast(_ url: URL) -> String {
        let path = url.path
        if isAlreadyStandardizedASCIIAbsolutePath(path) {
            return path
        }
        return url.standardizedFileURL.path
    }

    static func resolvePathInsideDirectory(baseDirectory: URL, relativePath: String) throws -> URL {
        try resolvePathInsideDirectory(root: PathRoot(baseDirectory), relativePath: relativePath)
    }

    private static func resolvePathInsideDirectory(root: PathRoot, relativePath: String) throws -> URL {
        if relativePath.isEmpty {
            throw SecurePathError.emptyPath
        }
        // Scan UTF-8 bytes: a `\` or NUL followed by a combining mark is one Swift `Character`.
        if relativePath.utf8.contains(0x5C) || relativePath.utf8.contains(0x00) {
            throw SecurePathError.windowsPath
        }
        if containsPathTraversalSegment(relativePath) {
            throw SecurePathError.pathTraversal
        }
        if (relativePath as NSString).isAbsolutePath {
            throw SecurePathError.absolutePath
        }

        let canonicalTarget = root.canonicalBase.appendingPathComponent(relativePath).standardizedFileURL
        let canonicalTargetPath = canonicalTarget.path

        // Require a strict child of the base. Equality would accept "." and wipe/write the root.
        // Compare UTF-8 bytes so a root-level name that starts with a combining mark still matches.
        if !Self.pathHasUTF8Prefix(canonicalTargetPath, prefix: root.normalizedBasePath) {
            throw SecurePathError.pathTraversal
        }

        return canonicalTarget
    }

    static func normalizeRelativePathInsideDirectory(_ relativePath: String) throws -> String {
        try normalizeLexicalRelativePath(relativePath).path
    }

    static func normalizeManifestRelativePath(_ fileName: String) throws -> String {
        let targetFileName = fileName.hasSuffix(".br") ? String(fileName.dropLast(3)) : fileName
        return try normalizeRelativePathInsideDirectory(targetFileName)
    }

    static func standardizedBasePath(_ baseDirectory: URL) -> String {
        let canonicalBasePath = baseDirectory.standardizedFileURL.path
        return canonicalBasePath.hasSuffix("/") ? canonicalBasePath : "\(canonicalBasePath)/"
    }

    /// Byte-level basename matching `NSString.lastPathComponent` separator semantics: a `/` followed by a
    /// combining mark is still a separator (a `Character` scan would merge them into one grapheme).
    static func lastPathComponent(of path: String) -> Substring {
        let utf8 = path.utf8
        var end = utf8.endIndex
        while end > utf8.startIndex {
            let prev = utf8.index(before: end)
            if utf8[prev] != 0x2F {
                break
            }
            end = prev
        }
        guard let slash = utf8[..<end].lastIndex(of: 0x2F) else {
            return Substring(utf8[..<end])
        }
        return Substring(utf8[utf8.index(after: slash)..<end])
    }

    /// Tracks active URLSessionTasks for a manifest download so sibling tasks are cancelled on error.
    final class ActiveDownloadTaskTracker {
        let runID = UUID().uuidString
        private let lock = NSLock()
        private var tasks: [ObjectIdentifier: URLSessionTask] = [:]
        private var cancelled = false

        func register(_ task: URLSessionTask) {
            task.taskDescription = runID
            lock.lock()
            let alreadyCancelled = cancelled
            if !alreadyCancelled {
                tasks[ObjectIdentifier(task)] = task
            }
            lock.unlock()
            if alreadyCancelled {
                task.cancel()
            }
        }

        func unregister(_ task: URLSessionTask) {
            lock.lock()
            tasks.removeValue(forKey: ObjectIdentifier(task))
            lock.unlock()
        }

        func cancelAll() {
            lock.lock()
            cancelled = true
            let snapshot = Array(tasks.values)
            tasks.removeAll()
            lock.unlock()
            for task in snapshot {
                task.cancel()
            }
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    static func resolveBundleDirectory(libraryDir: URL, bundleId: String) throws -> URL {
        if bundleId.isEmpty {
            throw SecurePathError.emptyPath
        }
        if bundleId.utf8.contains(0x5C) || bundleId.utf8.contains(0x00) {
            throw SecurePathError.windowsPath
        }
        if (bundleId as NSString).isAbsolutePath {
            throw SecurePathError.absolutePath
        }
        // Scan UTF-8 bytes: a `/` followed by a combining mark is one Swift `Character`.
        if bundleId == "." || bundleId == ".." || bundleId.utf8.contains(0x2F) {
            throw SecurePathError.pathTraversal
        }
        let bundleRoot = libraryDir.appendingPathComponent("NoCloud/ionic_built_snapshots")
        return try resolvePathInsideDirectory(baseDirectory: bundleRoot, relativePath: bundleId)
    }

    static func resolveManifestTargetPath(baseDirectory: URL, fileName: String) throws -> URL {
        let isBrotli = fileName.hasSuffix(".br")
        let targetFileName = isBrotli ? String(fileName.dropLast(3)) : fileName
        return try resolvePathInsideDirectory(baseDirectory: baseDirectory, relativePath: targetFileName)
    }

    static func rememberManifestTarget(_ seenTargets: inout Set<String>, targetFile: URL) -> Bool {
        return seenTargets.insert(targetFile.standardizedFileURL.path.lowercased()).inserted
    }

    struct ManifestDownloadTask {
        let fileName: String
        let downloadUrl: String
        let finalFileHash: String
        /// SHA-256 of the encrypted bytes from the signed file_hash; `nil` for unencrypted manifests.
        let ciphertextHash: String?
        let isBrotli: Bool
        let destFileName: String
        let destFilePath: URL
        let builtinFilePath: URL
        let cacheFilePath: URL?
        let legacyCacheFilePath: URL?
    }

    /// Content-addressed singleflight key for coalescing duplicate manifest entries within a run.
    /// Coalescing requires an exact 64-hex SHA-256 hash, byte-exact UTF-8 download URL and session key,
    /// signed ciphertext hash (when encrypted), and Brotli mode.
    struct ManifestSingleflightKey: Hashable {
        let normalizedHash: String
        let downloadUrlUTF8: Data
        let sessionKeyUTF8: Data
        let ciphertextHash: String
        let isBrotli: Bool

        static func make(
            task: ManifestDownloadTask,
            sessionKey: String,
            isEncrypted: Bool
        ) -> ManifestSingleflightKey? {
            if isEncrypted && !CryptoCipher.isValidSessionKey(sessionKey) {
                return nil
            }
            return make(
                expectedHash: task.finalFileHash,
                downloadUrl: task.downloadUrl,
                sessionKey: sessionKey,
                ciphertextHash: task.ciphertextHash,
                isBrotli: task.isBrotli
            )
        }

        static func make(
            expectedHash: String,
            downloadUrl: String,
            sessionKey: String,
            ciphertextHash: String?,
            isBrotli: Bool
        ) -> ManifestSingleflightKey? {
            guard expectedHash.count == 64, CapgoUpdater.isSafeCacheHash(expectedHash) else {
                return nil
            }
            guard !downloadUrl.isEmpty else {
                return nil
            }
            return ManifestSingleflightKey(
                normalizedHash: expectedHash.lowercased(),
                downloadUrlUTF8: Data(downloadUrl.utf8),
                sessionKeyUTF8: Data(sessionKey.utf8),
                ciphertextHash: ciphertextHash?.lowercased() ?? "",
                isBrotli: isBrotli
            )
        }
    }

    static func groupManifestTasks(
        _ tasks: [ManifestDownloadTask],
        sessionKey: String,
        isEncrypted: Bool
    ) -> [[ManifestDownloadTask]] {
        var groups: [[ManifestDownloadTask]] = []
        groups.reserveCapacity(tasks.count)
        var groupIndexByKey: [ManifestSingleflightKey: Int] = [:]
        groupIndexByKey.reserveCapacity(tasks.count)
        for task in tasks {
            guard let key = ManifestSingleflightKey.make(
                task: task,
                sessionKey: sessionKey,
                isEncrypted: isEncrypted
            ) else {
                groups.append([task])
                continue
            }
            if let existingIndex = groupIndexByKey[key] {
                groups[existingIndex].append(task)
            } else {
                groupIndexByKey[key] = groups.count
                groups.append([task])
            }
        }
        return groups
    }

    private func isTimedOutError(_ error: Error?) -> Bool {
        if case let .sessionTaskFailed(underlying)? = error as? NetworkError {
            return isTimedOutError(underlying)
        }
        guard let nsError = error as NSError? else {
            return false
        }

        return nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorTimedOut
    }

    /// Errors produced by the URLSession transport. Descriptions intentionally match the messages the
    /// previous Alamofire transport surfaced so logs and JS-facing error strings stay the same.
    enum NetworkError: LocalizedError {
        case sessionTaskFailed(Error)
        case emptyResponse
        case invalidURL(String)
        case bodyEncodingFailed(Error?)
        case downloadedFileMoveFailed(Error, source: URL, destination: URL)

        var errorDescription: String? {
            switch self {
            case let .sessionTaskFailed(error):
                return "URLSessionTask failed with error: \(error.localizedDescription)"
            case .emptyResponse:
                return "Response could not be serialized, input data was nil or zero length."
            case let .invalidURL(url):
                return "URL is not valid: \(url)"
            case let .bodyEncodingFailed(error):
                return "JSON could not be encoded because of error:\n\(error?.localizedDescription ?? "Invalid JSON object provided for parameter or object encoding.")"
            case let .downloadedFileMoveFailed(error, source, destination):
                return "Moving downloaded file from: \(source) to: \(destination) failed with error: \(error.localizedDescription)"
            }
        }
    }

    /// Mirrors Alamofire's `responseData` serializer: an empty body is an error unless the status allows it.
    static func emptyResponseError(data: Data?, response: HTTPURLResponse?, method: String?) -> Error? {
        if let data, !data.isEmpty {
            return nil
        }
        if method?.uppercased() == "HEAD" || [204, 205].contains(response?.statusCode ?? 0) {
            return nil
        }
        return NetworkError.emptyResponse
    }

    // lazy var is not thread-safe; concurrent manifest downloads can race first access when statsUrl is empty.
    private var cachedUrlSession: URLSession?
    private let urlSessionLock = NSLock()
    private var urlSession: URLSession {
        urlSessionLock.lock()
        defer { urlSessionLock.unlock() }
        if let session = cachedUrlSession {
            return session
        }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpAdditionalHeaders = ["User-Agent": self.userAgent]
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.urlCache = nil
        configuration.httpMaximumConnectionsPerHost = Self.manifestMaxConcurrentFiles
        redirectPolicy.onBlockedRedirect = { [weak self] source, target in
            self?.logger?.error("Blocked redirect to a non-https URL (httpsOnly, or allowHttpsToHttpRedirect is false)")
            self?.logger?.debug("Redirect from \(source?.absoluteString ?? "") to \(target?.absoluteString ?? "")")
        }
        downloadMetricsDelegate.onMetrics = { [weak self] task, metrics in
            guard let url = task.originalRequest?.url else {
                return
            }
            let status = (task.response as? HTTPURLResponse)?.statusCode ?? 0
            let negotiated = Self.networkProtocol(of: metrics)
            self?.manifestConcurrency.observe(protocolName: negotiated, runID: task.taskDescription)
            self?.logger?.debug(
                "Download protocol \(negotiated ?? "unknown") (HTTP \(status)) \(url.host ?? "")\(url.path)"
            )
        }
        let session = URLSession(configuration: configuration, delegate: redirectPolicy, delegateQueue: nil)
        cachedUrlSession = session
        return session
    }

    /// Owned separately from `CapgoUpdater` because URLSession retains its delegate strongly.
    private let redirectPolicy = RedirectPolicyDelegate()
    /// Collect protocol metrics for all manifest tasks and for HTTPS bundles.
    private let downloadMetricsDelegate = DownloadMetricsDelegate()

    /// Follow redirects from HTTPS to plain HTTP. Off by default so a redirect can never downgrade updater traffic.
    public var allowHttpsToHttpRedirect: Bool {
        get { redirectPolicy.allowHttpsToHttpRedirect }
        set { redirectPolicy.allowHttpsToHttpRedirect = newValue }
    }

    /// Runs a raw data task on the updater session (no cookies, no cache, redirect policy applied).
    @discardableResult
    func startRawDataTask(_ request: URLRequest, completion: @escaping (Data?, URLResponse?, Error?) -> Void) -> URLSessionDataTask {
        if let schemeError = checkAllowedScheme(request.url) {
            // Never resumed: the session will not call back, so the completion runs exactly once.
            let idle = self.urlSession.dataTask(with: request) { _, _, _ in }
            completion(nil, nil, schemeError)
            return idle
        }
        let task = self.urlSession.dataTask(with: request, completionHandler: completion)
        task.resume()
        return task
    }

    /// Runs a data task and reports `(data, response, error)` like Alamofire's `responseData` did:
    /// `data` is nil when no bytes were received, transport errors are wrapped, and an empty body is an error
    /// unless the status code is 204/205 (or the request is HEAD).
    /// `completionQueue` nil runs `completion` inline on the session delegate queue (or the caller, for a scheme error).
    @discardableResult
    private func startDataTask(
        _ request: URLRequest,
        completionQueue: DispatchQueue?,
        completion: @escaping (Data?, HTTPURLResponse?, Error?) -> Void
    ) -> URLSessionDataTask {
        if let schemeError = checkAllowedScheme(request.url) {
            // Never resumed: the session will not call back, so the completion runs exactly once.
            let idle = self.urlSession.dataTask(with: request) { _, _, _ in }
            if let completionQueue {
                completionQueue.async {
                    completion(nil, nil, schemeError)
                }
            } else {
                completion(nil, nil, schemeError)
            }
            return idle
        }
        let task = self.urlSession.dataTask(with: request) { data, response, error in
            let httpResponse = response as? HTTPURLResponse
            // URLSession may give nil `data` for 204 No Content and still deliver the HTTPURLResponse.
            let body: Data?
            if let data {
                body = data.isEmpty ? nil : data
            } else {
                body = nil
            }
            let resultError: Error?
            if let error {
                resultError = NetworkError.sessionTaskFailed(error)
            } else {
                resultError = Self.emptyResponseError(data: body, response: httpResponse, method: request.httpMethod)
            }
            if let completionQueue {
                completionQueue.async {
                    completion(body, httpResponse, resultError)
                }
            } else {
                completion(body, httpResponse, resultError)
            }
        }
        task.resume()
        return task
    }

    /// Builds a POST request with a JSON body (same headers as Alamofire's JSON encoders).
    func makeJSONPostRequest(urlString: String, body: () throws -> Data) -> Result<URLRequest, Error> {
        guard let url = URL(string: urlString) else {
            return .failure(NetworkError.invalidURL(urlString))
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = self.timeout
        do {
            request.httpBody = try body()
        } catch let error as NetworkError {
            return .failure(error)
        } catch {
            return .failure(NetworkError.bodyEncodingFailed(error))
        }
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        return .success(request)
    }

    /// Fire-and-forget JSON POST whose completion runs on `completionQueue` (defaults to `.main`,
    /// or `nil` to run directly on the session delegate background queue for blocking internal calls).
    @discardableResult
    private func sendJSONPost(
        urlString: String,
        completionQueue: DispatchQueue? = .main,
        body: () throws -> Data,
        completion: @escaping (Data?, HTTPURLResponse?, Error?) -> Void
    ) -> URLSessionDataTask? {
        switch makeJSONPostRequest(urlString: urlString, body: body) {
        case let .success(request):
            return self.startDataTask(request, completionQueue: completionQueue, completion: completion)
        case let .failure(error):
            if let completionQueue {
                completionQueue.async {
                    completion(nil, nil, error)
                }
            } else {
                completion(nil, nil, error)
            }
            return nil
        }
    }
    /// Result slot shared by a blocking request and its URLSession completion handler.
    ///
    /// The completion stores the result and signals the waiter directly on the session delegate queue. Hopping
    /// through a low-QoS queue first is a priority inversion: a semaphore does not donate the blocked caller's
    /// priority, so under CPU pressure the hop could be starved for seconds after the bytes arrived and trip
    /// the request timeout even though the server already answered.
    final class BlockingResult<Value> {
        private let lock = NSLock()
        private let semaphore = DispatchSemaphore(value: 0)
        private var stored: Value?
        private var timedOut = false

        var isTimedOut: Bool {
            lock.lock()
            defer { lock.unlock() }
            return timedOut
        }

        /// Atomically marks this result as timed out if no completion value has been stored yet.
        /// Returns true if transitioned to timed out, or false if a value was already stored.
        @discardableResult
        func markTimedOut() -> Bool {
            lock.lock()
            defer { lock.unlock() }
            guard stored == nil else {
                return false
            }
            timedOut = true
            return true
        }

        @discardableResult
        func complete(_ value: Value) -> Bool {
            lock.lock()
            let canStore = stored == nil && !timedOut
            if canStore {
                stored = value
            }
            lock.unlock()
            if canStore {
                semaphore.signal()
            }
            return canStore
        }

        func currentValue() -> Value? {
            lock.lock()
            defer { lock.unlock() }
            return stored
        }

        /// Returns the stored value, or nil when `timeout` elapsed first.
        func wait(timeout: TimeInterval) -> Value? {
            guard semaphore.wait(timeout: .now() + timeout) == .success else {
                return nil
            }
            lock.lock()
            defer { lock.unlock() }
            return stored
        }

        deinit {
            // SwiftLint required_deinit; no owned resources to release.
        }
    }

    public var notifyDownloadRaw: (String, Int, Bool, BundleInfo?) -> Void = { _, _, _, _  in }
    public func notifyDownload(id: String, percent: Int, ignoreMultipleOfTen: Bool = false, bundle: BundleInfo? = nil) {
        let emit = {
            self.notifyDownloadRaw(id, percent, ignoreMultipleOfTen, bundle)
        }
        if Thread.isMainThread {
            emit()
        } else {
            DispatchQueue.main.async {
                emit()
            }
        }
    }
    public var notifyDownload: (String, Int) -> Void = { _, _  in }
    public var notifyListeners: (String, [String: Any]) -> Void = { _, _ in }

    public func setLogger(_ logger: Logger) {
        self.logger = logger
    }

    private func createRequest(url: URL, method: String, parameters: [String: Any]? = nil, expectsJSONResponse: Bool = false) -> URLRequest? {
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.timeoutInterval = self.timeout
        request.setValue(self.userAgent, forHTTPHeaderField: "User-Agent")
        if expectsJSONResponse || parameters != nil {
            request.setValue("application/json", forHTTPHeaderField: "Accept")
        }

        guard let parameters else {
            return request
        }

        guard JSONSerialization.isValidJSONObject(parameters) else {
            logger.error("Invalid JSON body for \(method) \(url.absoluteString)")
            return nil
        }

        do {
            request.httpBody = try JSONSerialization.data(withJSONObject: parameters)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            return request
        } catch {
            logger.error("Error encoding request body for \(method) \(url.absoluteString)")
            logger.debug("Error: \(error.localizedDescription)")
            return nil
        }
    }

    func performRequest(_ request: URLRequest, label: String) -> RequestResult {
        let waitTimeout = max(self.timeout + 5, 10)
        let outcome = BlockingResult<(data: Data?, response: HTTPURLResponse?, error: Error?)>()
        let dataTask = self.startDataTask(request, completionQueue: nil) { data, response, error in
            outcome.complete((data, response, error))
        }

        guard let (responseData, httpResponse, requestError) = outcome.wait(timeout: waitTimeout) else {
            dataTask.cancel()
            logger.error("\(label) timed out after \(Int(waitTimeout))s")
            return RequestResult(data: nil, response: nil, error: nil, timedOut: true)
        }

        // URLSession can report its own timeout (NSURLErrorTimedOut) before the semaphore deadline.
        let timedOut = isTimedOutError(requestError)
        if timedOut {
            logger.error("\(label) timed out after \(Int(request.timeoutInterval))s")
        }
        return RequestResult(data: responseData, response: httpResponse, error: requestError, timedOut: timedOut)
    }

    static func shouldCollectDownloadMetrics(for url: URL?, manifest: Bool) -> Bool {
        // A plain HTTP manifest response must also be able to return the shared queue to its base width.
        manifest || isHTTPS(url)
    }

    static func isHTTPS(_ url: URL?) -> Bool {
        return url?.scheme?.lowercased() == "https"
    }

    /// Bundle and manifest downloads only: try HTTP/3 on the first request instead of waiting for Alt-Svc.
    /// The updater session is ephemeral, so it forgets Alt-Svc every launch, and the bundle zip is usually the
    /// first request to the CDN host in a process: without this flag it would always go over HTTP/2.
    /// URLSession races QUIC and falls back to HTTP/2 or HTTP/1.1 on its own when the server or network
    /// does not do HTTP/3 (finding from https://github.com/Cap-go/capacitor-updater/issues/1027, credit autopylotben).
    /// API calls keep the default negotiation. Plain http is left alone: HTTP/3 needs TLS.
    static func preferHTTP3(_ request: URLRequest, enabled: Bool) -> URLRequest {
        guard enabled, isHTTPS(request.url) else {
            return request
        }
        var request = request
        request.assumesHTTP3Capable = true
        return request
    }

    /// Downloads a URL to a temporary file, reporting cumulative `(received, expected)` bytes for `2xx` responses.
    /// Writes streamed HTTP bytes in 256 KiB blocks to a POSIX fd while hashing SHA-256 on a side queue with two recycled raw buffers.
    final class StreamBlockWriter {
        private let fd: Int32
        private let blockSize: Int
        private let bufA: UnsafeMutablePointer<UInt8>
        private let bufB: UnsafeMutablePointer<UInt8>?
        private var activeBuf: UnsafeMutablePointer<UInt8>
        private var spareBuf: UnsafeMutablePointer<UInt8>?
        private var filled = 0
        private let hashQueue: DispatchQueue?
        private let hashSem: DispatchSemaphore?
        private let hasher: CryptoCipher.RunningChecksum?
        private var closed = false
        private(set) var bytesWritten: Int64 = 0

        init(path: URL, append: Bool, hash: Bool, blockSize: Int = CapgoUpdater.streamBlockBytes) throws {
            let flags = O_WRONLY | O_CREAT | O_NOFOLLOW | (append ? O_APPEND : O_TRUNC)
            let descriptor = Darwin.open(path.path, flags, 0o644)
            guard descriptor >= 0 else {
                throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
            }
            self.fd = descriptor
            self.blockSize = blockSize
            let primary = UnsafeMutablePointer<UInt8>.allocate(capacity: blockSize)
            self.bufA = primary
            self.activeBuf = primary
            if hash {
                let secondary = UnsafeMutablePointer<UInt8>.allocate(capacity: blockSize)
                self.bufB = secondary
                self.spareBuf = secondary
                self.hasher = CryptoCipher.RunningChecksum()
                self.hashQueue = DispatchQueue(label: "capgo.stream.hash")
                self.hashSem = DispatchSemaphore(value: 1)
            } else {
                self.bufB = nil
                self.spareBuf = nil
                self.hasher = nil
                self.hashQueue = nil
                self.hashSem = nil
            }
        }

        deinit {
            if !closed {
                hashQueue?.sync {}
                Darwin.close(fd)
                closed = true
            }
            bufA.deallocate()
            bufB?.deallocate()
        }

        func write(_ data: Data) throws {
            guard !data.isEmpty else { return }
            try data.withUnsafeBytes { raw in
                guard var src = raw.baseAddress else { return }
                var remaining = raw.count
                while remaining > 0 {
                    let take = min(blockSize - filled, remaining)
                    UnsafeMutableRawPointer(activeBuf.advanced(by: filled)).copyMemory(from: src, byteCount: take)
                    filled += take
                    src = src.advanced(by: take)
                    remaining -= take
                    bytesWritten += Int64(take)
                    if filled == blockSize {
                        try flushBlock()
                    }
                }
            }
        }

        private func flushBlock() throws {
            guard filled > 0 else { return }
            let count = filled
            let ptr = activeBuf
            var offset = 0
            while offset < count {
                let written = Darwin.write(fd, ptr.advanced(by: offset), count - offset)
                if written < 0 && errno == EINTR { continue }
                guard written > 0 else {
                    throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
                }
                offset += written
            }
            if let hasher, let queue = hashQueue, let sem = hashSem, let next = spareBuf {
                sem.wait()
                let submitted = ptr
                queue.async {
                    hasher.update(UnsafeRawBufferPointer(start: submitted, count: count))
                    sem.signal()
                }
                spareBuf = submitted
                activeBuf = next
            }
            filled = 0
        }

        func finish() throws -> String? {
            if closed { return nil }
            var flushFailure: Error?
            do {
                try flushBlock()
            } catch {
                flushFailure = error
            }
            hashQueue?.sync {}
            let closeStatus = Darwin.close(fd)
            closed = true
            if let flushFailure { throw flushFailure }
            guard closeStatus == 0 else {
                throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
            }
            return hasher?.hex()
        }

        func abort(flushPending: Bool = false) {
            guard !closed else { return }
            if flushPending && filled > 0 {
                var offset = 0
                while offset < filled {
                    let written = Darwin.write(fd, activeBuf.advanced(by: offset), filled - offset)
                    if written < 0 && errno == EINTR { continue }
                    if written <= 0 { break }
                    offset += written
                }
                filled = 0
            }
            hashQueue?.sync {}
            Darwin.close(fd)
            closed = true
        }
    }

    final class StreamingTransferPlan {
        let directFileURL: URL
        private(set) var inlineMaxBytes: Int
        let hashWireBytes: Bool
        var inlineData: Data?
        var wroteDirectFile = false
        var streamedSha256: String?
        var startedWritingFile = false
        /// Set only for zip partials: `206` ranges are checked, the strong ETag is stored with the file for `If-Range`,
        /// and a timeout still writes the bytes received so far.
        var isZipPartial = false
        /// Caps the whole transfer when it shares its time with an earlier request.
        var overallTimeout: TimeInterval?
        /// True once a `206` body was appended to bytes from an earlier response.
        var resumedFile = false
        /// True when a `206` did not continue the bytes on disk. Nothing was written.
        var resumeRejected = false
        /// Manifest files only: a body reserves its buffer here before holding it in memory.
        var memoryBudget: ManifestMemoryBudget?
        private let reservationLock = NSLock()
        private var reservedBytes = 0

        init(directFileURL: URL, inlineMaxBytes: Int, hashWireBytes: Bool) {
            self.directFileURL = directFileURL
            self.inlineMaxBytes = inlineMaxBytes
            self.hashWireBytes = hashWireBytes
        }

        /// True when no budget applies or `bytes` were reserved; the caller then may hold that much in memory.
        func reserveMemory(_ bytes: Int) -> Bool {
            guard let budget = memoryBudget else { return true }
            guard budget.tryReserve(bytes) else { return false }
            reservationLock.lock()
            reservedBytes += bytes
            // URLSession can deliver more decoded bytes than Content-Length. Spill before exceeding the reservation.
            inlineMaxBytes = min(inlineMaxBytes, reservedBytes)
            reservationLock.unlock()
            return true
        }

        /// Called once the transfer and every use of its in-memory body are over.
        func releaseMemory() {
            reservationLock.lock()
            let held = reservedBytes
            reservedBytes = 0
            reservationLock.unlock()
            memoryBudget?.release(held)
        }
    }

    final class StreamingDataTransferDelegate: NSObject, URLSessionDataDelegate {
        private let plan: StreamingTransferPlan
        private let outcome: BlockingResult<DownloadRequestResult>
        private let onActivity: () -> Void
        private let onProgress: ((Int64, Int64) -> Void)?
        private let resumedBytes: Int64
        private let onMetrics: ((URLSessionTask, URLSessionTaskMetrics) -> Void)?
        private let cleanupLock = NSLock()
        private let finishedSemaphore = DispatchSemaphore(value: 0)
        private var fileAccessRevoked = false
        private var httpResponse: HTTPURLResponse?
        private var memoryBuffer = Data()
        private var memoryHasher: CryptoCipher.RunningChecksum?
        private var blockWriter: StreamBlockWriter?
        private var receivedBytes: Int64 = 0
        private var failedIO: Error?
        private var ignoreBody = false
        /// Lean blocks when the memory budget did not cover a full writer for this body.
        private var writerBlockBytes = CapgoUpdater.streamBlockBytes

        init(
            plan: StreamingTransferPlan,
            outcome: BlockingResult<DownloadRequestResult>,
            resumedBytes: Int64,
            onActivity: @escaping () -> Void,
            onProgress: ((Int64, Int64) -> Void)?,
            onMetrics: ((URLSessionTask, URLSessionTaskMetrics) -> Void)?
        ) {
            self.plan = plan
            self.outcome = outcome
            self.resumedBytes = resumedBytes
            self.onActivity = onActivity
            self.onProgress = onProgress
            self.onMetrics = onMetrics
        }

        func urlSession(_: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
            onMetrics?(task, metrics)
        }

        func waitForCompletionOrRevokeFileAccess(timeout: TimeInterval) {
            if finishedSemaphore.wait(timeout: .now() + timeout) == .success {
                return
            }
            cleanupLock.lock()
            fileAccessRevoked = true
            // The pending bytes directly follow the blocks already on disk.
            blockWriter?.abort(flushPending: plan.isZipPartial && failedIO == nil)
            blockWriter = nil
            cleanupLock.unlock()
        }

        private func prepareBodyBuffer(status: Int, expected: Int64, response: HTTPURLResponse?) -> Bool {
            let canInline = status == 200 && plan.inlineMaxBytes > 0 && (expected < 0 || expected <= Int64(plan.inlineMaxBytes))
            guard plan.memoryBudget != nil else { return canInline }
            let fullBuffer = CapgoUpdater.manifestTransferBufferBytes
            let encoding = response?.value(forHTTPHeaderField: "Content-Encoding")?.lowercased() ?? "identity"
            let cost = canInline && expected >= 0 && encoding == "identity" ? max(1, Int(expected)) : fullBuffer
            let reserved = plan.reserveMemory(cost)
            // An unreserved body or an overflow beyond the declared length spills through small blocks.
            if !reserved || cost < fullBuffer {
                writerBlockBytes = CapgoUpdater.manifestLeanBlockBytes
            }
            return reserved && canInline
        }

        func urlSession(
            _: URLSession,
            dataTask _: URLSessionDataTask,
            didReceive response: URLResponse,
            completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
        ) {
            onActivity()
            let http = response as? HTTPURLResponse
            let status = http?.statusCode ?? 200
            var disposition: URLSession.ResponseDisposition = .allow
            cleanupLock.lock()
            if fileAccessRevoked {
                ignoreBody = true
                disposition = .cancel
                cleanupLock.unlock()
                completionHandler(disposition)
                return
            }
            self.httpResponse = http
            if !(200..<300).contains(status) {
                ignoreBody = true
            } else if plan.isZipPartial, status == 206, resumedBytes > 0, !CapgoUpdater.isContinuation(http, of: resumedBytes) {
                plan.resumeRejected = true
                ignoreBody = true
                disposition = .cancel
            } else {
                let expected = http?.expectedContentLength ?? -1
                if prepareBodyBuffer(status: status, expected: expected, response: http) {
                    if expected > 0 {
                        memoryBuffer.reserveCapacity(Int(expected))
                    }
                    if plan.hashWireBytes {
                        memoryHasher = CryptoCipher.RunningChecksum()
                    }
                } else {
                    do {
                        try? FileManager.default.createDirectory(
                            at: plan.directFileURL.deletingLastPathComponent(),
                            withIntermediateDirectories: true
                        )
                        let append = status == 206 && resumedBytes > 0
                        blockWriter = try StreamBlockWriter(
                            path: plan.directFileURL,
                            append: append,
                            hash: plan.hashWireBytes && !append && status == 200,
                            blockSize: writerBlockBytes
                        )
                        plan.startedWritingFile = true
                        plan.resumedFile = append
                        if plan.isZipPartial && !append {
                            CapgoUpdater.storeEntityTag(http?.value(forHTTPHeaderField: "ETag"), at: plan.directFileURL)
                        }
                    } catch {
                        failedIO = error
                        disposition = .cancel
                    }
                }
            }
            cleanupLock.unlock()
            completionHandler(disposition)
        }

        func urlSession(_: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            onActivity()
            var shouldCancel = false
            var progressUpdate: (Int64, Int64)?
            cleanupLock.lock()
            if fileAccessRevoked || outcome.isTimedOut || ignoreBody || failedIO != nil {
                cleanupLock.unlock()
                return
            }
            receivedBytes += Int64(data.count)
            if let writer = blockWriter {
                do {
                    try writer.write(data)
                } catch {
                    failedIO = error
                    shouldCancel = true
                }
            } else if memoryBuffer.count + data.count > plan.inlineMaxBytes {
                do {
                    try? FileManager.default.createDirectory(
                        at: plan.directFileURL.deletingLastPathComponent(),
                        withIntermediateDirectories: true
                    )
                    let writer = try StreamBlockWriter(
                        path: plan.directFileURL,
                        append: false,
                        hash: plan.hashWireBytes,
                        blockSize: writerBlockBytes
                    )
                    plan.startedWritingFile = true
                    if !memoryBuffer.isEmpty {
                        try writer.write(memoryBuffer)
                        memoryBuffer.removeAll(keepingCapacity: false)
                    }
                    memoryHasher = nil
                    try writer.write(data)
                    blockWriter = writer
                } catch {
                    failedIO = error
                    shouldCancel = true
                }
            } else {
                memoryBuffer.append(data)
                if let hasher = memoryHasher {
                    data.withUnsafeBytes { raw in hasher.update(raw) }
                }
            }
            if !shouldCancel,
               let http = httpResponse,
               (200..<300).contains(http.statusCode),
               http.expectedContentLength > 0 {
                let baseline = CapgoUpdater.shouldAppendHttpBody(statusCode: http.statusCode, existingBytes: resumedBytes)
                    ? resumedBytes
                    : 0
                progressUpdate = (baseline + receivedBytes, baseline + http.expectedContentLength)
            }
            cleanupLock.unlock()
            if shouldCancel {
                dataTask.cancel()
                return
            }
            if let progressHandler = onProgress, let progressUpdate {
                progressHandler(progressUpdate.0, progressUpdate.1)
            }
        }

        func urlSession(_: URLSession, task _: URLSessionTask, didCompleteWithError error: Error?) {
            defer { finishedSemaphore.signal() }
            var completionResult: DownloadRequestResult?
            cleanupLock.lock()
            let revoked = fileAccessRevoked
            if outcome.isTimedOut {
                blockWriter?.abort(flushPending: !revoked && failedIO == nil)
                blockWriter = nil
                if !revoked && !memoryBuffer.isEmpty && !plan.startedWritingFile && plan.inlineMaxBytes > 0 {
                    try? Self.writePartialMemory(memoryBuffer, to: plan.directFileURL)
                }
            } else if let error = failedIO ?? error {
                blockWriter?.abort(flushPending: !revoked && failedIO == nil)
                blockWriter = nil
                if !revoked && !memoryBuffer.isEmpty && !plan.startedWritingFile && plan.inlineMaxBytes > 0 {
                    try? Self.writePartialMemory(memoryBuffer, to: plan.directFileURL)
                }
                let resultError: Error = (error is POSIXError) ? error : NetworkError.sessionTaskFailed(error)
                completionResult = DownloadRequestResult(
                    fileURL: nil,
                    response: httpResponse,
                    error: resultError,
                    timedOut: false,
                    resumeData: nil
                )
            } else {
                let status = httpResponse?.statusCode ?? 200
                if ignoreBody || !(200..<300).contains(status) {
                    blockWriter?.abort()
                    blockWriter = nil
                    completionResult = DownloadRequestResult(
                        fileURL: nil,
                        response: httpResponse,
                        error: nil,
                        timedOut: false,
                        resumeData: nil
                    )
                } else if let writer = blockWriter {
                    blockWriter = nil
                    do {
                        plan.streamedSha256 = try writer.finish()
                        plan.wroteDirectFile = true
                        completionResult = DownloadRequestResult(
                            fileURL: nil,
                            response: httpResponse,
                            error: nil,
                            timedOut: false,
                            resumeData: nil
                        )
                    } catch {
                        completionResult = DownloadRequestResult(
                            fileURL: nil,
                            response: httpResponse,
                            error: error,
                            timedOut: false,
                            resumeData: nil
                        )
                    }
                } else {
                    plan.inlineData = memoryBuffer
                    plan.streamedSha256 = memoryHasher?.hex()
                    completionResult = DownloadRequestResult(
                        fileURL: nil,
                        response: httpResponse,
                        error: nil,
                        timedOut: false,
                        resumeData: nil
                    )
                }
            }
            cleanupLock.unlock()
            if let completionResult {
                _ = outcome.complete(completionResult)
            }
        }

        private static func writePartialMemory(_ data: Data, to url: URL) throws {
            let parent = url.deletingLastPathComponent()
            try? FileManager.default.createDirectory(at: parent, withIntermediateDirectories: true)
            let fd = Darwin.open(url.path, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o644)
            guard fd >= 0 else { return }
            defer { Darwin.close(fd) }
            data.withUnsafeBytes { raw in
                guard let base = raw.baseAddress else { return }
                var offset = 0
                while offset < raw.count {
                    let written = Darwin.write(fd, base.advanced(by: offset), raw.count - offset)
                    if written < 0 && errno == EINTR { continue }
                    if written <= 0 { break }
                    offset += written
                }
            }
        }
    }

    private static func rangeRequestStartBytes(_ request: URLRequest) -> Int64 {
        guard let range = request.value(forHTTPHeaderField: "Range"),
              range.hasPrefix("bytes="),
              let start = range.dropFirst("bytes=".count).split(separator: "-").first else {
            return 0
        }
        return Int64(start) ?? 0
    }

    private final class DownloadActivityMonitor {
        private let lock = NSLock()
        let startUptime: TimeInterval
        private let activityClock: (() -> TimeInterval)?
        private var lastActivityUptime: TimeInterval
        private var lastObservedBytes: Int64 = 0

        init(activityClock: (() -> TimeInterval)?) {
            let now = ProcessInfo.processInfo.systemUptime
            self.startUptime = now
            self.activityClock = activityClock
            self.lastActivityUptime = activityClock?() ?? now
        }

        func recordActivity() {
            lock.lock()
            lastActivityUptime = activityClock?() ?? ProcessInfo.processInfo.systemUptime
            lock.unlock()
        }

        func wait(
            task: URLSessionTask,
            outcome: BlockingResult<DownloadRequestResult>,
            inactivityTimeout: TimeInterval,
            overallTimeout: TimeInterval
        ) -> DownloadRequestResult? {
            let retries = Thread.current.threadDictionary[CapgoUpdater.manifestProbeKey] as? ManifestRetries
            var completedResult: DownloadRequestResult?
            while completedResult == nil {
                lock.lock()
                let currentBytes = task.countOfBytesReceived
                let now = ProcessInfo.processInfo.systemUptime
                let activityNow = activityClock?() ?? now
                if currentBytes > lastObservedBytes {
                    lastObservedBytes = currentBytes
                    lastActivityUptime = max(lastActivityUptime, activityNow)
                }
                let inactivityElapsed = max(0, activityNow - lastActivityUptime)
                lock.unlock()
                let overallElapsed = now - startUptime
                let remainingInactivity = inactivityTimeout - inactivityElapsed
                // A sibling answer removes the outage cap without resetting the normal resource timeout.
                let remainingOverall = min(overallTimeout - overallElapsed, retries?.remainingProbeTime() ?? .infinity)
                if remainingInactivity <= 0 || remainingOverall <= 0 {
                    break
                }
                let waitSlice = min(0.5, min(remainingInactivity, remainingOverall))
                if let value = outcome.wait(timeout: waitSlice) {
                    completedResult = value
                }
            }
            if completedResult == nil, !outcome.markTimedOut(), let value = outcome.currentValue() {
                completedResult = value
            }
            return completedResult
        }
    }

    func performDownloadRequest(
        _ request: URLRequest,
        label: String,
        resumeData: Data? = nil,
        onProgress: ((Int64, Int64) -> Void)? = nil
    ) -> DownloadRequestResult {
        if let schemeError = checkAllowedScheme(request.url) {
            return DownloadRequestResult(fileURL: nil, response: nil, error: schemeError, timedOut: false)
        }
        if resumeData == nil,
           let plan = Thread.current.threadDictionary[Self.streamingTransferPlanKey] as? StreamingTransferPlan {
            return performStreamingDataRequest(request, plan: plan, label: label, onProgress: onProgress)
        }
        let inactivityTimeout = downloadInactivityTimeoutOverride ?? max(self.timeout + 5, 10)
        let overallTimeout = min(Self.maxDownloadResourceTimeout, downloadOverallTimeoutOverride ?? Self.maxDownloadResourceTimeout)
        let outcome = BlockingResult<DownloadRequestResult>()
        let temporaryDownloadURL = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let completion: (URL?, URLResponse?, Error?) -> Void = { location, response, error in
            // If the waiter already timed out, skip moving `location` so no orphaned temp file is left in tmp/.
            if outcome.isTimedOut {
                if let location {
                    try? FileManager.default.removeItem(at: location)
                }
                return
            }
            // URLSession deletes `location` once this handler returns, so move it synchronously here.
            var movedFileURL: URL?
            var resultError: Error?
            var resultResumeData: Data?
            if let error {
                resultError = NetworkError.sessionTaskFailed(error)
                resultResumeData = (error as NSError).userInfo[NSURLSessionDownloadTaskResumeData] as? Data
            } else if let location {
                do {
                    let fileManager = FileManager.default
                    try fileManager.createDirectory(
                        at: temporaryDownloadURL.deletingLastPathComponent(),
                        withIntermediateDirectories: true,
                        attributes: nil
                    )
                    self.removeFileIfPresent(at: temporaryDownloadURL)
                    try fileManager.moveItem(at: location, to: temporaryDownloadURL)
                    movedFileURL = temporaryDownloadURL
                } catch {
                    resultError = NetworkError.downloadedFileMoveFailed(error, source: location, destination: temporaryDownloadURL)
                }
            }
            let stored = outcome.complete(DownloadRequestResult(
                fileURL: movedFileURL, response: response as? HTTPURLResponse, error: resultError,
                timedOut: false, resumeData: resultResumeData
            ))
            if !stored, let movedFileURL {
                try? FileManager.default.removeItem(at: movedFileURL)
            }
        }
        let request = Self.preferHTTP3(request, enabled: self.http3Enabled)
        let taskTracker = Thread.current.threadDictionary[Self.manifestTaskTrackerKey] as? ActiveDownloadTaskTracker
        let downloadTask = resumeData.map { self.urlSession.downloadTask(withResumeData: $0, completionHandler: completion) }
            ?? self.urlSession.downloadTask(with: request, completionHandler: completion)
        if Self.shouldCollectDownloadMetrics(for: request.url, manifest: taskTracker != nil) {
            downloadTask.delegate = self.downloadMetricsDelegate
        }
        taskTracker?.register(downloadTask)
        defer {
            taskTracker?.unregister(downloadTask)
        }
        let resumedBytes = Self.rangeRequestStartBytes(request)
        // Tests can drive inactivity independently of simulator scheduling. The overall
        // deadline always uses real uptime, even if the test clock stops advancing.
        let monitor = DownloadActivityMonitor(activityClock: downloadActivityClockOverride)
        let progressObservation = downloadTask.progress.observe(\.fractionCompleted, options: [.new]) { progress, _ in
            monitor.recordActivity()
            guard let progressHandler = onProgress,
                  let httpResponse = downloadTask.response as? HTTPURLResponse,
                  (200..<300).contains(httpResponse.statusCode) else {
                return
            }
            let responseExpected = httpResponse.expectedContentLength
            let taskExpected = downloadTask.countOfBytesExpectedToReceive
            let expected = responseExpected > 0
                ? responseExpected
                : (taskExpected > 0 ? taskExpected : progress.totalUnitCount)
            let taskReceived = downloadTask.countOfBytesReceived
            let received: Int64
            if progress.fractionCompleted >= 1.0 && expected > 0 {
                received = expected
            } else if progress.totalUnitCount == expected && progress.completedUnitCount > taskReceived {
                received = min(expected, progress.completedUnitCount)
            } else if taskReceived > 0 {
                received = expected > 0 ? min(expected, taskReceived) : taskReceived
            } else if expected > 0 && progress.fractionCompleted > 0 {
                received = min(expected, Int64((progress.fractionCompleted * Double(expected)).rounded()))
            } else {
                received = progress.completedUnitCount
            }
            if expected > 0 && received >= 0 {
                let baseline = Self.shouldAppendHttpBody(statusCode: httpResponse.statusCode, existingBytes: resumedBytes)
                    ? resumedBytes
                    : 0
                progressHandler(baseline + received, baseline + expected)
            }
        }
        defer {
            progressObservation.invalidate()
        }
        downloadTask.resume()

        let completedResult = monitor.wait(
            task: downloadTask,
            outcome: outcome,
            inactivityTimeout: inactivityTimeout,
            overallTimeout: overallTimeout
        )

        guard let completed = completedResult else {
            let resumeLock = NSLock()
            var capturedResumeData: Data?
            let resumeSemaphore = DispatchSemaphore(value: 0)
            downloadTask.cancel { data in
                resumeLock.lock()
                capturedResumeData = data
                resumeLock.unlock()
                resumeSemaphore.signal()
            }
            let remainingOverall = overallTimeout - (ProcessInfo.processInfo.systemUptime - monitor.startUptime)
            let resumeWait = min(2.0, max(0, remainingOverall))
            if resumeWait > 0 {
                _ = resumeSemaphore.wait(timeout: .now() + resumeWait)
            }
            resumeLock.lock()
            let resumeDataOut = capturedResumeData
            resumeLock.unlock()
            let elapsed = Int(ProcessInfo.processInfo.systemUptime - monitor.startUptime)
            logger.error("\(label) timed out after \(elapsed)s (inactivity limit \(Int(inactivityTimeout))s)")
            return DownloadRequestResult(
                fileURL: nil,
                response: nil,
                error: nil,
                timedOut: true,
                resumeData: resumeDataOut
            )
        }

        let timedOut = isTimedOutError(completed.error)
        if timedOut {
            logger.error("\(label) timed out after \(Int(inactivityTimeout))s")
        }

        return DownloadRequestResult(
            fileURL: existingDownloadFileURL(completed.fileURL, fallback: temporaryDownloadURL),
            response: completed.response,
            error: completed.error,
            timedOut: timedOut,
            resumeData: completed.resumeData
        )
    }

    private func existingDownloadFileURL(_ fileURL: URL?, fallback: URL) -> URL? {
        let fileManager = FileManager.default
        if let fileURL, fileManager.fileExists(atPath: fileURL.path) {
            return fileURL
        }
        return fileManager.fileExists(atPath: fallback.path) ? fallback : nil
    }

    static func shouldAppendHttpBody(statusCode: Int, existingBytes: Int64) -> Bool {
        existingBytes > 0 && statusCode == 206
    }

    static func safePartialToken(_ fileName: String) -> String {
        CryptoCipher.shortPathKey(fileName)
    }

    /// Scoped to one download so concurrent downloads of the same file never write one partial.
    static func manifestPartialURL(cacheFolder: URL, downloadId: String, hash: String, fileName: String) -> URL {
        let owner = CryptoCipher.shortPathKey(downloadId)
        let token = safePartialToken(fileName)
        if isSafeCacheHash(hash) && hash.count == 64 {
            return cacheFolder.appendingPathComponent("partial_\(owner)_\(hash)_\(token).tmp", isDirectory: false)
        }
        let digest = CryptoCipher.shortPathKey("\(hash)|\(fileName)")
        return cacheFolder.appendingPathComponent("partial_\(owner)_\(digest)_\(token).tmp", isDirectory: false)
    }

    private func removePartialManifestBundleDirectory(_ destFolder: URL) {
        guard FileManager.default.fileExists(atPath: destFolder.path) else {
            return
        }
        do {
            try FileManager.default.removeItem(at: destFolder)
        } catch {
            logger.error("Failed to remove partial manifest bundle directory")
            logger.debug("Path: \(destFolder.path), Error: \(error.localizedDescription)")
        }
    }

    /// Strict matcher for the app-shared Documents directory: only legacy updater package/metadata files.
    static func isLegacyDocumentsUpdaterTempFileName(_ fileName: String) -> Bool {
        return (fileName.hasPrefix("package_") && fileName.hasSuffix(".tmp")) ||
            (fileName.hasPrefix("update_") && fileName.hasSuffix(".dat"))
    }

    /// Matcher for updater-owned storage (`Caches/capgo_downloads`).
    static func isStaleUpdaterTempFileName(_ fileName: String) -> Bool {
        return isLegacyDocumentsUpdaterTempFileName(fileName) ||
            (fileName.hasPrefix("partial_") && fileName.hasSuffix(".tmp") && !isZipPartialFileName(fileName)) ||
            (fileName.hasPrefix("capgo-aes-") && fileName.hasSuffix(".tmp")) ||
            (fileName.hasPrefix("capgo-br-") && fileName.hasSuffix(".tmp")) ||
            (fileName.hasPrefix("capgo-cache-") && fileName.hasSuffix(".tmp")) ||
            (fileName.hasPrefix("capgo-link-") && fileName.hasSuffix(".tmp")) ||
            fileName.hasPrefix("work_")
    }

    static func cleanupOldManifestPartials(in cacheFolder: URL, cutoff: Date = Date().addingTimeInterval(-3600)) {
        // Stream names so the common case (thousands of cached assets) needs no URLs or metadata.
        guard let directory = opendir(cacheFolder.path) else {
            return
        }
        defer { closedir(directory) }
        let descriptor = dirfd(directory)

        while let entry = readdir(directory) {
            let length = Int(entry.pointee.d_namlen)
            let name = withUnsafeBytes(of: &entry.pointee.d_name) {
                String(bytes: $0.prefix(length), encoding: .utf8)
            }
            guard let name, isStaleUpdaterTempFileName(name) else {
                continue
            }
            autoreleasepool {
                let url = cacheFolder.appendingPathComponent(name, isDirectory: false)
                guard let values = try? url.resourceValues(forKeys: [.isHiddenKey, .contentModificationDateKey]),
                      values.isHidden == false, let modified = values.contentModificationDate, modified < cutoff else {
                    return
                }
                // Skip changed inodes and links. Unlike removeItem, unlinkat cannot recursively
                // delete a directory even if the entry changes after the metadata check.
                var info = stat()
                guard fstatat(descriptor, name, &info, AT_SYMLINK_NOFOLLOW) == 0,
                      info.st_ino == entry.pointee.d_ino, info.st_mode & S_IFMT == S_IFREG else {
                    return
                }
                _ = unlinkat(descriptor, name, 0)
            }
        }
    }

    func storeDownloadedFile(_ downloadedFileURL: URL, at tempPath: URL, existingBytes: Int64, response: HTTPURLResponse?) throws {
        let fileManager = FileManager.default
        if Self.shouldAppendHttpBody(statusCode: response?.statusCode ?? 0, existingBytes: existingBytes) ||
            (existingBytes > 0 && response == nil) {
            let fileHandle = try FileHandle(forWritingTo: tempPath)
            defer {
                try? fileHandle.close()
            }
            try fileHandle.seek(toOffset: UInt64(existingBytes))
            let input = try FileHandle(forReadingFrom: downloadedFileURL)
            defer {
                try? input.close()
            }
            let chunkSize = CryptoCipher.copyBufferBytes()
            while true {
                let done: Bool = try autoreleasepool {
                    let chunk = try input.read(upToCount: chunkSize) ?? Data()
                    if chunk.isEmpty {
                        return true
                    }
                    try fileHandle.write(contentsOf: chunk)
                    return false
                }
                if done {
                    break
                }
            }
            try? fileManager.removeItem(at: downloadedFileURL)
            return
        }

        removeFileIfPresent(at: tempPath)
        try Self.moveDownload(to: tempPath, cacheFolder: cacheFolder) {
            try fileManager.moveItem(at: downloadedFileURL, to: tempPath)
        }
    }

    static func moveDownload(to tempPath: URL, cacheFolder: URL, move: () throws -> Void) throws {
        do {
            try move()
        } catch CocoaError.fileNoSuchFile where tempPath.deletingLastPathComponent().path == cacheFolder.path {
            // A sibling may already have restored the directory after the failed move.
            try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true)
            try move()
        }
    }

    private func persistPartialDownload(_ downloadResult: DownloadRequestResult, id: String, tempPath: URL, existingBytes: Int64) {
        guard let downloadedFileURL = downloadResult.fileURL else {
            return
        }
        guard FileManager.default.fileExists(atPath: downloadedFileURL.path) else {
            return
        }
        if let statusCode = downloadResult.response?.statusCode, statusCode < 200 || statusCode >= 300 {
            return
        }

        do {
            try storeDownloadedFile(downloadedFileURL, at: tempPath, existingBytes: existingBytes, response: downloadResult.response)
            logger.info("Stored partial download for retry")
        } catch {
            logger.error("Failed to store partial download")
            logger.debug("Path: \(downloadedFileURL.path), Error: \(error)")
        }
    }

    deinit {
        shutdown()
        // Alamofire's Session invalidated its URLSession on deinit; keep releasing the session the same way.
        cachedUrlSession?.invalidateAndCancel()
    }

    public func shutdown() {
        statsQueueLock.lock()
        if statsStopped {
            statsQueueLock.unlock()
            return
        }
        statsStopped = true
        let timer = statsFlushTimer
        statsFlushTimer = nil
        statsQueueLock.unlock()

        extractedHashesLock.withLock {
            extractedHashesByBundleId.removeAll()
        }

        if let timer {
            if Thread.isMainThread {
                timer.invalidate()
            } else {
                DispatchQueue.main.async {
                    timer.invalidate()
                }
            }
        }

        // Write the final shutdown snapshot directly under statsPersistLock on the calling thread.
        // Calling statsPersistQueue.sync here would deadlock if deinit runs on statsPersistQueue;
        // statsStopped is already true so queued saves that start later skip writing while any active
        // save finishes before releasing statsPersistLock.
        statsPersistLock.lock()
        defer { statsPersistLock.unlock() }
        persistStatsQueueLocked()
    }

    private func calcTotalPercent(percent: Int, min: Int, max: Int) -> Int {
        return (percent * (max - min)) / 100 + min
    }

    private func randomString(length: Int) -> String {
        let letters: String = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return String((0..<length).map { _ in letters.randomElement()! })
    }

    private func requireSessionKeyForEncryptedUpdate(sessionKey: String, versionName: String? = nil) throws {
        if !self.publicKey.isEmpty && !CryptoCipher.isValidSessionKey(sessionKey) {
            logger.error("Public key present but no valid session key provided")
            self.sendStats(action: "session_key_required", versionName: versionName)
            throw NSError(
                domain: "CapgoUpdater",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Session key required when public key is present"]
            )
        }
    }

    /// Pure version-floor predicate with no logging or stats side effects, for restore eligibility checks.
    func isVersionBelowBuiltin(_ version: String) -> Bool {
        guard self.builtinMinimum,
              let order = CapgoSemanticVersion.compareNumericCore(version, self.versionBuild) else {
            return false
        }
        return order == .orderedAscending
    }

    /// `builtinMinimum`: refuse any bundle version lower than the native app version (`versionBuild`).
    /// Versions that do not parse as semver skip the check so odd native version strings never block updates.
    /// Consecutive identical rejections report one stat per updater instance; every attempt still validates and throws.
    func requireVersionNotBelowBuiltin(_ version: String) throws {
        guard self.builtinMinimum else {
            _ = self.recordVersionFloorRejection(nil)
            return
        }
        // Only major.minor.patch matter: a prerelease bundle at the native version is not a rollback.
        // Components are compared without an Int limit, like Android.
        guard let order = CapgoSemanticVersion.compareNumericCore(version, self.versionBuild) else {
            _ = self.recordVersionFloorRejection(nil)
            logger?.debug("builtinMinimum skipped: cannot parse bundle version \(version) or native version \(self.versionBuild)")
            return
        }
        if order == .orderedAscending {
            let message = "Bundle version \(version) is below native version \(self.versionBuild) (builtinMinimum)"
            logger?.error(message)
            // Latch only a stat that will be queued, so a rejection dropped by preview or a missing stats URL
            // is still reported once stats become available.
            if self.canQueueStats() && self.recordVersionFloorRejection(message) {
                self.sendStats(action: "version_below_native", versionName: version)
            }
            throw NSError(
                domain: "CapgoUpdater",
                code: 8,
                userInfo: [NSLocalizedDescriptionKey: message]
            )
        }
        _ = self.recordVersionFloorRejection(nil)
    }

    private func isStatsStopped() -> Bool {
        statsQueueLock.lock()
        defer { statsQueueLock.unlock() }
        return statsStopped
    }

    /// Whether `sendStats` would queue an event right now (not stopped, not previewing, stats URL set).
    func canQueueStats() -> Bool {
        #if CAPGO_UPDATER_PREVIEW
        return !isStatsStopped() && !previewSession && !statsUrl.isEmpty
        #else
        return !isStatsStopped() && !statsUrl.isEmpty
        #endif
    }

    /// Records the latest rejection atomically and returns whether it needs a stat. Nil clears the last rejection.
    private func recordVersionFloorRejection(_ message: String?) -> Bool {
        versionFloorRejectionLock.lock()
        defer { versionFloorRejectionLock.unlock() }
        let shouldReport = message != nil && lastVersionFloorRejection != message
        lastVersionFloorRejection = message
        return shouldReport
    }

    public func setPublicKey(_ publicKey: String) {
        // Empty string means no encryption - proceed normally
        if publicKey.isEmpty {
            self.publicKey = ""
            self.cachedKeyId = nil
            return
        }

        // Non-empty: must be a valid RSA key or crash
        #if CAPGO_UPDATER_ENCRYPTION
        guard RSAPublicKey.load(rsaPublicKey: publicKey) != nil else {
            fatalError("Invalid public key in capacitor.config.json: failed to parse RSA key. Remove the key or provide a valid PEM-formatted RSA public key.")
        }
        #else
        logger?.error("Encryption requires publicKey to be set in capacitor.config before running cap sync; encrypted updates will fail closed")
        #endif

        self.publicKey = publicKey
        self.cachedKeyId = CryptoCipher.calcKeyId(publicKey: publicKey)
    }

    public func getKeyId() -> String? {
        return self.cachedKeyId
    }

    private var isDevEnvironment: Bool {
        #if DEBUG
        return true
        #else
        return false
        #endif
    }

    private func isProd() -> Bool {
        return !self.isDevEnvironment && !self.isAppStoreReceiptSandbox() && !self.hasEmbeddedMobileProvision()
    }

    private func installSource() -> String? {
        if isEmulator() || self.isDevEnvironment || self.hasEmbeddedMobileProvision() {
            return nil
        }
        guard let receiptURL = Bundle.main.appStoreReceiptURL else {
            return nil
        }
        if receiptURL.lastPathComponent == "sandboxReceipt" {
            return "testflight"
        }
        guard FileManager.default.fileExists(atPath: receiptURL.path) else {
            return nil
        }
        return "app_store"
    }

    /**
     * Checks if there is sufficient disk space for a download.
     * Matches Android behavior: 2x safety margin, throws "insufficient_disk_space"
     * - Parameter estimatedSize: The estimated size of the download in bytes. Defaults to 50MB.
     */
    /// 100KB per file, minimum 50MB.
    static func manifestDiskEstimate(fileCount: Int) -> Int64 {
        Int64(max(fileCount * 100 * 1024, 50 * 1024 * 1024))
    }

    /// Longest time spent looking for local files. Files not checked by then count as downloads.
    static let missingFilesCountLimit: TimeInterval = 5

    /// `manifestDiskEstimate` for the files that must be downloaded, plus the size of the builtin files, which are
    /// copied (their names are in `copied`). Cached and installed files are hard links. Reads local files: call it off
    /// the main thread, without a lock.
    func missingFilesDiskEstimate(
        manifest: [ManifestEntry], sessionKey: String, limit: TimeInterval = missingFilesCountLimit
    ) -> (missing: Int, bytes: Int64, copied: Set<String>) {
        let deadline = ProcessInfo.processInfo.systemUptime + limit
        let checkContext = makeMissingFilesCheckContext(manifestCount: manifest.count)
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: Self.missingFilesHashBufferBytes, alignment: 64)
        defer { buffer.deallocate() }
        let resolvedHashes = resolveManifestFileHashes(manifest: manifest, sessionKey: sessionKey)
        var missing = 0
        var copiedBytes: Int64 = 0
        var copied: Set<String> = []
        for (index, entry) in manifest.enumerated() {
            autoreleasepool {
                guard ProcessInfo.processInfo.systemUptime < deadline,
                      isManifestEntryAvailableLocally(
                        entry: entry,
                        fileHash: resolvedHashes[index],
                        context: checkContext,
                        hashBuffer: buffer,
                        onBuiltinMatch: {
                            copiedBytes += Int64((try? $0.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0)
                            if let fileName = entry.file_name { copied.insert(fileName) }
                        }
                      ) else {
                    missing += 1
                    return
                }
            }
        }
        logger.info("Low disk space: \(missing) of \(manifest.count) files need a download")
        return (missing, Self.manifestDiskEstimate(fileCount: missing) + copiedBytes, copied)
    }

    internal func availableDiskSpaceBytes(for path: String) throws -> Int64? {
        let attributes = try FileManager.default.attributesOfFileSystem(forPath: path)
        return attributes[.systemFreeSize] as? Int64
    }

    internal func checkDiskSpace(estimatedSize: Int64 = 50 * 1024 * 1024) throws {
        let fileManager = FileManager.default
        guard let documentDirectory = fileManager.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return
        }

        do {
            guard var freeSpace = try availableDiskSpaceBytes(for: documentDirectory.path) else {
                logger.warn("Could not determine free disk space, proceeding with download")
                return
            }

            let clampedEstimate = max(0, estimatedSize)
            let (requiredSpace, overflow) = clampedEstimate.multipliedReportingOverflow(by: 2)
            let effectiveRequired = overflow ? Int64.max : requiredSpace

            // Flush any background bundle/cache unlinks holding disk blocks before failing for low space.
            if freeSpace < effectiveRequired {
                if Self.hasPendingBundleDeletions() {
                    _ = Self.drainPendingBundleDeletions()
                }
                // Always re-sample on the low-space path: an unlink may have finished after the first reading.
                freeSpace = try availableDiskSpaceBytes(for: documentDirectory.path) ?? freeSpace
            }

            // Partials kept for a resume are a convenience: they must never be what blocks an update.
            if freeSpace < effectiveRequired, pruneZipPartials(keeping: 0) > 0 {
                freeSpace = try availableDiskSpaceBytes(for: documentDirectory.path) ?? freeSpace
            }
            if freeSpace < effectiveRequired {
                logger.error("Insufficient disk space. Available: \(freeSpace), Required: \(effectiveRequired)")
                // Apple Privacy Manifest reason E174.1 prohibits transmitting disk-space-derived info off-device.
                throw CustomError.insufficientDiskSpace
            }
        } catch let error as CustomError {
            throw error
        } catch {
            logger.warn("Error checking disk space: \(error.localizedDescription)")
        }
    }

    private struct RemoteBlockResult {
        let blocked: Bool
        let error: String
        let message: String
    }

    /**
     * Handle HTTP 429 responses by honouring Retry-After / rateLimitResetAt.
     * All 429s use the same temporary client block — no sticky latch until restart.
     */
    private func checkAndHandleRateLimitResponse(
        statusCode: Int?,
        data: Data? = nil,
        response: HTTPURLResponse? = nil
    ) -> RemoteBlockResult {
        guard statusCode == 429 else {
            return RemoteBlockResult(blocked: false, error: "", message: "")
        }

        let parsed = parseRemoteError(from: data)
        let errorCode = parsed.error.isEmpty ? "too_many_requests" : parsed.error
        let message = parsed.message.isEmpty ? "Too many requests" : parsed.message

        let retryUntilMs = resolveRateLimitBlockedUntilMs(data: data, response: response)
        CapgoUpdater.recordRateLimitBlock(untilMs: retryUntilMs, error: errorCode, message: message)

        // Claim last, and only when there is somewhere to send it, so a 429 burst with no
        // stats URL does not claim and release the latch once per response.
        #if CAPGO_UPDATER_PREVIEW
        let allowRateLimitStat = !previewSession
        #else
        let allowRateLimitStat = true
        #endif
        if errorCode == "too_many_requests" && allowRateLimitStat && !statsUrl.isEmpty && CapgoUpdater.claimRateLimitStatistic() {
            DispatchQueue.global(qos: .utility).async {
                self.sendRateLimitStatistic()
            }
        }

        let nowMs = Date().timeIntervalSince1970 * 1000
        let retryAfter = CapgoUpdater.retryAfterSecondsForLog(untilMs: retryUntilMs, nowMs: nowMs)
        logger.warn("Received 429 (\(errorCode)). Honouring Retry-After: \(retryAfter)s.")
        return RemoteBlockResult(blocked: true, error: errorCode, message: message)
    }

    internal static func resetRateLimitStateForTesting() {
        rateLimitStateLock.lock()
        rateLimitBlockedUntilMs = 0
        rateLimitBlockedError = "too_many_requests"
        rateLimitBlockedMessage = "Too many requests"
        rateLimitStatisticSent = false
        rateLimitStateLock.unlock()
    }

    /// Stores the block deadline and its metadata together, keeping the longest deadline
    /// so a concurrent 429 with a shorter window cannot cut the block short.
    private static func recordRateLimitBlock(untilMs: Double, error: String, message: String) {
        rateLimitStateLock.lock()
        defer { rateLimitStateLock.unlock() }
        if untilMs > rateLimitBlockedUntilMs {
            rateLimitBlockedUntilMs = untilMs
            rateLimitBlockedError = error
            rateLimitBlockedMessage = message
        } else if rateLimitBlockedUntilMs <= 0 {
            rateLimitBlockedError = error
            rateLimitBlockedMessage = message
        }
    }

    /// Seconds left in the block, clamped and finite so the Int conversion can never trap.
    private static func retryAfterSecondsForLog(untilMs: Double, nowMs: Double) -> Int {
        let seconds = ((untilMs - nowMs) / 1000).rounded(.up)
        guard seconds.isFinite, seconds > 0 else {
            return 0
        }
        return Int(min(seconds, maxRateLimitWindowMs / 1000))
    }

    /// Returns true for the first 429 only, so the rate-limit statistic is sent once.
    private static func claimRateLimitStatistic() -> Bool {
        rateLimitStateLock.lock()
        defer { rateLimitStateLock.unlock() }
        if rateLimitStatisticSent {
            return false
        }
        rateLimitStatisticSent = true
        return true
    }

    /// Gives the claim back when the statistic never made it out, so a later 429 can retry it.
    private static func releaseRateLimitStatisticClaim() {
        rateLimitStateLock.lock()
        defer { rateLimitStateLock.unlock() }
        rateLimitStatisticSent = false
    }

    private func parseRemoteError(from data: Data?) -> (error: String, message: String) {
        guard let data = data,
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return ("", "")
        }
        let error = json["error"] as? String ?? ""
        let message = json["message"] as? String ?? ""
        return (error, message)
    }

    private func resolveRateLimitBlockedUntilMs(data: Data?, response: HTTPURLResponse?) -> Double {
        let nowMs = Date().timeIntervalSince1970 * 1000
        let candidate = rawRateLimitDeadlineMs(data: data, response: response, nowMs: nowMs)
        // NaN and past deadlines mean "no client-side block"; anything further out is capped.
        guard candidate > nowMs else {
            return 0
        }
        return min(candidate, nowMs + CapgoUpdater.maxRateLimitWindowMs)
    }

    private func rawRateLimitDeadlineMs(data: Data?, response: HTTPURLResponse?, nowMs: Double) -> Double {
        if let header = response?.value(forHTTPHeaderField: "Retry-After")?.trimmingCharacters(in: .whitespacesAndNewlines),
           let seconds = Double(header), seconds >= 0 {
            return nowMs + seconds * 1000
        }

        if let data = data,
           let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let moreInfo = json["moreInfo"] as? [String: Any]
            if let retryAfter = (moreInfo?["retryAfterSeconds"] as? NSNumber)?.doubleValue
                ?? (json["retryAfterSeconds"] as? NSNumber)?.doubleValue,
               retryAfter >= 0 {
                return nowMs + retryAfter * 1000
            }
            if let resetAt = (moreInfo?["rateLimitResetAt"] as? NSNumber)?.doubleValue
                ?? (json["rateLimitResetAt"] as? NSNumber)?.doubleValue {
                return resetAt
            }
        }

        // No retry hint — do not hold a client-side block; allow immediate retry to the worker
        return 0
    }

    private func isRemoteBlocked() -> Bool {
        CapgoUpdater.rateLimitStateLock.lock()
        defer { CapgoUpdater.rateLimitStateLock.unlock() }
        if CapgoUpdater.rateLimitBlockedUntilMs <= 0 {
            return false
        }
        if Date().timeIntervalSince1970 * 1000 >= CapgoUpdater.rateLimitBlockedUntilMs {
            CapgoUpdater.rateLimitBlockedUntilMs = 0
            return false
        }
        return true
    }

    private func remoteBlockedClientError() -> (error: String, message: String) {
        CapgoUpdater.rateLimitStateLock.lock()
        defer { CapgoUpdater.rateLimitStateLock.unlock() }
        return (CapgoUpdater.rateLimitBlockedError, CapgoUpdater.rateLimitBlockedMessage)
    }

    private func statsWaitTimeout() -> TimeInterval {
        return min(Self.maxDownloadResourceTimeout, statsRequestWaitTimeoutOverride ?? max(self.timeout + 5, 10))
    }

    /**
     * Send a synchronous statistic about rate limiting
     * Note: This method uses a semaphore to block until the request completes.
     * It MUST be called from a background queue to avoid blocking the main thread.
     */
    private func sendRateLimitStatistic() {
        guard !statsUrl.isEmpty else {
            // The URL was cleared after the claim was taken; nothing went out, so hand it back.
            CapgoUpdater.releaseRateLimitStatisticClaim()
            return
        }

        let current = getCurrentBundle()
        var parameters = createInfoObject()
        parameters.action = "rate_limit_reached"
        parameters.version_name = current.getVersionName()
        parameters.old_version_name = ""

        // Send synchronously using semaphore (safe because we're on a background queue)
        let semaphore = DispatchSemaphore(value: 0)
        let waitTimeout = statsWaitTimeout()
        let finishedLock = NSLock()
        var completed = false
        let parameterValues = parameters.toParameters()
        let task = self.sendJSONPost(urlString: self.statsUrl, completionQueue: nil, body: {
            guard JSONSerialization.isValidJSONObject(parameterValues) else {
                throw NetworkError.bodyEncodingFailed(nil)
            }
            return try JSONSerialization.data(withJSONObject: parameterValues)
        }, completion: { _, response, error in
            finishedLock.lock()
            let alreadyTimedOut = completed
            completed = true
            finishedLock.unlock()
            if alreadyTimedOut {
                return
            }
            let statusCode = response?.statusCode
            if let error {
                CapgoUpdater.releaseRateLimitStatisticClaim()
                self.logger.error("Error sending rate limit statistic")
                self.logger.debug("Error: \(error.localizedDescription)")
            } else if (200...299).contains(statusCode ?? 0) {
                self.logger.info("Rate limit statistic sent")
            } else {
                CapgoUpdater.releaseRateLimitStatisticClaim()
                self.logger.error("Error sending rate limit statistic")
                self.logger.debug("Response code: \(statusCode.map(String.init) ?? "nil")")
            }
            semaphore.signal()
        })
        if semaphore.wait(timeout: .now() + waitTimeout) == .timedOut {
            finishedLock.lock()
            let alreadyFinished = completed
            completed = true
            finishedLock.unlock()
            if !alreadyFinished {
                task?.cancel()
                CapgoUpdater.releaseRateLimitStatisticClaim()
                self.logger.error("Rate limit statistic request timed out after \(Int(waitTimeout))s")
            }
        }
    }

    // MARK: Private
    private func hasEmbeddedMobileProvision() -> Bool {
        guard Bundle.main.path(forResource: "embedded", ofType: "mobileprovision") == nil else {
            return true
        }
        return false
    }

    private func isAppStoreReceiptSandbox() -> Bool {

        if isEmulator() {
            return false
        } else {
            guard let url: URL = Bundle.main.appStoreReceiptURL else {
                return false
            }
            guard url.lastPathComponent == "sandboxReceipt" else {
                return false
            }
            return true
        }
    }

    private func isEmulator() -> Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }
    // Persistent path /var/mobile/Containers/Data/Application/8C0C07BE-0FD3-4FD4-B7DF-90A88E12B8C3/Library/NoCloud/ionic_built_snapshots/FOLDER
    // Hot Reload path /var/mobile/Containers/Data/Application/8C0C07BE-0FD3-4FD4-B7DF-90A88E12B8C3/Documents/FOLDER
    // Normal /private/var/containers/Bundle/Application/8C0C07BE-0FD3-4FD4-B7DF-90A88E12B8C3/App.app/public

    private func prepareFolder(source: URL) throws {
        if !FileManager.default.fileExists(atPath: source.path) {
            do {
                try FileManager.default.createDirectory(atPath: source.path, withIntermediateDirectories: true, attributes: nil)
            } catch {
                logger.error("Cannot create directory")
                logger.debug("Directory path: \(source.path)")
                throw CustomError.cannotCreateDirectory
            }
        }
    }

    private func deleteFolder(source: URL) throws {
        do {
            try FileManager.default.removeItem(atPath: source.path)
        } catch {
            logger.error("File not removed")
            logger.debug("Path: \(source.path)")
            throw CustomError.cannotDeleteDirectory
        }
    }

    private func unflatFolder(source: URL, dest: URL) throws -> String? {
        let index: URL = source.appendingPathComponent("index.html")
        do {
            // A root index rules out promotion. Still try listing unreadable roots so permission errors propagate.
            let hasIndex = FileManager.default.fileExists(atPath: index.path)
            let files = hasIndex && FileManager.default.isReadableFile(atPath: source.path)
                ? []
                : try FileManager.default.contentsOfDirectory(atPath: source.path)
            if !hasIndex && files.count == 1 && source.appendingPathComponent(files[0]).isDirectory {
                try FileManager.default.moveItem(at: source.appendingPathComponent(files[0]), to: dest)
                return files[0]
            } else {
                try FileManager.default.moveItem(at: source, to: dest)
                return nil
            }
        } catch {
            logger.error("File not moved")
            logger.debug("Source: \(source.path), Dest: \(dest.path)")
            throw CustomError.cannotUnflat
        }
    }

    private func resolveZipEntryNormalized(path: String) throws -> (path: String, isASCII: Bool) {
        do {
            return try Self.normalizeLexicalRelativePath(path)
        } catch SecurePathError.windowsPath {
            logger.error("Unzip failed: Windows path not supported")
            logger.debug("Invalid path: \(path)")
            self.sendStats(action: "windows_path_fail")
            throw CustomError.cannotUnzip
        } catch {
            self.sendStats(action: "canonical_path_fail")
            throw CustomError.cannotUnzip
        }
    }

    private func resolveZipEntry(path: String, root: PathRoot) throws -> URL {
        do {
            return try Self.resolvePathInsideDirectory(root: root, relativePath: path)
        } catch SecurePathError.windowsPath {
            logger.error("Unzip failed: Windows path not supported")
            logger.debug("Invalid path: \(path)")
            self.sendStats(action: "windows_path_fail")
            throw CustomError.cannotUnzip
        } catch {
            self.sendStats(action: "canonical_path_fail")
            throw CustomError.cannotUnzip
        }
    }

    // Symlink targets are paths; anything bigger than this is not a legitimate link.
    private static let maxZipSymlinkTargetBytes = 64 * 1024

    /// A zip symlink target must be a relative path without `..`, so a link can only point further down.
    /// A lexical check alone is not enough: with `m -> .`, the target `m/..` normalizes to the link folder but
    /// physically resolves to its parent.
    static func isSafeZipSymlinkTarget(_ target: String) -> Bool {
        if target.isEmpty || target.utf8.contains(0x00) || target.utf8.contains(0x5C) {
            return false
        }
        if (target as NSString).isAbsolutePath {
            return false
        }
        return !containsPathTraversalSegment(target)
    }

    private static func realPath(_ path: String) -> String? {
        guard let resolved = Darwin.realpath(path, nil) else {
            return nil
        }
        defer { free(resolved) }
        return String(cString: resolved)
    }

    /// Resolves symlinks on the deepest existing ancestor of `url` and throws when it is outside `root`.
    /// Run before creating anything, so a symlinked folder can never redirect a write out of the bundle.
    static func assertPhysicallyInsideDirectory(_ url: URL, root: URL) throws {
        guard let rootPath = realPath(root.path) else {
            throw SecurePathError.pathTraversal
        }
        let normalizedRoot = rootPath.hasSuffix("/") ? rootPath : "\(rootPath)/"
        var candidate = url.standardizedFileURL.path
        while true {
            if let resolved = realPath(candidate) {
                if resolved != rootPath && !Self.pathHasUTF8Prefix(resolved, prefix: normalizedRoot) {
                    throw SecurePathError.pathTraversal
                }
                return
            }
            let parent = (candidate as NSString).deletingLastPathComponent
            if parent == candidate || parent.isEmpty {
                throw SecurePathError.pathTraversal
            }
            candidate = parent
        }
    }

    private static func posixError(_ code: Int32) -> POSIXError {
        POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
    }

    /// Returns the on-disk path of an open descriptor, which keeps the volume's own spelling of each name.
    private static func descriptorPath(_ descriptor: Int32) -> String? {
        var buffer = [CChar](repeating: 0, count: Int(MAXPATHLEN))
        guard Darwin.fcntl(descriptor, F_GETPATH, &buffer) != -1 else { return nil }
        return String(cString: buffer)
    }

    private static func isPhysicallyInside(_ path: String, rootRealPath: String) -> Bool {
        let prefix = rootRealPath.hasSuffix("/") ? rootRealPath : "\(rootRealPath)/"
        return path == rootRealPath || pathHasUTF8Prefix(path, prefix: prefix)
    }

    /// Last path component, split on UTF-8 `/` so a combining mark after the slash stays in the name.
    private static func lastRelativeComponent(_ relativePath: String) -> String {
        let utf8 = relativePath.utf8
        guard let lastSlash = utf8.lastIndex(of: 0x2F) else { return relativePath }
        return String(relativePath[utf8.index(after: lastSlash)...])
    }

    /// Finds the on-disk spelling of `name` in an open directory. Lookup-by-name can miss a case
    /// variant that create still treats as the same entry.
    private static func onDiskName(in descriptor: Int32, matching name: String) throws -> String? {
        let dupFd = Darwin.dup(descriptor)
        guard dupFd >= 0 else { throw posixError(errno) }
        guard let directory = Darwin.fdopendir(dupFd) else {
            Darwin.close(dupFd)
            throw posixError(errno)
        }
        defer { Darwin.closedir(directory) }
        Darwin.rewinddir(directory)
        let wanted = fastCaseFolded(name)
        // Foundation's case folding misses some pairs APFS folds (e.g. U+1C80 and U+0432), so keep a
        // fallback that compares scalar case mappings; accept it only when it identifies one entry.
        let wantedMapped = caseMappingFolded(name)
        var mappedMatches: [String] = []
        while let entry = Darwin.readdir(directory) {
            let length = Int(entry.pointee.d_namlen)
            let entryName = withUnsafeBytes(of: &entry.pointee.d_name) {
                String(bytes: $0.prefix(length), encoding: .utf8)
            }
            guard let entryName, entryName != ".", entryName != ".." else { continue }
            if fastCaseFolded(entryName) == wanted {
                return entryName
            }
            if mappedMatches.count < 2, caseMappingFolded(entryName) == wantedMapped {
                mappedMatches.append(entryName)
            }
        }
        return mappedMatches.count == 1 ? mappedMatches[0] : nil
    }

    private static func caseMappingFolded(_ value: String) -> String {
        value.decomposedStringWithCanonicalMapping.uppercased().lowercased()
    }

    /// Opens `name` as a directory under `descriptor`, falling back to the on-disk spelling after `ENOENT`.
    private static func openDirectoryComponent(_ descriptor: Int32, name: String, rootRealPath: inout String?, root: URL) throws -> Int32 {
        var next = Darwin.openat(descriptor, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        var openedName = name
        if next < 0 && errno == ENOENT, let actual = try onDiskName(in: descriptor, matching: name) {
            openedName = actual
            next = Darwin.openat(descriptor, actual, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        }
        // With O_DIRECTORY a symlink fails as ELOOP or ENOTDIR; a regular file fails again below.
        if next < 0 && (errno == ELOOP || errno == ENOTDIR) {
            next = Darwin.openat(descriptor, openedName, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
            if next >= 0 {
                if rootRealPath == nil { rootRealPath = realPath(root.path) }
                guard let rootReal = rootRealPath, let actual = descriptorPath(next), isPhysicallyInside(actual, rootRealPath: rootReal) else {
                    Darwin.close(next)
                    throw SecurePathError.pathTraversal
                }
            }
        }
        guard next >= 0 else { throw posixError(errno) }
        return next
    }

    /// Creates each component of `relativePath` under `root` with `mkdirat` and `openat`.
    ///
    /// Stat-by-name is not trusted: on some volumes (the iOS Simulator on CI) a case variant such as `root`
    /// for an existing `Root` is missed by `stat` while `mkdir` still reports `EEXIST`. An existing entry is
    /// accepted only when it opens as a directory without following a symlink. A symlink that an earlier
    /// ZIP entry created is followed only when its on-disk target stays inside `root`, as before.
    @discardableResult
    static func createDirectoriesNoFollow(root: URL, relativePath: String) throws -> URL {
        var descriptor = Darwin.open(root.path, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
        guard descriptor >= 0 else { throw posixError(errno) }
        defer { Darwin.close(descriptor) }
        var rootRealPath: String?
        // Directory URL so relative symlink targets resolve against it, not its parent.
        var resolved = URL(fileURLWithPath: root.path, isDirectory: true)
        // Split on UTF-8 bytes like `normalizeLexicalRelativePath`: `/\u{0301}` is one Swift `Character`.
        for segment in relativePath.utf8.split(separator: 0x2F) {
            let component = Substring(segment)
            if component == "." { continue }
            if component == ".." { throw SecurePathError.pathTraversal }
            let name = String(component)
            if Darwin.mkdirat(descriptor, name, 0o755) != 0 && errno != EEXIST {
                throw posixError(errno)
            }
            let next = try openDirectoryComponent(descriptor, name: name, rootRealPath: &rootRealPath, root: root)
            Darwin.close(descriptor)
            descriptor = next
            if let actual = descriptorPath(next) {
                resolved = URL(fileURLWithPath: actual, isDirectory: true)
            } else {
                resolved = resolved.appendingPathComponent(name, isDirectory: true)
            }
        }
        return resolved
    }

    /// Removes the entry the volume resolves `url` to, without following a final symlink.
    /// A directory is removed by its on-disk name, which stat-by-name on a case variant may not find.
    static func removeEntryNoFollow(at url: URL, root: URL) throws {
        var target = url
        if Darwin.unlink(target.path) == 0 { return }
        var code = errno
        if code == ENOENT {
            target = try resolvedEntryURL(for: url)
            if Darwin.unlink(target.path) == 0 { return }
            code = errno
        }
        guard code == EPERM || code == EISDIR else { throw posixError(code) }
        var descriptor = Darwin.open(target.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        if descriptor < 0 && errno == ENOENT {
            target = try resolvedEntryURL(for: url)
            descriptor = Darwin.open(target.path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC)
        }
        guard descriptor >= 0 else { throw posixError(errno) }
        let actual = descriptorPath(descriptor)
        Darwin.close(descriptor)
        guard let actual, let rootReal = realPath(root.path), actual != rootReal,
              isPhysicallyInside(actual, rootRealPath: rootReal) else {
            throw SecurePathError.pathTraversal
        }
        try FileManager.default.removeItem(atPath: actual)
    }

    /// Rebuilds `url` with the parent directory and last component spelled as they exist on disk.
    private static func resolvedEntryURL(for url: URL) throws -> URL {
        let parent = url.deletingLastPathComponent()
        let descriptor = Darwin.open(parent.path, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
        guard descriptor >= 0 else { throw posixError(errno) }
        defer { Darwin.close(descriptor) }
        let parentPath = descriptorPath(descriptor) ?? parent.path
        guard let actual = try onDiskName(in: descriptor, matching: lastRelativeComponent(url.path)) else {
            throw posixError(ENOENT)
        }
        return URL(fileURLWithPath: parentPath).appendingPathComponent(actual)
    }

    /// Lexical check that `linkPath` stays inside `directory`. The link is resolved against the already
    /// standardized directory: `standardizedFileURL` strips `/private` only from paths that exist, so a
    /// `/private/var/...` parent (from `F_GETPATH`) and a not-yet-extracted target would otherwise differ.
    static func symlinkTargetStaysInDirectory(linkPath: String, directory: URL) -> Bool {
        let canonicalDir = directory.standardizedFileURL.path
        let base = URL(fileURLWithPath: canonicalDir, isDirectory: true)
        let isAbsolutePath = (linkPath as NSString).isAbsolutePath
        let linkURL = URL(fileURLWithPath: linkPath, relativeTo: isAbsolutePath ? nil : base)
        let canonicalPath = linkURL.standardizedFileURL.path
        let normalizedDir = canonicalDir.hasSuffix("/") ? canonicalDir : "\(canonicalDir)/"
        return canonicalPath == canonicalDir || pathHasUTF8Prefix(canonicalPath, prefix: normalizedDir)
    }

    private static func parentRelativePath(_ relativePath: String) -> String {
        guard let lastSlash = relativePath.utf8.lastIndex(of: 0x2F) else { return "" }
        return String(relativePath[..<lastSlash])
    }

    @discardableResult
    private func ensureZipDirectories(root: URL, relativePath: String, entryPath: String) throws -> URL {
        do {
            return try Self.createDirectoriesNoFollow(root: root, relativePath: relativePath)
        } catch {
            logger.error("Unzip failed: cannot create directory")
            logger.debug("Entry: \(entryPath), Error: \(error)")
            if error is SecurePathError {
                self.sendStats(action: "canonical_path_fail")
            }
            throw CustomError.cannotUnzip
        }
    }

    @discardableResult
    private func extractZipEntry(
        _ archive: ZipArchiveReader,
        entry: ZipEntry,
        root: URL,
        relativePath: String,
        bufferSize: Int = CryptoCipher.ioBufferBytes(),
        scratch: ZipArchiveReader.ExtractionScratch? = nil,
        computeSha256: Bool = false
    ) throws -> (hash: String?, replacedExisting: Bool) {
        switch entry.type {
        case .directory:
            try ensureZipDirectories(root: root, relativePath: relativePath, entryPath: entry.path)
            return (nil, false)
        case .file:
            let parent = try ensureZipDirectories(root: root, relativePath: Self.parentRelativePath(relativePath), entryPath: entry.path)
            let target = parent.appendingPathComponent(Self.lastRelativeComponent(relativePath))

            // Exclusive creation is the collision check: stat-by-name can miss a case variant the volume
            // still matches on create (APFS folds `Foo.js`/`foo.js` and `Straße.js`/`STRASSE.js`).
            // Keep the descriptor from exclusive creation through the last write, including on collision fallback.
            do {
                return (
                    try extractRegularFile(
                        archive, entry: entry, target: target, bufferSize: bufferSize, scratch: scratch, computeSha256: computeSha256
                    ),
                    false
                )
            } catch let openFailure as ZipOpenFailure where openFailure.code == EEXIST {
                // Remove the earlier entry without following links and retry once: last entry wins.
                try Self.removeEntryNoFollow(at: target, root: root)
                do {
                    return (
                        try extractRegularFile(
                            archive, entry: entry, target: target, bufferSize: bufferSize, scratch: scratch, computeSha256: computeSha256
                        ),
                        true
                    )
                } catch let retryFailure as ZipOpenFailure {
                    logger.error("Unzip failed: cannot create regular file (errno \(retryFailure.code))")
                    throw CustomError.cannotUnzip
                }
            }
        case .symlink:
            let linkData = try archive.readSmallEntry(
                entry,
                maxBytes: Self.maxZipSymlinkTargetBytes,
                bufferSize: bufferSize,
                scratch: scratch
            )

            guard let linkPath = String(data: linkData, encoding: .utf8), Self.isSafeZipSymlinkTarget(linkPath) else {
                logger.error("Unzip failed: unsafe symlink target")
                logger.debug("Entry: \(entry.path)")
                self.sendStats(action: "canonical_path_fail")
                throw CustomError.cannotUnzip
            }

            let parentDir = try ensureZipDirectories(root: root, relativePath: Self.parentRelativePath(relativePath), entryPath: entry.path)
            let target = parentDir.appendingPathComponent(Self.lastRelativeComponent(relativePath))

            if !Self.symlinkTargetStaysInDirectory(linkPath: linkPath, directory: parentDir) {
                throw CustomError.cannotUnzip
            }

            var replacedExisting = false
            if Darwin.symlink(linkPath, target.path) != 0 {
                guard errno == EEXIST else { throw Self.posixError(errno) }
                try Self.removeEntryNoFollow(at: target, root: root)
                guard Darwin.symlink(linkPath, target.path) == 0 else { throw Self.posixError(errno) }
                replacedExisting = true
            }
            return (nil, replacedExisting)
        }
    }

    static let maxZipCentralDirectoryBytes: UInt64 = 32 * 1024 * 1024 // 32 MiB
    internal var maxZipCentralDirectoryBytesOverride: UInt64?

    private func openValidatedZipArchive(
        sourceZip: URL,
        entryLimit: Int,
        centralDirectoryLimit: UInt64,
        uncompressedLimit: UInt64
    ) throws -> (archive: ZipArchiveReader, totalUncompressedBytes: UInt64) {
        let archive: ZipArchiveReader
        do {
            archive = try ZipArchiveReader(
                url: sourceZip,
                maxEntries: entryLimit,
                maxCentralDirectoryBytes: centralDirectoryLimit
            )
        } catch let ZipError.tooManyEntries(count) {
            logger.error("Unzip failed: invalid archive entry count (\(count))")
            self.sendStats(action: "unzip_fail")
            throw CustomError.cannotUnzip
        } catch let ZipError.centralDirectoryTooLarge(bytes) {
            logger.error("Unzip failed: central directory size exceeds limit (\(bytes) bytes)")
            self.sendStats(action: "unzip_fail")
            throw CustomError.cannotUnzip
        } catch {
            logger.error("Unzip failed: cannot read archive directory (\(error))")
            self.sendStats(action: "unzip_fail")
            throw CustomError.cannotUnzip
        }

        guard !archive.entries.isEmpty, archive.entries.count <= entryLimit else {
            logger.error("Unzip failed: invalid archive entry count (\(archive.entries.count))")
            self.sendStats(action: "unzip_fail")
            throw CustomError.cannotUnzip
        }
        var totalUncompressedBytes: UInt64 = 0
        var regularFileCount = 0
        for entry in archive.entries {
            if entry.type == .file {
                regularFileCount += 1
            }
            let (nextTotal, overflow) = totalUncompressedBytes.addingReportingOverflow(entry.uncompressedSize)
            guard !overflow, nextTotal <= uncompressedLimit else {
                logger.error("Unzip failed: archive uncompressed size exceeds limit")
                self.sendStats(action: "unzip_fail")
                throw CustomError.cannotUnzip
            }
            totalUncompressedBytes = nextTotal
        }
        guard regularFileCount > 0 else {
            logger.error("Unzip failed: archive contains no regular files")
            self.sendStats(action: "unzip_fail")
            throw CustomError.cannotUnzip
        }
        return (archive, totalUncompressedBytes)
    }

    @discardableResult
    private func extractRegularFile(
        _ archive: ZipArchiveReader,
        entry: ZipEntry,
        target: URL,
        bufferSize: Int,
        scratch: ZipArchiveReader.ExtractionScratch? = nil,
        computeSha256: Bool = false
    ) throws -> String? {
        if let scratch {
            do {
                return try Self.extractSingleRegularFile(
                    archive, entry: entry, target: target, scratch: scratch, computeSha256: computeSha256
                )
            } catch let openFailure as ZipOpenFailure {
                if openFailure.code == EEXIST {
                    // The caller removes the colliding entry and retries once.
                    throw openFailure
                }
                logger.error("Unzip failed: cannot create regular file (errno \(openFailure.code))")
                throw CustomError.cannotUnzip
            }
        }
        let descriptor = Darwin.open(target.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        guard descriptor >= 0 else {
            let code = errno
            if code == EEXIST {
                // The caller removes the colliding entry and retries once.
                throw ZipOpenFailure(code: code)
            }
            logger.error("Unzip failed: cannot create regular file (errno \(code))")
            throw CustomError.cannotUnzip
        }
        let output = FileHandle(fileDescriptor: descriptor, closeOnDealloc: true)
        let hasher = computeSha256 ? CryptoCipher.RunningChecksum() : nil
        try archive.extract(entry, bufferSize: bufferSize) { data in
            if !data.isEmpty {
                hasher?.update(data)
            }
            try output.write(contentsOf: data)
        }
        try output.close()
        return hasher?.hex()
    }

    // Explicit directory entries and implicit ancestors can both be replaced by a later file.
    private static func hasDirectoryCollision(_ directories: Set<String>, targets: Set<String>) -> Bool {
        var checked = Set<String>()
        for directory in directories {
            var path = directory
            while !path.isEmpty && checked.insert(path).inserted {
                if targets.contains(fastCaseFolded(path)) { return true }
                if let lastSlash = path.utf8.lastIndex(of: 0x2F) {
                    path = String(path[..<lastSlash])
                } else {
                    break
                }
            }
        }
        return false
    }

    private var streamOverallTimeout: TimeInterval {
        min(Self.maxDownloadResourceTimeout, downloadOverallTimeoutOverride ?? Self.maxDownloadResourceTimeout)
    }

    private func performStreamingDataRequest(
        _ request: URLRequest,
        plan: StreamingTransferPlan,
        label: String,
        onProgress: ((Int64, Int64) -> Void)?
    ) -> DownloadRequestResult {
        let inactivityTimeout = downloadInactivityTimeoutOverride ?? max(self.timeout + 5, 10)
        let overallTimeout = plan.overallTimeout ?? self.streamOverallTimeout
        let outcome = BlockingResult<DownloadRequestResult>()
        let resumedBytes = Self.rangeRequestStartBytes(request)
        let monitor = DownloadActivityMonitor(activityClock: downloadActivityClockOverride)
        let request = Self.preferHTTP3(request, enabled: self.http3Enabled)
        let taskTracker = Thread.current.threadDictionary[Self.manifestTaskTrackerKey] as? ActiveDownloadTaskTracker
        let dataTask = self.urlSession.dataTask(with: request)
        let collectMetrics = Self.shouldCollectDownloadMetrics(for: request.url, manifest: taskTracker != nil)
        let metricsHandler = collectMetrics ? self.downloadMetricsDelegate.onMetrics : nil
        let delegate = StreamingDataTransferDelegate(
            plan: plan,
            outcome: outcome,
            resumedBytes: resumedBytes,
            onActivity: { monitor.recordActivity() },
            onProgress: onProgress,
            onMetrics: metricsHandler
        )
        dataTask.delegate = delegate
        taskTracker?.register(dataTask)
        defer {
            taskTracker?.unregister(dataTask)
        }
        dataTask.resume()

        let completedResult = monitor.wait(
            task: dataTask,
            outcome: outcome,
            inactivityTimeout: inactivityTimeout,
            overallTimeout: overallTimeout
        )
        guard let completed = completedResult else {
            dataTask.cancel()
            let remainingOverall = overallTimeout - (ProcessInfo.processInfo.systemUptime - monitor.startUptime)
            delegate.waitForCompletionOrRevokeFileAccess(timeout: min(2.0, max(0.05, remainingOverall)))
            logger.error("Request timed out for \(label)")
            return DownloadRequestResult(fileURL: nil, response: nil, error: nil, timedOut: true, resumeData: nil)
        }
        let timedOut = completed.timedOut || isTimedOutError(completed.error)
        if timedOut {
            logger.error("\(label) timed out after \(Int(inactivityTimeout))s")
        }
        return DownloadRequestResult(
            fileURL: completed.fileURL,
            response: completed.response,
            error: completed.error,
            timedOut: timedOut,
            resumeData: completed.resumeData
        )
    }

    static let parallelZipEntryThreshold = 32
    static let parallelZipMinEntriesForByteThreshold = 2
    static let parallelZipByteThreshold: UInt64 = 1_048_576 // 1 MiB

    static func shouldExtractZipInParallel(entries: [ZipEntry], totalUncompressedBytes: UInt64) -> Bool {
        let totalEntries = entries.count
        let meetsSizeOrCount = totalEntries >= parallelZipEntryThreshold
            || (totalEntries >= parallelZipMinEntriesForByteThreshold && totalUncompressedBytes >= parallelZipByteThreshold)
        guard meetsSizeOrCount else {
            return false
        }
        return !entries.contains(where: { $0.type == .symlink })
    }

    #if DEBUG
    /// Test-only override for the parallel unzip collision key, used to exercise the EEXIST ordered fallback.
    static var parallelZipTargetKeyOverride: ((String) -> String)?
    #endif

    private struct ZipOpenFailure: Error {
        let code: Int32
    }

    private static func extractSingleRegularFile(
        _ archive: ZipArchiveReader,
        entry: ZipEntry,
        target: URL,
        scratch: ZipArchiveReader.ExtractionScratch,
        computeSha256: Bool = false
    ) throws -> String? {
        let descriptor = Darwin.open(target.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        guard descriptor >= 0 else {
            throw ZipOpenFailure(code: errno)
        }
        var descriptorClosed = false
        defer {
            if !descriptorClosed {
                Darwin.close(descriptor)
            }
        }
        let hash = try archive.extractToDescriptor(entry, fd: descriptor, scratch: scratch, computeSha256: computeSha256)
        let closeStatus = Darwin.close(descriptor)
        descriptorClosed = true
        if closeStatus != 0 {
            throw CustomError.cannotUnzip
        }
        return hash
    }

    private let extractedHashesLock = NSLock()
    private var extractedHashesByBundleId: [String: [String: String]] = [:]

    private func storeExtractedHashes(_ hashes: [String: String]?, for id: String) {
        extractedHashesLock.withLock {
            if let hashes {
                if extractedHashesByBundleId.count >= 8 {
                    extractedHashesByBundleId.removeAll()
                }
                extractedHashesByBundleId[id] = hashes
            } else {
                extractedHashesByBundleId.removeValue(forKey: id)
            }
        }
    }

    internal func takeExtractedHashes(for id: String) -> [String: String]? {
        extractedHashesLock.withLock {
            extractedHashesByBundleId.removeValue(forKey: id)
        }
    }

    private static func relativePath(of target: URL, insideRootPrefix rootPrefix: String) -> String? {
        let targetPath = target.standardizedFileURL.path
        guard pathHasUTF8Prefix(targetPath, prefix: rootPrefix) else { return nil }
        return String(decoding: targetPath.utf8.dropFirst(rootPrefix.utf8.count), as: UTF8.self)
    }

    private static func remapFlattenedHashes(_ hashes: [String: String], flattenedDirectory: String?) -> [String: String]? {
        guard let flattenedDirectory else { return hashes }
        let prefix = "\(flattenedDirectory)/"
        var remapped: [String: String] = [:]
        remapped.reserveCapacity(hashes.count)
        for (path, hash) in hashes {
            // Different root spellings can flatten into one directory. Scan instead of caching a partial map.
            guard pathHasUTF8Prefix(path, prefix: prefix) else { return nil }
            remapped[String(decoding: path.utf8.dropFirst(prefix.utf8.count), as: UTF8.self)] = hash
        }
        return remapped
    }

    private static func hasHiddenPathComponent(_ relativePath: String) -> Bool {
        var start = relativePath.utf8.startIndex
        let utf8 = relativePath.utf8
        while start < utf8.endIndex {
            if utf8[start] == 0x2E {
                return true
            }
            guard let slash = utf8[start...].firstIndex(of: 0x2F) else {
                return false
            }
            start = utf8.index(after: slash)
        }
        return false
    }

    private static func listDirectoryEntryNames(atPath path: String) -> Set<String> {
        var names = Set<String>()
        guard let dir = Darwin.opendir(path) else {
            return names
        }
        defer { Darwin.closedir(dir) }
        while let entry = Darwin.readdir(dir) {
            let name = withUnsafePointer(to: &entry.pointee.d_name) { ptr in
                ptr.withMemoryRebound(to: CChar.self, capacity: Int(MAXNAMLEN) + 1) { String(cString: $0) }
            }
            if name != "." && name != ".." {
                names.insert(name)
            }
        }
        return names
    }

    private func prepareParallelZipEntries(_ archive: ZipArchiveReader, root: URL) throws -> [(ZipEntry, URL)]? {
        let pathRoot = PathRoot(root)
        let canonicalRoot = pathRoot.canonicalBase
        let rootPrefix = pathRoot.normalizedBasePath
        var targets = Set<String>()
        targets.reserveCapacity(archive.entries.count)
        var directories = Set<String>()
        var files: [(ZipEntry, URL)] = []
        files.reserveCapacity(archive.entries.count)
        for entry in archive.entries {
            let (normalizedRel, isASCII) = try resolveZipEntryNormalized(path: entry.path)
            let parentRel: String
            if entry.type == .directory {
                parentRel = normalizedRel
            } else if let lastSlash = normalizedRel.utf8.lastIndex(of: 0x2F) {
                parentRel = String(normalizedRel[..<lastSlash])
            } else {
                parentRel = ""
            }
            if !parentRel.isEmpty {
                directories.insert(parentRel)
            }
            if entry.type == .file {
                var key = Self.fastCaseFolded(normalizedRel, knownASCII: isASCII)
                #if DEBUG
                if let override = Self.parallelZipTargetKeyOverride { key = override(normalizedRel) }
                #endif
                guard targets.insert(key).inserted else { return nil }
                files.append((entry, URL(fileURLWithPath: rootPrefix + normalizedRel)))
            }
        }
        if Self.hasDirectoryCollision(directories, targets: targets) { return nil }
        var resolvedParents: [String: URL] = [:]
        for parentRel in directories {
            // Case variants (`Root/` and `root/`) name one directory on a case-insensitive volume.
            let resolvedParent = try ensureZipDirectories(root: canonicalRoot, relativePath: parentRel, entryPath: parentRel)
            try Self.assertPhysicallyInsideDirectory(resolvedParent, root: canonicalRoot)
            resolvedParents[parentRel] = resolvedParent
        }
        files = try files.map { entry, _ in
            let (normalizedRel, _) = try resolveZipEntryNormalized(path: entry.path)
            let parentRel: String
            if let lastSlash = normalizedRel.utf8.lastIndex(of: 0x2F) {
                parentRel = String(normalizedRel[..<lastSlash])
            } else {
                parentRel = ""
            }
            let parent = parentRel.isEmpty ? canonicalRoot : (resolvedParents[parentRel] ?? canonicalRoot)
            return (entry, parent.appendingPathComponent(Self.lastRelativeComponent(normalizedRel)))
        }
        return files
    }

    private func extractRegularFiles(_ archive: ZipArchiveReader, root: URL, bufferSize: Int, progress: (Int) -> Void) throws -> [String: String]? {
        guard let files = try prepareParallelZipEntries(archive, root: root) else { return nil }
        guard !files.isEmpty else { return [:] }

        let lock = NSLock()
        var failure: Error?
        var openErrorCode: Int32?
        var completed = archive.entries.count - files.count
        var nextIndex = 0
        var indexedHashes: [(Int, String)] = []
        indexedHashes.reserveCapacity(files.count)
        let workers = min(4, max(1, ProcessInfo.processInfo.activeProcessorCount), files.count)
        let claimBatchSize = files.count < 64 ? 1 : 8
        DispatchQueue.concurrentPerform(iterations: workers) { _ in
            let scratch = ZipArchiveReader.ExtractionScratch(bufferSize: bufferSize)
            var localDone = 0
            var localHashes: [(Int, String)] = []
            localHashes.reserveCapacity((files.count / max(1, workers)) + 1)
            while let range: Range<Int> = lock.withLock({
                if localDone > 0 {
                    completed += localDone
                    progress(completed)
                    localDone = 0
                }
                guard failure == nil, nextIndex < files.count else { return nil }
                let start = nextIndex
                nextIndex = min(start + claimBatchSize, files.count)
                return start..<nextIndex
            }) {
                for index in range {
                    if claimBatchSize > 1 && lock.withLock({ failure != nil }) { return }
                    do {
                        let (entry, target) = files[index]
                        let hash = try Self.extractSingleRegularFile(
                            archive, entry: entry, target: target, scratch: scratch, computeSha256: true
                        )
                        if let hash, !hash.isEmpty {
                            localHashes.append((index, hash))
                        }
                        localDone += 1
                    } catch let openFailure as ZipOpenFailure {
                        lock.withLock {
                            if failure == nil {
                                failure = CustomError.cannotUnzip
                                openErrorCode = openFailure.code
                            }
                        }
                        return
                    } catch {
                        lock.withLock { if failure == nil { failure = error } }
                        return
                    }
                }
            }
            if !localHashes.isEmpty {
                lock.withLock {
                    indexedHashes.append(contentsOf: localHashes)
                }
            }
        }
        if let code = openErrorCode {
            if code == EEXIST {
                // Distinct case-folded keys can still name one file on the volume (APFS folds `Straße.js` and
                // `STRASSE.js`). Restart from an empty folder with ordered extraction so the last entry wins.
                try FileManager.default.removeItem(at: root)
                try FileManager.default.createDirectory(at: root, withIntermediateDirectories: false, attributes: nil)
                return nil
            }
            logger.error("Unzip failed: cannot create regular file (errno \(code))")
        }
        if let failure { throw failure }
        let pathRoot = PathRoot(root)
        let rootPrefix = pathRoot.normalizedBasePath
        var hashes: [String: String] = [:]
        hashes.reserveCapacity(indexedHashes.count)
        for (index, hash) in indexedHashes {
            if let rel = Self.relativePath(of: files[index].1, insideRootPrefix: rootPrefix) {
                hashes[rel] = hash
            }
        }
        return hashes
    }

    func saveDownloaded(sourceZip: URL, id: String, base: URL, notify: Bool, bufferSize: Int = CryptoCipher.ioBufferBytes()) throws {
        let hashes = try saveDownloadedCollectingHashes(sourceZip: sourceZip, id: id, base: base, notify: notify, bufferSize: bufferSize)
        storeExtractedHashes(hashes, for: id)
    }

    private func extractEntriesSerially(
        _ archive: ZipArchiveReader,
        root destUnZip: URL,
        id: String,
        notify: Bool,
        bufferSize: Int,
        collectHashes: Bool,
        unzipPercent: inout Int
    ) throws -> [String: String]? {
        let totalEntries = archive.entries.count
        var processedEntries = 0
        var serialHashes: [String: String]? = collectHashes ? [:] : nil
        var seenFoldedPaths = Set<String>()
        let pathRoot = PathRoot(destUnZip)
        let rootPrefix = pathRoot.normalizedBasePath
        let serialScratch = ZipArchiveReader.ExtractionScratch(bufferSize: bufferSize)
        for entry in archive.entries {
            try autoreleasepool {
                let destPath = try resolveZipEntry(path: entry.path, root: pathRoot)
                let (normalizedRel, _) = try resolveZipEntryNormalized(path: entry.path)
                do {
                    // Symlinks extracted earlier must not move this entry out of the bundle folder.
                    try Self.assertPhysicallyInsideDirectory(destPath.deletingLastPathComponent(), root: destUnZip)
                } catch {
                    logger.error("Unzip failed: entry resolves outside the bundle folder")
                    logger.debug("Entry: \(entry.path)")
                    self.sendStats(action: "canonical_path_fail")
                    throw CustomError.cannotUnzip
                }

                if entry.type == .directory {
                    try self.extractZipEntry(
                        archive,
                        entry: entry,
                        root: pathRoot.canonicalBase,
                        relativePath: normalizedRel,
                        bufferSize: bufferSize,
                        scratch: serialScratch
                    )
                } else {
                    var relativePath: String?
                    if serialHashes != nil && entry.type == .file {
                        if let rel = Self.relativePath(of: destPath, insideRootPrefix: rootPrefix) {
                            let folded = rel.precomposedStringWithCanonicalMapping.folding(options: .caseInsensitive, locale: nil)
                            if seenFoldedPaths.insert(folded).inserted {
                                relativePath = rel
                            } else {
                                // Case-insensitive or duplicate overwrite: fall back to hashing the final on-disk tree.
                                serialHashes = nil
                            }
                        } else {
                            serialHashes = nil
                        }
                    }
                    let extracted = try self.extractZipEntry(
                        archive,
                        entry: entry,
                        root: pathRoot.canonicalBase,
                        relativePath: normalizedRel,
                        bufferSize: bufferSize,
                        scratch: serialScratch,
                        computeSha256: serialHashes != nil && entry.type == .file
                    )
                    // EEXIST retry can replace a name the folded-path key missed (APFS folds more than Swift).
                    if extracted.replacedExisting {
                        serialHashes = nil
                    }
                    if let hash = extracted.hash, !hash.isEmpty, let rel = relativePath, serialHashes != nil {
                        serialHashes?[rel] = hash
                    } else if serialHashes != nil && entry.type == .file {
                        serialHashes = nil
                    }
                }

                processedEntries += 1
                if notify && totalEntries > 0 {
                    let newPercent = self.calcTotalPercent(
                        percent: Int(Double(processedEntries) / Double(totalEntries) * 100),
                        min: 75,
                        max: 81
                    )
                    if newPercent > unzipPercent {
                        unzipPercent = newPercent
                        self.notifyDownload(id: id, percent: newPercent)
                    }
                }
            }
        }
        return serialHashes
    }

    @discardableResult
    func saveDownloadedCollectingHashes(
        sourceZip: URL,
        id: String,
        base: URL,
        notify: Bool,
        bufferSize: Int = CryptoCipher.ioBufferBytes()
    ) throws -> [String: String]? {
        try prepareFolder(source: base)
        let destPersist: URL = base.appendingPathComponent(id)
        let destUnZip: URL = (unzipStagingRootOverride ?? libraryDir).appendingPathComponent(TEMP_UNZIP_PREFIX + randomString(length: 10))

        var unzipPercent = 0
        self.notifyDownload(id: id, percent: 75)

        // Open and validate the archive with entry and central-directory byte limits before parsing oversized directories.
        let (archive, totalUncompressedBytes) = try openValidatedZipArchive(
            sourceZip: sourceZip,
            entryLimit: maxZipEntryCountOverride ?? Self.maxZipEntryCount,
            centralDirectoryLimit: maxZipCentralDirectoryBytesOverride ?? Self.maxZipCentralDirectoryBytes,
            uncompressedLimit: maxZipTotalUncompressedBytesOverride ?? Self.maxZipTotalUncompressedBytes
        )
        let estimatedDiskBytes = totalUncompressedBytes > UInt64(Int64.max) ? Int64.max : Int64(totalUncompressedBytes)
        try checkDiskSpace(estimatedSize: estimatedDiskBytes)
        try FileManager.default.createDirectory(at: destUnZip, withIntermediateDirectories: false, attributes: nil)

        let totalEntries = archive.entries.count
        let hasSymlinks = archive.entries.contains(where: { $0.type == .symlink })
        var extractedHashes: [String: String]?

        do {
            if Self.shouldExtractZipInParallel(entries: archive.entries, totalUncompressedBytes: totalUncompressedBytes) {
                extractedHashes = try extractRegularFiles(archive, root: destUnZip, bufferSize: bufferSize) { completed in
                    guard notify else { return }
                    let percent = self.calcTotalPercent(percent: completed * 100 / totalEntries, min: 75, max: 81)
                    if percent != unzipPercent {
                        unzipPercent = percent
                        self.notifyDownload(id: id, percent: percent)
                    }
                }
            }
            if extractedHashes == nil {
                extractedHashes = try extractEntriesSerially(
                    archive,
                    root: destUnZip,
                    id: id,
                    notify: notify,
                    bufferSize: bufferSize,
                    collectHashes: !hasSymlinks,
                    unzipPercent: &unzipPercent
                )
            }
        } catch {
            self.sendStats(action: "unzip_fail")
            try? FileManager.default.removeItem(at: destUnZip)
            throw error
        }

        let flattenedDir = try unflatFolder(source: destUnZip, dest: destPersist)
        if flattenedDir != nil {
            try deleteFolder(source: destUnZip)
        }

        do {
            if FileManager.default.fileExists(atPath: sourceZip.path) {
                try FileManager.default.removeItem(at: sourceZip)
            }
        } catch {
            logger.error("Could not delete source zip")
            logger.debug("Path: \(sourceZip.path), Error: \(error)")
        }

        guard let hashes = extractedHashes else {
            return nil
        }
        return Self.remapFlattenedHashes(hashes, flattenedDirectory: flattenedDir)
    }

    private func populateDeltaCacheAsync(
        for id: String,
        manifest: [ManifestEntry]? = nil,
        sessionKey: String = "",
        precomputedHashes: [String: String]? = nil
    ) {
        DispatchQueue.global(qos: .utility).async { [weak self] in
            self?.populateDeltaCache(for: id, manifest: manifest, sessionKey: sessionKey, precomputedHashes: precomputedHashes)
        }
    }

    struct ManifestLookupEntry {
        let hash: String
        /// The manifest's own file name, `.br` suffix included when present.
        let originalFileName: String
    }

    /// Keys are stripped of the `.br` suffix so they match the extracted file names on
    /// disk, not the manifest's (possibly brotli-compressed) original file names.
    func manifestHashLookup(manifest: [ManifestEntry]?, sessionKey: String) -> [String: ManifestLookupEntry] {
        guard let manifest else {
            return [:]
        }
        let resolvedHashes = resolveManifestFileHashes(manifest: manifest, sessionKey: sessionKey)
        var lookup: [String: ManifestLookupEntry] = [:]
        lookup.reserveCapacity(manifest.count)
        for index in 0..<manifest.count {
            guard let fileName = manifest[index].file_name,
                  let hash = resolvedHashes[index] else {
                continue
            }
            let destFileName = fileName.hasSuffix(".br") ? String(fileName.dropLast(3)) : fileName
            lookup[destFileName] = ManifestLookupEntry(hash: hash, originalFileName: fileName)
        }
        return lookup
    }

    private func linkPendingCacheEntries(_ pending: [(source: URL, destination: URL)]) {
        guard !pending.isEmpty else { return }
        if pending.count >= 32 {
            let workers = min(4, ProcessInfo.processInfo.activeProcessorCount, pending.count)
            DispatchQueue.concurrentPerform(iterations: workers) { worker in
                for index in stride(from: worker, to: pending.count, by: workers) {
                    let item = pending[index]
                    do {
                        try linkOrCopyImmutableFile(from: item.source, to: item.destination)
                    } catch {
                        logger.debug("Delta cache copy failed: \(item.source.path)")
                    }
                }
            }
            return
        }
        for item in pending {
            do {
                try linkOrCopyImmutableFile(from: item.source, to: item.destination)
            } catch {
                logger.debug("Delta cache copy failed: \(item.source.path)")
            }
        }
    }

    private func populateDeltaCacheFromPrecomputed(
        _ precomputed: [String: String],
        resolvedBundleDir: URL,
        builtinFolder: URL,
        builtinFolderExists: Bool,
        existingCacheNames: inout Set<String>
    ) {
        lazy var builtinIndex = self.builtinHashes()
        var pendingLinks: [(source: URL, destination: URL)] = []
        pendingLinks.reserveCapacity(precomputed.count)
        for (relativePath, checksum) in precomputed {
            if !Self.isSha256Hex(checksum) || Self.hasHiddenPathComponent(relativePath) {
                continue
            }
            guard let fileURL = try? Self.resolvePathInsideDirectory(baseDirectory: resolvedBundleDir, relativePath: relativePath) else {
                continue
            }
            var statBuf = Darwin.stat()
            guard Darwin.lstat(fileURL.path, &statBuf) == 0,
                  (statBuf.st_mode & S_IFMT) == S_IFREG else {
                continue
            }
            let cacheName = "\(checksum)_\(fileURL.lastPathComponent)"
            guard !existingCacheNames.contains(cacheName) else { continue }
            if builtinFolderExists,
               let builtinFilePath = try? Self.resolveManifestTargetPath(baseDirectory: builtinFolder, fileName: relativePath),
               !Self.builtinPathIsMissing(builtinFilePath),
               builtinFileMatches(builtinFilePath, expectedHash: checksum, hashes: builtinIndex) {
                continue
            }
            guard existingCacheNames.insert(cacheName).inserted else {
                continue
            }
            pendingLinks.append((source: fileURL, destination: cacheFolder.appendingPathComponent(cacheName)))
        }
        linkPendingCacheEntries(pendingLinks)
    }

    private static func computeFallbackChecksums(for files: [URL], indices: [Int]) -> [Int: String] {
        guard !indices.isEmpty else { return [:] }
        let bufferSize = CryptoCipher.checksumBufferBytes()
        if indices.count < 32 {
            let scratch = UnsafeMutablePointer<UInt8>.allocate(capacity: bufferSize)
            defer { scratch.deallocate() }
            var results: [Int: String] = [:]
            results.reserveCapacity(indices.count)
            for idx in indices {
                results[idx] = CryptoCipher.calcChecksum(filePath: files[idx], buffer: scratch, bufferSize: bufferSize)
            }
            return results
        }
        let workers = min(4, ProcessInfo.processInfo.activeProcessorCount, indices.count)
        let lock = NSLock()
        var hashedPairs: [(Int, String)] = []
        hashedPairs.reserveCapacity(indices.count)
        DispatchQueue.concurrentPerform(iterations: workers) { worker in
            let scratch = UnsafeMutablePointer<UInt8>.allocate(capacity: bufferSize)
            defer { scratch.deallocate() }
            var local: [(Int, String)] = []
            local.reserveCapacity((indices.count / max(1, workers)) + 1)
            for offset in stride(from: worker, to: indices.count, by: workers) {
                let idx = indices[offset]
                local.append((idx, CryptoCipher.calcChecksum(filePath: files[idx], buffer: scratch, bufferSize: bufferSize)))
            }
            lock.withLock {
                hashedPairs.append(contentsOf: local)
            }
        }
        var results: [Int: String] = [:]
        results.reserveCapacity(hashedPairs.count)
        for (idx, hash) in hashedPairs {
            results[idx] = hash
        }
        return results
    }

    private func populateDeltaCacheByScanning(
        resolvedBundleDir: URL,
        manifest: [ManifestEntry]?,
        sessionKey: String,
        builtinFolder: URL,
        builtinFolderExists: Bool,
        existingCacheNames: inout Set<String>
    ) {
        guard let enumerator = FileManager.default.enumerator(
            at: resolvedBundleDir,
            includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey],
            options: [.skipsHiddenFiles]
        ) else {
            return
        }

        let knownEntries = manifestHashLookup(manifest: manifest, sessionKey: sessionKey)
        let resolvedBundleDirPath = resolvedBundleDir.path
        let normalizedBundleDirPrefix = resolvedBundleDirPath.hasSuffix("/")
            ? resolvedBundleDirPath
            : "\(resolvedBundleDirPath)/"

        var candidateURLs: [URL] = []
        var candidateRelPaths: [String] = []
        var candidateKnown: [ManifestLookupEntry?] = []
        var unhashedIndices: [Int] = []
        var sawSymlink = false
        for case let fileURL as URL in enumerator {
            autoreleasepool {
                let resourceValues = try? fileURL.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
                let isSymlink = resourceValues?.isSymbolicLink == true
                if isSymlink { sawSymlink = true }
                if resourceValues?.isDirectory == true { return }

                let resolvedFilePath = (sawSymlink || isSymlink || !Self.pathHasUTF8Prefix(fileURL.path, prefix: normalizedBundleDirPrefix))
                    ? fileURL.resolvingSymlinksInPath().path
                    : fileURL.path
                guard Self.pathHasUTF8Prefix(resolvedFilePath, prefix: normalizedBundleDirPrefix) else { return }
                let relativePath = String(decoding: resolvedFilePath.utf8.dropFirst(normalizedBundleDirPrefix.utf8.count), as: UTF8.self)
                let knownEntry = knownEntries[relativePath]
                let idx = candidateURLs.count
                candidateURLs.append(fileURL)
                candidateRelPaths.append(relativePath)
                candidateKnown.append(knownEntry)
                if knownEntry == nil { unhashedIndices.append(idx) }
            }
        }

        let computedHashes = Self.computeFallbackChecksums(for: candidateURLs, indices: unhashedIndices)
        lazy var builtinIndex = self.builtinHashes()
        var pendingLinks: [(source: URL, destination: URL)] = []
        pendingLinks.reserveCapacity(candidateURLs.count)
        for idx in 0..<candidateURLs.count {
            let checksum = candidateKnown[idx]?.hash ?? computedHashes[idx] ?? ""
            if checksum.isEmpty { continue }
            let fileURL = candidateURLs[idx]
            let cacheName = "\(checksum)_\(fileURL.lastPathComponent)"
            guard !existingCacheNames.contains(cacheName) else { continue }
            let builtinLookupName = candidateKnown[idx]?.originalFileName ?? candidateRelPaths[idx]
            if builtinFolderExists,
               let builtinFilePath = try? Self.resolveManifestTargetPath(baseDirectory: builtinFolder, fileName: builtinLookupName),
               manifest != nil || !Self.builtinPathIsMissing(builtinFilePath),
               builtinFileMatches(builtinFilePath, expectedHash: checksum, hashes: builtinIndex) {
                continue
            }
            guard existingCacheNames.insert(cacheName).inserted else { continue }
            pendingLinks.append((source: fileURL, destination: cacheFolder.appendingPathComponent(cacheName)))
        }
        linkPendingCacheEntries(pendingLinks)
    }

    /// `manifest` must only contain entries the caller already checksum-verified
    /// (as `downloadManifest` does) — the hashes are trusted as-is, not re-checked.
    /// `precomputedHashes` (from inline SHA-256 during ZIP extraction) avoids re-reading
    /// and re-hashing every extracted file on disk.
    func populateDeltaCache(
        for id: String,
        manifest: [ManifestEntry]? = nil,
        sessionKey: String = "",
        precomputedHashes: [String: String]? = nil
    ) {
        let effectivePrecomputed = precomputedHashes ?? (manifest == nil ? takeExtractedHashes(for: id) : nil)
        let bundleDir: URL
        do {
            bundleDir = try self.getBundleDirectory(id: id)
        } catch {
            logger.debug("Skip delta cache population: invalid bundle id")
            return
        }
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: bundleDir.path) else {
            logger.debug("Skip delta cache population: bundle dir missing")
            return
        }
        do {
            try fileManager.createDirectory(at: cacheFolder, withIntermediateDirectories: true, attributes: nil)
        } catch {
            logger.debug("Skip delta cache population: failed to create cache dir")
            return
        }

        let resolvedBundleDir = bundleDir.resolvingSymlinksInPath()
        let builtinFolder = self.builtinFolderURL()
        let builtinFolderExists = fileManager.fileExists(atPath: builtinFolder.path)
        var existingCacheNames = Self.listDirectoryEntryNames(atPath: cacheFolder.path)

        if let precomputed = effectivePrecomputed, manifest == nil {
            populateDeltaCacheFromPrecomputed(
                precomputed,
                resolvedBundleDir: resolvedBundleDir,
                builtinFolder: builtinFolder,
                builtinFolderExists: builtinFolderExists,
                existingCacheNames: &existingCacheNames
            )
            return
        }

        populateDeltaCacheByScanning(
            resolvedBundleDir: resolvedBundleDir,
            manifest: manifest,
            sessionKey: sessionKey,
            builtinFolder: builtinFolder,
            builtinFolderExists: builtinFolderExists,
            existingCacheNames: &existingCacheNames
        )
    }

    // Leave symlinks and inconclusive errors to the normal builtin verifier.
    private static func builtinPathIsMissing(_ file: URL) -> Bool {
        var info = Darwin.stat()
        return Darwin.lstat(file.path, &info) != 0 && (errno == ENOENT || errno == ENOTDIR)
    }

    private func createInfoObject(appIdOverride: String? = nil) -> InfoObject {
        return InfoObject(
            platform: "ios",
            device_id: self.deviceID,
            app_id: appIdOverride ?? self.appId,
            custom_id: self.customId,
            version_build: self.versionBuild,
            version_code: self.versionCode,
            version_os: self.versionOs,
            version_name: self.getCurrentBundle().getVersionName(),
            plugin_version: self.pluginVersion,
            is_emulator: self.isEmulator(),
            is_prod: self.isProd(),
            installSource: self.installSource(),
            action: nil,
            channel: nil,
            defaultChannel: self.defaultChannel,
            key_id: self.cachedKeyId
        )
    }

    public func getLatest(url: URL, channel: String?, appIdOverride: String? = nil) -> AppVersion {
        let latest: AppVersion = AppVersion()
        if isRemoteBlocked() {
            let blocked = remoteBlockedClientError()
            logger.debug("Skipping getLatest due to remote block (\(blocked.error)).")
            latest.message = blocked.message
            latest.error = blocked.error
            latest.kind = "failed"
            return latest
        }
        func applyLatestResponse(_ value: AppVersionDec?) {
            if let url = value?.url {
                latest.url = url
            }
            if let checksum = value?.checksum {
                latest.checksum = checksum
            }
            if let version = value?.version {
                latest.version = version
            }
            if let major = value?.major {
                latest.major = major
            }
            if let breaking = value?.breaking {
                latest.breaking = breaking
            }
            if let error = value?.error {
                latest.error = error
            }
            if let kind = value?.kind {
                latest.kind = kind
            }
            if let message = value?.message {
                latest.message = message
            }
            if let sessionKey = value?.session_key {
                latest.sessionKey = sessionKey
            }
            if let data = value?.data {
                latest.data = data
            }
            if let manifest = value?.manifest {
                latest.manifest = manifest
            }
            if let link = value?.link {
                latest.link = link
            }
            if let comment = value?.comment {
                latest.comment = comment
            }
        }

        var parameters: InfoObject = self.createInfoObject(appIdOverride: appIdOverride)
        if let channel = channel {
            parameters.defaultChannel = channel
        }
        guard let request = createRequest(url: url, method: "POST", parameters: parameters.toParameters()) else {
            latest.message = "Error getting Latest"
            latest.error = "request_error"
            latest.kind = "failed"
            return latest
        }

        let result = performRequest(request, label: "getLatest")
        latest.statusCode = result.response?.statusCode ?? 0

        if result.timedOut {
            latest.message = "Error getting Latest"
            latest.error = "timeout_error"
            latest.kind = "failed"
            return latest
        }

        let rateLimit = self.checkAndHandleRateLimitResponse(
            statusCode: latest.statusCode,
            data: result.data,
            response: result.response
        )
        if rateLimit.blocked {
            latest.message = rateLimit.message
            latest.error = rateLimit.error
            latest.kind = "failed"
            return latest
        }

        if let error = result.error {
            self.logger.error("Error getting latest version")
            self.logger.debug("Error: \(error.localizedDescription)")
            latest.message = "Error getting Latest"
            latest.error = "response_error"
            latest.kind = "failed"
            return latest
        }

        guard let data = result.data else {
            self.logger.error("Missing latest version response data")
            latest.message = "Error getting Latest"
            latest.error = "response_error"
            latest.kind = "failed"
            return latest
        }

        guard let responseValue = try? JSONDecoder().decode(AppVersionDec.self, from: data) else {
            self.logger.error("Error decoding latest version")
            latest.message = "Error getting Latest"
            latest.error = "decode_error"
            latest.kind = "failed"
            return latest
        }

        applyLatestResponse(responseValue)

        if latest.statusCode < 200 || latest.statusCode >= 300 {
            if latest.message == nil || latest.message?.isEmpty == true {
                latest.message = responseValue.message ?? "Server error: \(latest.statusCode)"
            }
            if latest.error == nil || latest.error?.isEmpty == true {
                latest.error = responseValue.error ?? "response_error"
            }
            if latest.kind == nil || latest.kind?.isEmpty == true {
                latest.kind = responseValue.kind ?? "failed"
            }
            return latest
        }

        return latest
    }

    private func setCurrentBundle(bundle: String) {
        UserDefaults.standard.set(bundle, forKey: self.CAP_SERVER_PATH)
        UserDefaults.standard.synchronize()
        logger.info("Current bundle set to: \((bundle ).isEmpty ? BundleInfo.ID_BUILTIN : bundle)")
    }

    static func shouldResetForForeignBundle(bundlePath: String?, isBuiltin: Bool, hasStoredBundleInfo: Bool) -> Bool {
        guard let bundlePath, !bundlePath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return false
        }
        return !isBuiltin && !hasStoredBundleInfo
    }

    private func hasStoredBundleInfo(id: String) -> Bool {
        guard !id.isEmpty,
              id != BundleInfo.ID_BUILTIN,
              id != BundleInfo.VERSION_UNKNOWN else {
            return false
        }
        return UserDefaults.standard.object(forKey: "\(id)\(self.INFO_SUFFIX)") != nil
    }

    // Per-download temp file paths stored in cacheFolder (excluded from iCloud backup) to prevent collisions
    private func tempDataPath(for id: String) -> URL {
        return cacheFolder.appendingPathComponent("package_\(id).tmp")
    }

    private func updateInfoPath(for id: String) -> URL {
        return cacheFolder.appendingPathComponent("update_\(id).dat")
    }

    private func legacyDocumentsDirectory() -> URL? {
        return FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first
    }

    private func interruptedZipStagingPaths(for id: String) -> [URL] {
        guard (try? Self.resolveBundleDirectory(libraryDir: libraryDir, bundleId: id)) != nil else {
            return []
        }
        var paths = [tempDataPath(for: id).deletingLastPathComponent().appendingPathComponent(id)]
        if let documentsDir = legacyDocumentsDirectory(),
           let legacyPath = try? Self.resolvePathInsideDirectory(baseDirectory: documentsDir, relativePath: id),
           legacyPath.standardizedFileURL.path != paths[0].standardizedFileURL.path {
            paths.append(legacyPath)
        }
        return paths
    }

    private func legacyDownloadTempPaths(for id: String) -> [URL] {
        guard (try? Self.resolveBundleDirectory(libraryDir: libraryDir, bundleId: id)) != nil,
              let documentsDir = legacyDocumentsDirectory() else {
            return []
        }
        return ["package_\(id).tmp", "update_\(id).dat"].compactMap { fileName in
            try? Self.resolvePathInsideDirectory(baseDirectory: documentsDir, relativePath: fileName)
        }
    }

    private var tempData = Data()

    private func verifyChecksum(file: URL, expectedHash: String) -> Bool {
        let actualHash = CryptoCipher.calcChecksum(filePath: file)
        return actualHash.lowercased() == expectedHash.lowercased()
    }

    /// Overridable so tests can point it at a writable directory instead of the
    /// real (read-only) app bundle.
    func builtinFolderURL() -> URL {
        Bundle.main.bundleURL.appendingPathComponent("public")
    }

    // Precomputed builtin hashes: `ota-builtin-hashes.json` in the web assets dir (Capacitor sync hook).
    // Loaded lazily once per process; missing or invalid JSON is cached as an empty map.
    static let builtinHashesFileName = "ota-builtin-hashes.json"
    private static func isSha256Hex(_ value: String) -> Bool {
        var text = value
        guard text.utf8.count == 64 else { return false }
        let hex = hexBytes
        return text.withUTF8 { bytes in
            bytes.allSatisfy { hex[Int($0)] }
        }
    }

    private static let hexBytes: [Bool] = {
        var table = [Bool](repeating: false, count: 256)
        for byte in "0123456789abcdefABCDEF".utf8 {
            table[Int(byte)] = true
        }
        return table
    }()

    private struct BuiltinHashEntry {
        let hash: String
        /// `nil` for legacy string-only manifest entries (no size gate).
        let size: Int64?
    }

    private var cachedBuiltinHashes: [String: BuiltinHashEntry]?
    private var cachedBuiltinBasePrefix: (rawPath: String, prefix: String)?
    private let builtinHashesLock = NSLock()
    /// Disk reads of `ota-builtin-hashes.json` (lazy once per updater instance / process).
    private(set) var builtinHashesTableLoadCount = 0

    private func builtinHashes() -> [String: BuiltinHashEntry] {
        builtinHashesLock.lock()
        defer { builtinHashesLock.unlock() }
        if let hashes = cachedBuiltinHashes {
            return hashes
        }
        var hashes: [String: BuiltinHashEntry] = [:]
        let tableURL = builtinFolderURL().appendingPathComponent(Self.builtinHashesFileName)
        builtinHashesTableLoadCount += 1
        if let data = try? Data(contentsOf: tableURL),
           let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let files = json["files"] as? [String: Any] {
            for (key, value) in files {
                if let hash = value as? String, Self.isSha256Hex(hash) {
                    hashes[key] = BuiltinHashEntry(hash: hash, size: nil)
                    continue
                }
                guard let obj = value as? [String: Any],
                      let hash = obj["sha256"] as? String,
                      Self.isSha256Hex(hash) else { continue }
                let sizeValue: Int64?
                if obj["size"] == nil || obj["size"] is NSNull {
                    sizeValue = nil
                } else if let size = obj["size"] as? NSNumber,
                          CFGetTypeID(size) != CFBooleanGetTypeID(),
                          let exact = Int64(exactly: size.doubleValue),
                          exact >= 0 {
                    sizeValue = exact
                } else {
                    continue
                }
                hashes[key] = BuiltinHashEntry(hash: hash, size: sizeValue)
            }
        }
        cachedBuiltinHashes = hashes
        return hashes
    }

    private func builtinTableVerdict(relativePath: String, fileURL: URL, expectedHash: String, hashes: [String: BuiltinHashEntry]) -> Bool? {
        guard let entry = hashes[relativePath] else {
            return nil
        }
        let path = fileURL.path
        // Only shortcut plain local file URLs. Keep Foundation's verdict for links,
        // missing files, stale sizes and paths requiring URL decoding.
        if let expectedSize = entry.size, fileURL.baseURL == nil,
           fileURL.absoluteString.utf8.elementsEqual(("file://" + path).utf8),
           !path.utf8.contains(0), !path.utf8.contains(UInt8(ascii: "%")) {
            var info = Darwin.stat()
            if Darwin.lstat(path, &info) == 0, (info.st_mode & S_IFMT) == S_IFREG, info.st_size == expectedSize {
                return entry.hash.lowercased() == expectedHash.lowercased()
            }
        }
        guard FileManager.default.fileExists(atPath: path) else {
            return false
        }
        if let expectedSize = entry.size {
            let actualSize = (try? fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize).map { Int64($0) }
            if actualSize != expectedSize {
                return nil
            }
        }
        return Self.fastLowercased(entry.hash) == Self.fastLowercased(expectedHash)
    }

    private func normalizedBuiltinBasePrefix() -> String {
        let baseURL = builtinFolderURL()
        let rawPath = baseURL.path
        builtinHashesLock.lock()
        if let cached = cachedBuiltinBasePrefix, cached.rawPath == rawPath {
            builtinHashesLock.unlock()
            return cached.prefix
        }
        builtinHashesLock.unlock()

        let basePath = baseURL.standardizedFileURL.path
        let prefix = basePath.hasSuffix("/") ? basePath : "\(basePath)/"
        builtinHashesLock.lock()
        cachedBuiltinBasePrefix = (rawPath: rawPath, prefix: prefix)
        builtinHashesLock.unlock()
        return prefix
    }

    func builtinFileMatches(_ builtinFilePath: URL, expectedHash: String) -> Bool {
        builtinFileMatches(builtinFilePath, expectedHash: expectedHash, hashes: nil)
    }

    /// `hashBuffer` (`missingFilesHashBufferBytes` long, caller-owned) switches the fallback hash to the
    /// allocation-free POSIX path. Builtin assets live in the signed app bundle, so symlinks there are followed.
    private func builtinFileMatches(
        _ builtinFilePath: URL,
        expectedHash: String,
        hashes: [String: BuiltinHashEntry]?,
        hashBuffer: UnsafeMutableRawPointer? = nil
    ) -> Bool {
        let basePrefix = normalizedBuiltinBasePrefix()
        let filePath = Self.standardizedPathFast(builtinFilePath)
        if filePath.utf8.starts(with: basePrefix.utf8) {
            let relStart = filePath.utf8.index(filePath.utf8.startIndex, offsetBy: basePrefix.utf8.count)
            let relativePath = String(filePath[relStart...])
            if let verdict = builtinTableVerdict(
                relativePath: relativePath,
                fileURL: builtinFilePath,
                expectedHash: expectedHash,
                hashes: hashes ?? builtinHashes()
            ) {
                return verdict
            }
        }
        if let hashBuffer {
            return Self.verifyRegularFileChecksum(
                file: builtinFilePath,
                expectedHash: expectedHash,
                buffer: hashBuffer,
                bufferSize: Self.missingFilesHashBufferBytes,
                followSymlinks: true
            )
        }
        return FileManager.default.fileExists(atPath: builtinFilePath.path) &&
            verifyChecksum(file: builtinFilePath, expectedHash: expectedHash)
    }

    private func usablePredecryptedChecksum(for entry: ManifestEntry) -> CryptoCipher.BundleChecksum? {
        guard let signed = entry.predecryptedChecksum,
              entry.predecryptedForPublicKey == self.publicKey else {
            return nil
        }
        if !self.publicKey.isEmpty && signed.ciphertext == nil {
            return nil
        }
        return signed
    }

    private func resolveManifestFileHashes(manifest: [ManifestEntry], sessionKey: String) -> [String?] {
        let count = manifest.count
        var resolved = [String?](repeating: nil, count: count)
        if self.publicKey.isEmpty {
            for index in 0..<count {
                if let hash = manifest[index].file_hash, !hash.isEmpty {
                    resolved[index] = hash
                }
            }
            return resolved
        }
        guard CryptoCipher.isValidSessionKey(sessionKey) else {
            return resolved
        }
        var hashesToDecrypt = [String?](repeating: nil, count: count)
        var needsDecrypt = false
        for index in 0..<count {
            let entry = manifest[index]
            guard let rawHash = entry.file_hash, !rawHash.isEmpty else {
                continue
            }
            if let predecrypted = usablePredecryptedChecksum(for: entry) {
                resolved[index] = predecrypted.plain
            } else {
                hashesToDecrypt[index] = rawHash
                needsDecrypt = true
            }
        }
        if needsDecrypt {
            let batch = CryptoCipher.decryptBundleChecksumsLenient(checksums: hashesToDecrypt, publicKey: self.publicKey)
            for index in 0..<count {
                guard let result = batch[index] else {
                    continue
                }
                switch result {
                case .success(let signed):
                    resolved[index] = signed.plain
                case .failure(let error):
                    logger.error("Checksum decryption failed while checking missing manifest files")
                    logger.debug("File: \(manifest[index].file_name ?? "unknown"), Error: \(error.localizedDescription)")
                }
            }
        }
        return resolved
    }

    /// Directory of the installed bundle, or nil for builtin, missing, or invalid paths.
    private func currentBundleRoot() -> URL? {
        let id = getCurrentBundleId()
        guard !isUsingBuiltin(), id != BundleInfo.ID_BUILTIN, let root = try? getBundleDirectory(id: id) else {
            return nil
        }
        var isDirectory: ObjCBool = false
        return FileManager.default.fileExists(atPath: root.path, isDirectory: &isDirectory) && isDirectory.boolValue ? root : nil
    }

    /// Caches `realpath` verification (and bounded read-only directory descriptors) for the installed
    /// bundle root and visited parent directories while enforcing `fstatat`/`lstat` `S_IFREG` per leaf.
    final class CurrentBundleFileResolver {
        private static let maxCachedDirectoryDescriptors = 64

        private let standardizedRootPath: String
        private let realRootPath: String
        private let realRootPrefix: String
        private let lock = NSLock()
        private var verifiedParents: [String: CurrentBundleParentVerdict]
        private var openDirectoryCount = 0

        init?(bundleRoot: URL) {
            guard let realRootPtr = Darwin.realpath(bundleRoot.path, nil) else {
                return nil
            }
            defer { free(realRootPtr) }
            let realRootPath = String(cString: realRootPtr)
            self.standardizedRootPath = CapgoUpdater.standardizedBasePath(bundleRoot)
            self.realRootPath = realRootPath
            self.realRootPrefix = realRootPath.hasSuffix("/") ? realRootPath : "\(realRootPath)/"
            var rootInfo = Darwin.stat()
            guard fstatat(AT_FDCWD, realRootPath, &rootInfo, 0) == 0 else {
                return nil
            }
            let rootFD = Self.openVerifiedLookupDirectory(realRootPath, device: rootInfo.st_dev, inode: rootInfo.st_ino)
            if rootFD >= 0 {
                self.openDirectoryCount = 1
            }
            self.verifiedParents = ["": .allowed(descriptor: rootFD, device: rootInfo.st_dev, inode: rootInfo.st_ino)]
        }

        /// Opens a directory for `fstatat` leaf lookups. Search-only (`0111`) parents are opened with `O_SEARCH`,
        /// which still binds no-follow leaf lookups to that directory.
        static func openLookupDirectory(_ path: String) -> Int32 {
            // Trailing slashes make Darwin follow a last-component symlink even with O_NOFOLLOW.
            let lookupPath = (path.count > 1 && path.hasSuffix("/")) ? String(path.dropLast()) : path
            let descriptor = Darwin.open(lookupPath, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW)
            if descriptor >= 0 || errno != EACCES {
                return descriptor
            }
            return Darwin.open(lookupPath, O_SEARCH | O_CLOEXEC | O_NOFOLLOW)
        }

        /// Opens `path` and keeps the handle only if it is the directory generation `device`/`inode` that was
        /// verified; otherwise returns -1 so lookups use a per-call handle that is re-verified.
        static func openVerifiedLookupDirectory(_ path: String, device: dev_t, inode: ino_t) -> Int32 {
            let descriptor = openLookupDirectory(path)
            guard descriptor >= 0 else {
                return -1
            }
            var opened = Darwin.stat()
            guard fstat(descriptor, &opened) == 0, opened.st_dev == device, opened.st_ino == inode else {
                Darwin.close(descriptor)
                return -1
            }
            return descriptor
        }

        deinit {
            for verdict in verifiedParents.values {
                if case let .allowed(descriptor, _, _) = verdict, descriptor >= 0 {
                    Darwin.close(descriptor)
                }
            }
        }

        func resolve(fileName: String) -> URL? {
            guard let normalizedRelative = try? CapgoUpdater.normalizeManifestRelativePath(fileName) else {
                return nil
            }
            return resolveNormalized(relativePath: normalizedRelative)
        }

        func resolveNormalized(relativePath: String) -> URL? {
            return resolveNormalizedIdentity(relativePath: relativePath)?.url
        }

        private func resolveNormalizedIdentity(relativePath: String) -> (url: URL, device: dev_t, inode: ino_t)? {
            let relativeParent: String
            let leafName: Substring
            let utf8 = relativePath.utf8
            if let lastSlash = utf8.lastIndex(of: 0x2F) {
                relativeParent = String(Substring(utf8[..<lastSlash]))
                leafName = Substring(utf8[utf8.index(after: lastSlash)...])
            } else {
                relativeParent = ""
                leafName = relativePath[...]
            }
            guard case let .allowed(parentFD, parentDevice, parentInode) = parentVerdict(for: relativeParent) else {
                return nil
            }

            let parentPath = standardizedRootPath + relativeParent
            let filePath = standardizedRootPath + relativePath
            var info = Darwin.stat()
            let statSucceeded: Bool
            if parentFD >= 0 {
                statSucceeded = leafName.withCString { fstatat(parentFD, $0, &info, AT_SYMLINK_NOFOLLOW) == 0 }
            } else {
                // Beyond the descriptor cap: open the parent briefly and bind the leaf lookup to that handle after
                // confirming it is the validated directory generation (no path-only leaf lookup). The handle is opened
                // through the contained real path, so in-bundle directory symlinks resolve like the cached handles
                // while `O_NOFOLLOW` still refuses a component swapped after `realpath`.
                let tempFD = realParentPathInsideRoot(parentPath).map { Self.openLookupDirectory($0) } ?? -1
                if tempFD >= 0 {
                    defer { Darwin.close(tempFD) }
                    var openedInfo = Darwin.stat()
                    statSucceeded = fstat(tempFD, &openedInfo) == 0
                        && openedInfo.st_dev == parentDevice && openedInfo.st_ino == parentInode
                        && leafName.withCString { fstatat(tempFD, $0, &info, AT_SYMLINK_NOFOLLOW) == 0 }
                } else {
                    statSucceeded = false
                }
            }
            guard statSucceeded, (info.st_mode & S_IFMT) == S_IFREG else {
                return nil
            }
            // Misses stay on the handle-bound lookup above. A hit's pathname is reopened later (hash), so the whole
            // parent path must still resolve, through every ancestor, to the verified directory inside the bundle:
            // a moved ancestor replaced by a symlink keeps the parent's inode but escapes the root.
            guard parentPathStillResolvesInsideRoot(parentPath, device: parentDevice, inode: parentInode) else {
                return nil
            }
            return (URL(fileURLWithPath: filePath, isDirectory: false), info.st_dev, info.st_ino)
        }

        /// `realpath` of `parentPath` when it stays inside the real bundle root, else nil.
        private func realParentPathInsideRoot(_ parentPath: String) -> String? {
            guard let realParentPtr = Darwin.realpath(parentPath, nil) else {
                return nil
            }
            defer { free(realParentPtr) }
            let realParentPath = String(cString: realParentPtr)
            guard realParentPath == realRootPath || CapgoUpdater.pathHasUTF8Prefix(realParentPath, prefix: realRootPrefix) else {
                return nil
            }
            return realParentPath
        }

        private func parentPathStillResolvesInsideRoot(_ parentPath: String, device: dev_t, inode: ino_t) -> Bool {
            guard let realParentPath = realParentPathInsideRoot(parentPath) else {
                return false
            }
            var parentInfo = Darwin.stat()
            return fstatat(AT_FDCWD, realParentPath, &parentInfo, 0) == 0
                && parentInfo.st_dev == device && parentInfo.st_ino == inode
        }

        private func parentVerdict(for relativeParent: String) -> CurrentBundleParentVerdict {
            lock.lock()
            let cached = verifiedParents[relativeParent]
            lock.unlock()
            if let cached {
                return cached
            }

            let parentPath = standardizedRootPath + relativeParent
            var verifiedRealParent: String?
            var realParentInfo = Darwin.stat()
            if let realParentPtr = Darwin.realpath(parentPath, nil) {
                defer { free(realParentPtr) }
                let realParentPath = String(cString: realParentPtr)
                if realParentPath == realRootPath || CapgoUpdater.pathHasUTF8Prefix(realParentPath, prefix: realRootPrefix),
                   fstatat(AT_FDCWD, realParentPath, &realParentInfo, 0) == 0 {
                    verifiedRealParent = realParentPath
                }
            }

            lock.lock()
            defer { lock.unlock() }
            if let existing = verifiedParents[relativeParent] {
                return existing
            }
            let verdict: CurrentBundleParentVerdict
            if let realParentPath = verifiedRealParent {
                var descriptor: Int32 = -1
                if openDirectoryCount < Self.maxCachedDirectoryDescriptors {
                    descriptor = Self.openVerifiedLookupDirectory(
                        realParentPath,
                        device: realParentInfo.st_dev,
                        inode: realParentInfo.st_ino
                    )
                    if descriptor >= 0 {
                        openDirectoryCount += 1
                    }
                }
                verdict = .allowed(descriptor: descriptor, device: realParentInfo.st_dev, inode: realParentInfo.st_ino)
            } else {
                verdict = .rejected
            }
            verifiedParents[relativeParent] = verdict
            return verdict
        }
    }

    /// Snapshots hash-named regular-file candidates in `Caches/capgo_downloads` via a single
    /// POSIX `fdopendir`/`readdir` pass for large manifests (or direct `fstatat` for small manifests
    /// / oversized caches) and validates matching keys with `fstatat(AT_SYMLINK_NOFOLLOW)`,
    /// falling back to path-based `lstat` when the cache directory is searchable (`0111`) but not readable.
    final class ManifestCacheSnapshot {
        private static let snapshotMinManifestCount = 64

        private let cacheFolderPath: String
        private let dirFD: Int32
        private let directoryMissing: Bool
        /// Lowercased candidate names from `readdir`; `nil` probes directly via `fstatat`/`lstat`.
        private let candidateLowerNames: Set<String>?
        /// Directory change time when the candidate set was taken; a later change (e.g. a concurrent download
        /// publishing a cache file) makes snapshot misses non-definitive, so lookups fall back to live probes.
        private let snapshotChangeTime: timespec?

        init(cacheFolder: URL, manifestCount: Int) {
            let folderPath = cacheFolder.path
            self.cacheFolderPath = folderPath.hasSuffix("/") ? folderPath : "\(folderPath)/"
            let descriptor = Darwin.open(folderPath, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
            if descriptor < 0 {
                let openError = errno
                self.dirFD = -1
                self.directoryMissing = openError == ENOENT || openError == ENOTDIR
                self.candidateLowerNames = nil
                self.snapshotChangeTime = nil
                return
            }
            self.dirFD = descriptor
            self.directoryMissing = false
            if manifestCount >= Self.snapshotMinManifestCount {
                let before = Self.changeTime(of: descriptor)
                let names = Self.scanLowercasedCandidateNames(descriptor: descriptor, manifestCount: manifestCount)
                let after = Self.changeTime(of: descriptor)
                // Only trust the snapshot when the directory did not change while it was being read.
                if let names, let before, let after, before.tv_sec == after.tv_sec, before.tv_nsec == after.tv_nsec {
                    self.candidateLowerNames = names
                    self.snapshotChangeTime = before
                } else {
                    self.candidateLowerNames = nil
                    self.snapshotChangeTime = nil
                }
            } else {
                self.candidateLowerNames = nil
                self.snapshotChangeTime = nil
            }
        }

        private static func changeTime(of descriptor: Int32) -> timespec? {
            var info = Darwin.stat()
            guard fstat(descriptor, &info) == 0 else {
                return nil
            }
            return info.st_mtimespec
        }

        private func descriptorIsLiveDirectory() -> Bool {
            var open = Darwin.stat()
            var live = Darwin.stat()
            guard fstat(dirFD, &open) == 0, fstatat(AT_FDCWD, cacheFolderPath, &live, 0) == 0 else {
                return false
            }
            return open.st_dev == live.st_dev && open.st_ino == live.st_ino
        }

        private func snapshotIsCurrent() -> Bool {
            guard let snapshotChangeTime, let now = Self.changeTime(of: dirFD) else {
                return false
            }
            return now.tv_sec == snapshotChangeTime.tv_sec && now.tv_nsec == snapshotChangeTime.tv_nsec
        }

        private static func scanLowercasedCandidateNames(descriptor: Int32, manifestCount: Int) -> Set<String>? {
            let dupFD = Darwin.dup(descriptor)
            guard dupFD >= 0, let dir = fdopendir(dupFD) else {
                if dupFD >= 0 {
                    Darwin.close(dupFD)
                }
                return nil
            }
            defer { closedir(dir) }

            let maxSnapshotEntries = max(manifestCount * 4, 2048)
            var discovered = Set<String>()
            discovered.reserveCapacity(min(manifestCount, 4096))
            var seen = 0

            while true {
                // `readdir` returns nil for both EOF and errors. A partial scan must not become authoritative.
                errno = 0
                guard let entry = readdir(dir) else {
                    if errno != 0 {
                        return nil
                    }
                    break
                }
                let dType = Int32(entry.pointee.d_type)
                guard dType == DT_REG || dType == DT_UNKNOWN else {
                    continue
                }
                let length = Int(entry.pointee.d_namlen)
                // Reusable cache entries are `{64-hex-sha256}_{filename}` (at least 65 bytes).
                guard length >= 65 else {
                    continue
                }
                seen += 1
                if seen > maxSnapshotEntries {
                    // Cache directory is much larger than this manifest; fall back to direct fstatat.
                    return nil
                }
                // `nil`: not a `{hash}_` candidate; `.some(nil)`: candidate whose name is not plain ASCII.
                let candidate: String?? = withUnsafeBytes(of: &entry.pointee.d_name) { raw in
                    guard length <= raw.count, raw[64] == 0x5F else {
                        return nil
                    }
                    let bytes = raw.prefix(length)
                    guard bytes.allSatisfy({ $0 < 0x80 }) else {
                        return .some(nil)
                    }
                    return .some(String(bytes: bytes, encoding: .utf8))
                }
                guard let candidate else {
                    continue
                }
                let name = candidate
                // An ASCII key can match a non-ASCII entry under APFS case/normalization folding (e.g. `ss` vs `ß`),
                // which lowercasing cannot model; such directories get no snapshot and lookups probe the filesystem.
                guard let name, name.utf8.allSatisfy({ $0 < 0x80 }) else {
                    return nil
                }
                discovered.insert(name.lowercased())
            }
            return discovered
        }

        deinit {
            if dirFD >= 0 {
                Darwin.close(dirFD)
            }
        }

        func containsReusable(expectedHash: String, fileName: Substring) -> Bool {
            guard CapgoUpdater.isSafeCacheHash(expectedHash), expectedHash.count == 64 else {
                return false
            }
            let key = "\(expectedHash)_\(fileName)"
            if directoryMissing {
                // The cache folder may have been created after this snapshot (e.g. by a concurrent download).
                return CapgoUpdater.isReusableCacheFilePath(cacheFolderPath + key, expectedHash: expectedHash)
            }
            // The open descriptor must still be the live cache directory; a replaced cache is probed by path.
            guard dirFD >= 0, descriptorIsLiveDirectory() else {
                return CapgoUpdater.isReusableCacheFilePath(cacheFolderPath + key, expectedHash: expectedHash)
            }
            // Lowercase filtering only matches APFS case-insensitive lookup for ASCII names; for others the
            // filesystem probe stays authoritative.
            if let candidateLowerNames, key.utf8.allSatisfy({ $0 < 0x80 }),
               !candidateLowerNames.contains(key.lowercased()), snapshotIsCurrent() {
                return false
            }
            var info = Darwin.stat()
            guard fstatat(dirFD, key, &info, AT_SYMLINK_NOFOLLOW) == 0,
                  (info.st_mode & S_IFMT) == S_IFREG else {
                return false
            }
            if info.st_size > 0 {
                return true
            }
            return info.st_size == 0 && expectedHash.lowercased() == CapgoUpdater.emptySha256
        }
    }

    /// Regular file at the manifest path inside the installed bundle, or nil. Links out of the bundle are rejected.
    static func resolveCurrentBundleFile(bundleRoot: URL?, fileName: String) -> URL? {
        guard let bundleRoot, let resolver = CurrentBundleFileResolver(bundleRoot: bundleRoot) else {
            return nil
        }
        return resolver.resolve(fileName: fileName)
    }

    private final class ReusableHashBuffer {
        let pointer: UnsafeMutableRawPointer
        let capacity: Int

        init(capacity: Int) {
            self.capacity = capacity
            self.pointer = UnsafeMutableRawPointer.allocate(byteCount: capacity, alignment: 16)
        }

        deinit {
            pointer.deallocate()
        }
    }

    private static func acquireReusableHashBuffer() -> ReusableHashBuffer {
        let dict = Thread.current.threadDictionary
        if let existing = dict[currentBundleHashBufferKey] as? ReusableHashBuffer {
            return existing
        }
        let created = ReusableHashBuffer(capacity: currentBundleHashBufferBytes)
        dict[currentBundleHashBufferKey] = created
        return created
    }

    static func resolveCanonicalDirectoryPath(_ directory: URL) -> String? {
        guard let real = Darwin.realpath(directory.path, nil) else {
            return nil
        }
        defer { free(real) }
        var path = String(cString: real)
        while path.count > 1 && path.hasSuffix("/") {
            path.removeLast()
        }
        return path
    }

    private struct OpenedBundleFile {
        let descriptor: Int32
        let path: String
        let stat: Darwin.stat
    }

    private static func nextReuseTempName(prefix: String) -> String {
        reuseTempSeqLock.lock()
        reuseTempSeq &+= 1
        let seq = reuseTempSeq
        reuseTempSeqLock.unlock()
        return "\(prefix)-\(reuseTempPrefix)-\(seq).tmp"
    }

    private static func normalizedRelativeManifestComponents(_ fileName: String) -> [String]? {
        let target = fileName.hasSuffix(".br") ? fileName.dropLast(3) : Substring(fileName)
        let utf8 = target.utf8
        guard !utf8.isEmpty,
              utf8.first != UInt8(ascii: "/"),
              !utf8.contains(UInt8(ascii: "\\")),
              !utf8.contains(0) else {
            return nil
        }
        // Split on UTF-8 '/' bytes (matching POSIX/kernel path resolution) so combining marks after '/'
        // cannot merge a separator into a grapheme cluster and skip intermediate-directory lstat checks.
        var components: [String] = []
        for slice in utf8.split(separator: UInt8(ascii: "/"), omittingEmptySubsequences: true) {
            if slice.elementsEqual("..".utf8) {
                return nil
            }
            if slice.elementsEqual(".".utf8) {
                continue
            }
            guard let segment = String(bytes: slice, encoding: .utf8) else {
                return nil
            }
            components.append(segment)
        }
        return components.isEmpty ? nil : components
    }

    private static func openCurrentBundleFileForReuse(
        bundleRoot: URL?,
        bundleRealPath: String?,
        fileName: String,
        maxBytes: UInt64
    ) -> OpenedBundleFile? {
        guard let bundleRoot,
              let realRoot = bundleRealPath ?? resolveCanonicalDirectoryPath(bundleRoot),
              let components = normalizedRelativeManifestComponents(fileName) else {
            return nil
        }
        let prefix = realRoot == "/" ? "" : realRoot
        var resolvedPath = prefix
        if components.count > 1 {
            var dirStat = Darwin.stat()
            for index in 0..<(components.count - 1) {
                resolvedPath += "/\(components[index])"
                guard Darwin.lstat(resolvedPath, &dirStat) == 0,
                      (dirStat.st_mode & S_IFMT) == S_IFDIR else {
                    return nil
                }
            }
        }
        resolvedPath += "/\(components[components.count - 1])"
        let descriptor = Darwin.open(resolvedPath, O_RDONLY | O_NOFOLLOW | O_NONBLOCK)
        guard descriptor >= 0 else {
            return nil
        }
        var fileStat = Darwin.stat()
        guard Darwin.fstat(descriptor, &fileStat) == 0,
              (fileStat.st_mode & S_IFMT) == S_IFREG,
              fileStat.st_size >= 0,
              UInt64(fileStat.st_size) <= maxBytes else {
            Darwin.close(descriptor)
            return nil
        }
        return OpenedBundleFile(descriptor: descriptor, path: resolvedPath, stat: fileStat)
    }

    private static func readOpenDescriptor(
        _ descriptor: Int32,
        into buffer: UnsafeMutableRawPointer,
        count: Int
    ) -> Int {
        while true {
            let bytesRead = Darwin.read(descriptor, buffer, count)
            if bytesRead < 0 && errno == EINTR {
                continue
            }
            return bytesRead
        }
    }

    private static func writeAllBytes(
        _ buffer: UnsafeMutableRawPointer,
        count: Int,
        to outDescriptor: Int32
    ) -> Bool {
        var offset = 0
        while offset < count {
            let written = Darwin.write(outDescriptor, buffer.advanced(by: offset), count - offset)
            if written < 0 && errno == EINTR {
                continue
            }
            guard written > 0 else {
                return false
            }
            offset += written
        }
        return true
    }

    private static func hashOpenDescriptorIfMatches(
        descriptor: Int32,
        expectedHash: String,
        maxBytes: UInt64,
        buffer: ReusableHashBuffer
    ) -> Int64? {
        let hasher = CryptoCipher.RunningChecksum()
        var totalRead: UInt64 = 0
        while true {
            let bytesRead = readOpenDescriptor(descriptor, into: buffer.pointer, count: buffer.capacity)
            if bytesRead < 0 {
                return nil
            }
            if bytesRead == 0 {
                break
            }
            totalRead += UInt64(bytesRead)
            if totalRead > maxBytes {
                return nil
            }
            hasher.update(UnsafeRawBufferPointer(start: buffer.pointer, count: bytesRead))
        }
        return hasher.matchesHex(expectedHash) ? Int64(totalRead) : nil
    }

    private static func sameVerifiedFile(_ lhs: Darwin.stat, _ rhs: Darwin.stat, expectedSize: Int64) -> Bool {
        return (rhs.st_mode & S_IFMT) == S_IFREG
            && lhs.st_dev == rhs.st_dev
            && lhs.st_ino == rhs.st_ino
            && lhs.st_size == expectedSize
            && rhs.st_size == expectedSize
            && lhs.st_mtimespec.tv_sec == rhs.st_mtimespec.tv_sec
            && lhs.st_mtimespec.tv_nsec == rhs.st_mtimespec.tv_nsec
    }

    private static func openTempOutputFile(_ temp: URL) -> Int32 {
        var outDescriptor = Darwin.open(temp.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        if outDescriptor < 0 && errno == ENOENT {
            try? FileManager.default.createDirectory(at: temp.deletingLastPathComponent(), withIntermediateDirectories: true)
            outDescriptor = Darwin.open(temp.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW, 0o644)
        }
        return outDescriptor
    }

    private static func copyVerifiedFromOpenDescriptor(
        descriptor: Int32,
        to temp: URL,
        expectedHash: String,
        maxBytes: UInt64,
        buffer: ReusableHashBuffer
    ) -> Bool {
        guard Darwin.lseek(descriptor, 0, SEEK_SET) == 0 else {
            return false
        }
        let outDescriptor = openTempOutputFile(temp)
        guard outDescriptor >= 0 else {
            return false
        }
        var outClosed = false
        defer {
            if !outClosed {
                Darwin.close(outDescriptor)
            }
        }
        let hasher = CryptoCipher.RunningChecksum()
        var totalCopied: UInt64 = 0
        while true {
            let bytesRead = readOpenDescriptor(descriptor, into: buffer.pointer, count: buffer.capacity)
            if bytesRead < 0 {
                return false
            }
            if bytesRead == 0 {
                break
            }
            totalCopied += UInt64(bytesRead)
            if totalCopied > maxBytes {
                return false
            }
            hasher.update(UnsafeRawBufferPointer(start: buffer.pointer, count: bytesRead))
            guard writeAllBytes(buffer.pointer, count: bytesRead, to: outDescriptor) else {
                return false
            }
        }
        outClosed = true
        return Darwin.close(outDescriptor) == 0 && hasher.matchesHex(expectedHash)
    }

    private static func repopulateDeltaCacheBestEffort(from verifiedFile: URL, to cacheFilePath: URL, expectedHash: String) {
        if Darwin.link(verifiedFile.path, cacheFilePath.path) == 0 {
            return
        }
        if errno == ENOENT {
            let cacheParent = cacheFilePath.deletingLastPathComponent()
            try? FileManager.default.createDirectory(at: cacheParent, withIntermediateDirectories: true)
            if Darwin.link(verifiedFile.path, cacheFilePath.path) == 0 {
                return
            }
        }
        if errno == EEXIST {
            var existing = Darwin.stat()
            if Darwin.lstat(cacheFilePath.path, &existing) == 0 && (existing.st_mode & S_IFMT) == S_IFREG {
                if existing.st_size > 0 || (existing.st_size == 0 && expectedHash.lowercased() == emptySha256) {
                    return
                }
            }
            let cacheParent = cacheFilePath.deletingLastPathComponent()
            let cacheTemp = cacheParent.appendingPathComponent(nextReuseTempName(prefix: "capgo-cache"))
            guard Darwin.link(verifiedFile.path, cacheTemp.path) == 0 else {
                return
            }
            defer { Darwin.unlink(cacheTemp.path) }
            _ = Darwin.rename(cacheTemp.path, cacheFilePath.path)
        }
    }

    private func installVerifiedOpenedBundleFile(
        opened: OpenedBundleFile,
        totalRead: Int64,
        destination: URL,
        expectedHash: String,
        buffer: ReusableHashBuffer
    ) -> Bool {
        let maxBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
        let parent = destination.deletingLastPathComponent()
        let temp = parent.appendingPathComponent(Self.nextReuseTempName(prefix: "capgo-reuse"))
        defer { Darwin.unlink(temp.path) }

        let linkFn = currentBundleLinkOverrideForTesting ?? { Darwin.link($0, $1) }
        var linkResult = linkFn(opened.path, temp.path)
        if linkResult != 0 && errno == ENOENT && !FileManager.default.fileExists(atPath: parent.path) {
            try? FileManager.default.createDirectory(at: parent, withIntermediateDirectories: true)
            linkResult = linkFn(opened.path, temp.path)
        }

        if linkResult == 0 {
            var tempStat = Darwin.stat()
            guard Darwin.lstat(temp.path, &tempStat) == 0,
                  Self.sameVerifiedFile(opened.stat, tempStat, expectedSize: totalRead) else {
                return false
            }
            return Darwin.rename(temp.path, destination.path) == 0
        }

        guard Self.copyVerifiedFromOpenDescriptor(
            descriptor: opened.descriptor,
            to: temp,
            expectedHash: expectedHash,
            maxBytes: maxBytes,
            buffer: buffer
        ) else {
            return false
        }
        return Darwin.rename(temp.path, destination.path) == 0
    }

    /// Reuses a file of the installed bundle when the delta cache lost it. Hashes the open read-only descriptor first
    /// so modified files return immediately with zero filesystem mutations (`link`/`unlink`). On checksum match,
    /// hardlinks with `(st_dev, st_ino)` verification (falling back to a verified copy from the open fd) and
    /// best-effort repopulates the delta cache.
    internal func tryReuseCurrentBundleFile(
        bundleRoot: URL?,
        fileName: String,
        to destination: URL,
        expectedHash: String,
        bundleRealPath: String? = nil,
        cacheFilePath: URL? = nil
    ) -> Bool {
        guard Self.isSha256Hex(expectedHash) else {
            return false
        }
        let maxBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
        guard let opened = Self.openCurrentBundleFileForReuse(
            bundleRoot: bundleRoot,
            bundleRealPath: bundleRealPath,
            fileName: fileName,
            maxBytes: maxBytes
        ) else {
            return false
        }
        defer { Darwin.close(opened.descriptor) }

        let reusableBuffer = Self.acquireReusableHashBuffer()
        guard let totalRead = Self.hashOpenDescriptorIfMatches(
            descriptor: opened.descriptor,
            expectedHash: expectedHash,
            maxBytes: maxBytes,
            buffer: reusableBuffer
        ), totalRead == opened.stat.st_size else {
            return false
        }

        currentBundleAfterHashHookForTesting?()

        let installed = installVerifiedOpenedBundleFile(
            opened: opened,
            totalRead: totalRead,
            destination: destination,
            expectedHash: expectedHash,
            buffer: reusableBuffer
        )
        if installed, let cacheFilePath {
            Self.repopulateDeltaCacheBestEffort(from: destination, to: cacheFilePath, expectedHash: expectedHash)
        }
        return installed
    }

    static let missingFilesParallelThreshold = 64
    private static let missingFilesMaxWorkers = 4
    private static let missingFilesHashBufferBytes = 64 * 1024

    static func missingFilesWorkerCount() -> Int {
        return max(1, min(missingFilesMaxWorkers, ProcessInfo.processInfo.activeProcessorCount))
    }

    @inline(__always)
    private static func hexNibble(_ byte: UInt8) -> UInt8? {
        switch byte {
        case 0x30...0x39: return byte - 0x30
        case 0x61...0x66: return byte - 0x61 + 10
        case 0x41...0x46: return byte - 0x41 + 10
        default: return nil
        }
    }

    private static func digestMatchesExpectedHex(_ digest: [UInt8], expectedHash: String) -> Bool {
        let utf8 = expectedHash.utf8
        guard utf8.count == Int(CC_SHA256_DIGEST_LENGTH) * 2 else {
            return false
        }
        var iterator = utf8.makeIterator()
        for byte in digest {
            guard let hiChar = iterator.next(),
                  let loChar = iterator.next(),
                  let highNibble = hexNibble(hiChar),
                  let lowNibble = hexNibble(loChar),
                  ((highNibble << 4) | lowNibble) == byte else {
                return false
            }
        }
        return true
    }

    /// Streams a regular file into a caller-owned scratch buffer using POSIX `O_NOFOLLOW` + `fstat`
    /// and CommonCrypto SHA-256, avoiding per-file `FileHandle`/`Data` churn while deterministically
    /// closing the file descriptor.
    /// Pass `followSymlinks: true` only for trusted read-only sources such as the signed app bundle,
    /// where builtin symlinks are valid reuse sources.
    static func verifyRegularFileChecksum(
        file: URL,
        expectedHash: String,
        buffer: UnsafeMutableRawPointer,
        bufferSize: Int,
        followSymlinks: Bool = false
    ) -> Bool {
        guard expectedHash.utf8.count == Int(CC_SHA256_DIGEST_LENGTH) * 2 else {
            return false
        }
        let flags = O_RDONLY | O_NONBLOCK | O_CLOEXEC | (followSymlinks ? 0 : O_NOFOLLOW)
        let fileDescriptor = Darwin.open(file.path, flags)
        return verifyOpenRegularFileChecksum(
            fileDescriptor: fileDescriptor,
            expectedHash: expectedHash,
            buffer: buffer,
            bufferSize: bufferSize
        )
    }

    /// Opens a normalized relative path anchored at `directoryFd` with `O_NOFOLLOW_ANY` so any file
    /// or intermediate directory symlink inside the bundle is rejected atomically while hard-linked
    /// regular files (such as delta-cache links) remain valid under concurrent lookups.
    static func verifyRegularFileChecksum(
        relativePath: String,
        inDirectoryFd directoryFd: Int32,
        expectedHash: String,
        buffer: UnsafeMutableRawPointer,
        bufferSize: Int
    ) -> Bool {
        guard directoryFd >= 0, expectedHash.utf8.count == Int(CC_SHA256_DIGEST_LENGTH) * 2 else {
            return false
        }
        let fileDescriptor = Darwin.openat(
            directoryFd,
            relativePath,
            O_RDONLY | O_NOFOLLOW_ANY | O_NONBLOCK | O_CLOEXEC
        )
        return verifyOpenRegularFileChecksum(
            fileDescriptor: fileDescriptor,
            expectedHash: expectedHash,
            buffer: buffer,
            bufferSize: bufferSize
        )
    }

    private static func verifyOpenRegularFileChecksum(
        fileDescriptor: Int32,
        expectedHash: String,
        buffer: UnsafeMutableRawPointer,
        bufferSize: Int
    ) -> Bool {
        guard fileDescriptor >= 0 else {
            return false
        }
        defer { _ = Darwin.close(fileDescriptor) }

        var info = Darwin.stat()
        guard Darwin.fstat(fileDescriptor, &info) == 0, (info.st_mode & S_IFMT) == S_IFREG else {
            return false
        }

        var ctx = CC_SHA256_CTX()
        CC_SHA256_Init(&ctx)
        while true {
            let bytesRead = Darwin.read(fileDescriptor, buffer, bufferSize)
            if bytesRead > 0 {
                CC_SHA256_Update(&ctx, buffer, CC_LONG(bytesRead))
            } else if bytesRead == 0 {
                break
            } else if errno == EINTR {
                continue
            } else {
                return false
            }
        }
        var digest = [UInt8](repeating: 0, count: Int(CC_SHA256_DIGEST_LENGTH))
        CC_SHA256_Final(&digest, &ctx)
        return digestMatchesExpectedHex(digest, expectedHash: expectedHash)
    }

    /// Lexically normalized manifest path (`.br` stripped) or nil; same rules as `normalizeManifestRelativePath`.
    static func normalizedRelativeManifestPath(_ fileName: String) -> String? {
        try? normalizeManifestRelativePath(fileName)
    }

    private static func openDirectoryDescriptor(_ url: URL?) -> Int32 {
        guard let url else {
            return -1
        }
        return Darwin.open(url.path, O_RDONLY | O_DIRECTORY | O_CLOEXEC)
    }

    /// Read-only lookup state shared by the missing-files workers. `ManifestCacheSnapshot` is immutable after
    /// init, `CurrentBundleFileResolver` locks its parent cache and the builtin hash table is a value copy, so one
    /// context can be read from every worker concurrently. Hash buffers are per worker, never shared.
    private final class MissingFilesCheckContext {
        let standardizedBuiltinBasePath: String
        let builtinHashes: [String: BuiltinHashEntry]
        let cacheSnapshot: ManifestCacheSnapshot
        let currentBundleResolver: CurrentBundleFileResolver?
        /// Installed bundle root, opened once so each hash is an `openat(..., O_NOFOLLOW_ANY)` below it.
        let currentBundleDirFd: Int32

        init(
            standardizedBuiltinBasePath: String,
            builtinHashes: [String: BuiltinHashEntry],
            cacheSnapshot: ManifestCacheSnapshot,
            currentBundleResolver: CurrentBundleFileResolver?,
            currentBundleDirFd: Int32
        ) {
            self.standardizedBuiltinBasePath = standardizedBuiltinBasePath
            self.builtinHashes = builtinHashes
            self.cacheSnapshot = cacheSnapshot
            self.currentBundleResolver = currentBundleResolver
            self.currentBundleDirFd = currentBundleDirFd
        }

        deinit {
            if currentBundleDirFd >= 0 {
                _ = Darwin.close(currentBundleDirFd)
            }
        }
    }

    private final class MissingFilesBatchCursor {
        private let lock = NSLock()
        private var nextIndex = 0
        private let count: Int
        private let batchSize: Int

        init(count: Int, batchSize: Int) {
            self.count = count
            self.batchSize = max(1, batchSize)
        }

        deinit {}

        func claimBatch() -> Range<Int>? {
            lock.lock()
            defer { lock.unlock() }
            guard nextIndex < count else {
                return nil
            }
            let start = nextIndex
            let end = min(start + batchSize, count)
            nextIndex = end
            return start..<end
        }
    }

    private func makeMissingFilesCheckContext(manifestCount: Int) -> MissingFilesCheckContext {
        let currentBundle = currentBundleRoot()
        let resolver = currentBundle.flatMap { CurrentBundleFileResolver(bundleRoot: $0) }
        return MissingFilesCheckContext(
            standardizedBuiltinBasePath: Self.standardizedBasePath(self.builtinFolderURL()),
            builtinHashes: self.builtinHashes(),
            cacheSnapshot: ManifestCacheSnapshot(cacheFolder: cacheFolder, manifestCount: manifestCount),
            currentBundleResolver: resolver,
            currentBundleDirFd: resolver == nil ? -1 : Self.openDirectoryDescriptor(currentBundle)
        )
    }

    private func isManifestEntryAvailableLocally(
        entry: ManifestEntry,
        fileHash: String?,
        context: MissingFilesCheckContext,
        hashBuffer: UnsafeMutableRawPointer,
        onBuiltinMatch: ((URL) -> Void)? = nil
    ) -> Bool {
        guard let fileName = entry.file_name,
              let fileHash, !fileHash.isEmpty else {
            return false
        }

        // The .br suffix describes transport; builtin assets are uncompressed.
        guard let normalizedRelative = try? Self.normalizeManifestRelativePath(fileName) else {
            return false
        }
        let fileNameWithoutPath = Self.lastPathComponent(of: fileName)
        let isBrotli = fileName.hasSuffix(".br")
        let cacheBaseName = isBrotli ? fileNameWithoutPath.dropLast(3) : fileNameWithoutPath
        if Self.isSafeCacheHash(fileHash) {
            // Cache files are named `{hash}_{filename}` and were checksum-verified
            // when written. Re-hashing every hit re-reads the whole bundle and
            // OOMs/janks low-RAM devices during getMissing / delta apply.
            if context.cacheSnapshot.containsReusable(expectedHash: fileHash, fileName: cacheBaseName) {
                return true
            }

            if isBrotli, context.cacheSnapshot.containsReusable(expectedHash: fileHash, fileName: fileNameWithoutPath) {
                return true
            }
        }

        let builtinFilePath = URL(
            fileURLWithPath: context.standardizedBuiltinBasePath + normalizedRelative,
            isDirectory: false
        )
        if builtinFileMatches(
            builtinFilePath,
            expectedHash: fileHash,
            hashes: context.builtinHashes,
            hashBuffer: hashBuffer
        ) {
            onBuiltinMatch?(builtinFilePath)
            return true
        }

        // Same last local source as the download itself, so the reported size matches what is transferred.
        // The resolver keeps the realpath containment checks; the hash then opens the file below the bundle root
        // with O_NOFOLLOW_ANY (like the reuse path's lstat walk, no symlink component at all) and fstat S_IFREG.
        guard context.currentBundleResolver?.resolveNormalized(relativePath: normalizedRelative) != nil else {
            return false
        }
        return Self.verifyRegularFileChecksum(
            relativePath: normalizedRelative,
            inDirectoryFd: context.currentBundleDirFd,
            expectedHash: fileHash,
            buffer: hashBuffer,
            bufferSize: Self.missingFilesHashBufferBytes
        )
    }

    /// SHA-256 hash-named cache files were verified when written. Existence is
    /// enough for non-empty files; empty files are reused only for the empty SHA-256.
    /// CRC32 (8 hex) is too collision-prone to trust without a re-read.
    static func isReusableCacheFilePath(_ path: String, expectedHash: String) -> Bool {
        guard isSafeCacheHash(expectedHash), expectedHash.count == 64 else {
            return false
        }
        var info = Darwin.stat()
        guard Darwin.lstat(path, &info) == 0, (info.st_mode & S_IFMT) == S_IFREG else {
            return false
        }
        if info.st_size > 0 {
            return true
        }
        return info.st_size == 0 && expectedHash.lowercased() == Self.emptySha256
    }

    private func isReusableCacheFile(_ url: URL, expectedHash: String) -> Bool {
        return Self.isReusableCacheFilePath(url.path, expectedHash: expectedHash)
    }

    static func isSafeCacheHash(_ hash: String) -> Bool {
        let count = hash.count
        guard count == 64 || count == 8 else {
            return false
        }
        return hash.unicodeScalars.allSatisfy { scalar in
            (0x30...0x39).contains(scalar.value) ||
                (0x41...0x46).contains(scalar.value) ||
                (0x61...0x66).contains(scalar.value)
        }
    }

    public func getMissingBundleFiles(manifest: [ManifestEntry], sessionKey: String) -> [ManifestEntry] {
        let count = manifest.count
        guard count > 0 else {
            return []
        }

        // Decrypt every checksum up front (batched) so the parallel workers only do local lookups.
        let resolvedHashes = resolveManifestFileHashes(manifest: manifest, sessionKey: sessionKey)
        let checkContext = makeMissingFilesCheckContext(manifestCount: count)
        let available = UnsafeMutableBufferPointer<Bool>.allocate(capacity: count)
        available.initialize(repeating: false)
        defer { available.deallocate() }

        let workerCount = count >= Self.missingFilesParallelThreshold ? Self.missingFilesWorkerCount() : 1
        if workerCount <= 1 {
            let buffer = UnsafeMutableRawPointer.allocate(byteCount: Self.missingFilesHashBufferBytes, alignment: 64)
            defer { buffer.deallocate() }
            for idx in 0..<count {
                available[idx] = isManifestEntryAvailableLocally(
                    entry: manifest[idx],
                    fileHash: resolvedHashes[idx],
                    context: checkContext,
                    hashBuffer: buffer
                )
            }
        } else {
            let batchSize = max(1, min(16, count / (workerCount * 4)))
            let cursor = MissingFilesBatchCursor(count: count, batchSize: batchSize)
            DispatchQueue.concurrentPerform(iterations: workerCount) { _ in
                // Each worker owns its scratch buffer; `available` slots are written by exactly one worker.
                let buffer = UnsafeMutableRawPointer.allocate(byteCount: Self.missingFilesHashBufferBytes, alignment: 64)
                defer { buffer.deallocate() }
                while let range = cursor.claimBatch() {
                    for idx in range {
                        available[idx] = isManifestEntryAvailableLocally(
                            entry: manifest[idx],
                            fileHash: resolvedHashes[idx],
                            context: checkContext,
                            hashBuffer: buffer
                        )
                    }
                }
            }
        }

        var missing: [ManifestEntry] = []
        missing.reserveCapacity(count)
        for idx in 0..<count where !available[idx] {
            missing.append(manifest[idx])
        }
        return missing
    }

    public func missingBundleFilesResult(manifest: [ManifestEntry], sessionKey: String) -> [String: Any] {
        let missing = getMissingBundleFiles(manifest: manifest, sessionKey: sessionKey)
        return [
            "missing": missing.map { $0.toDict() },
            "total": manifest.count,
            "missingCount": missing.count,
            "reusableCount": manifest.count - missing.count
        ]
    }

    private func manifestSizeUrl(from updateUrl: URL) -> URL {
        var components = URLComponents(url: updateUrl, resolvingAgainstBaseURL: false)
        let path = components?.path ?? updateUrl.path
        let trimmedPath = path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        components?.path = trimmedPath == ""
            ? "/manifest_size"
            : "/\(trimmedPath)/manifest_size"
        components?.query = nil
        return components?.url ?? updateUrl.appendingPathComponent("manifest_size")
    }

    private func unavailableBundleSizeResult(manifest: [ManifestEntry], error: String) -> [String: Any] {
        return [
            "totalSize": 0,
            "knownFiles": 0,
            "unknownFiles": manifest.count,
            "files": manifest.map {
                var dict = $0.toDict()
                dict["error"] = error
                return dict
            }
        ]
    }

    public func getBundleDownloadSize(updateUrl: URL, version: String?, manifest: [ManifestEntry]) -> [String: Any] {
        if manifest.isEmpty {
            return [
                "totalSize": 0,
                "knownFiles": 0,
                "unknownFiles": 0,
                "files": []
            ]
        }

        var parameters = self.createInfoObject().toParameters()
        parameters["version"] = version ?? ""
        parameters["manifest"] = manifest.map { $0.toDict() }

        guard let request = createRequest(url: manifestSizeUrl(from: updateUrl), method: "POST", parameters: parameters) else {
            return unavailableBundleSizeResult(manifest: manifest, error: "request_error")
        }

        let result = performRequest(request, label: "getBundleDownloadSize")
        if result.timedOut {
            return unavailableBundleSizeResult(manifest: manifest, error: "timeout_error")
        }
        if let error = result.error {
            logger.error("Error getting bundle download size")
            logger.debug("Error: \(error.localizedDescription)")
            return unavailableBundleSizeResult(manifest: manifest, error: "response_error")
        }
        guard let data = result.data,
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return unavailableBundleSizeResult(manifest: manifest, error: "parse_error")
        }

        let statusCode = result.response?.statusCode ?? 0
        if statusCode < 200 || statusCode >= 300 {
            return unavailableBundleSizeResult(manifest: manifest, error: "response_error")
        }

        return json
    }

    private func runBeforeDownload() throws {
        try beforeDownload?()
    }

    public func downloadManifest(manifest: [ManifestEntry], version: String, sessionKey: String, link: String? = nil, comment: String? = nil) throws -> BundleInfo {
        return try self.downloadManifestWithTransferHook(
            manifest: manifest,
            version: version,
            sessionKey: sessionKey,
            link: link,
            comment: comment,
            beforeTransfer: nil
        )
    }

    /// `beforeTransfer` runs once every admission check and entry validation has passed, right before the first
    /// file operation is submitted; throwing from it aborts the attempt without starting a transfer.
    /// A distinct name (not an overload) keeps bare references to `downloadManifest` unambiguous.
    public func downloadManifestWithTransferHook(
        manifest: [ManifestEntry],
        version: String,
        sessionKey: String,
        link: String?,
        comment: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        let id = self.randomString(length: 10)
        let totalFiles = manifest.count

        // Thread-safe counters for concurrent operations
        let progressLock = NSLock()
        var completedFiles = 0
        var lastProgressPercent = -1
        let hasError = AtomicBool(initialValue: false)
        let hasChecksumError = AtomicBool(initialValue: false)
        // Classify this attempt on its own: a block left by an earlier (or concurrent) attempt must not turn a
        // connection loss into an integrity failure. File decryption failures are recorded per bundle ID.
        self.takeDecryptFailure(bundleId: id)
        var downloadError: Error?
        var firstFile: String?
        var failedFiles = 0
        var failureStage = "prepare_or_schedule"
        let started = ProcessInfo.processInfo.systemUptime
        func reportFailure(_ error: Error) {
            if case CustomError.insufficientDiskSpace = error {
                return
            }
            let failure = Self.manifestFailureCause(error)
            var metadata = ["attempt_id": id, "files_completed": String(completedFiles), "files_total": String(totalFiles),
                            "files_failed": String(failedFiles), "error_type": failure.domain, "error_code": String(failure.code),
                            "elapsed_ms": String(Int((ProcessInfo.processInfo.systemUptime - started) * 1000))]
            metadata["failure_stage"] = failureStage
            metadata["last_percent"] = String(max(0, lastProgressPercent))
            metadata["first_file"] = firstFile
            if failure.domain == "StatusCodeError" { metadata["http_status"] = String(failure.code) }
            self.sendStats(
                action: "download_manifest_file_fail", versionName: version,
                oldVersionName: "", metadata: metadata
            )
        }
        let errorLock = NSLock()
        // Downloads the low-space check admitted; nil when there is nothing to enforce.
        var countedDownloads: Int?
        // Builtin files the low-space check counted as copies.
        var countedCopies: Set<String> = []
        // Set when the low-space recount refused, whichever worker error was recorded first.
        var refusedForSpace = false
        let countedDownloadsLock = NSLock()
        /// Local files can disappear after they were counted, and a builtin file found in the cache when counted can
        /// become a copy. The first extra download or uncounted copy counts again, once, while the others wait.
        func admitDownload(builtinCopy fileName: String? = nil) throws {
            countedDownloadsLock.lock()
            defer { countedDownloadsLock.unlock() }
            guard let left = countedDownloads else { return }
            guard left >= 0 else {
                refusedForSpace = true
                throw CustomError.insufficientDiskSpace
            }
            if let fileName {
                guard !countedCopies.contains(fileName) else { return }
                countedDownloads = -1
            } else {
                countedDownloads = left - 1
                guard left == 0 else { return }
            }
            do {
                try checkDiskSpace(estimatedSize: missingFilesDiskEstimate(manifest: manifest, sessionKey: sessionKey).bytes)
            } catch CustomError.insufficientDiskSpace {
                refusedForSpace = true
                throw CustomError.insufficientDiskSpace
            }
            countedDownloads = nil
        }

        func recordInvalidEntry(_ error: Error, _ fileName: String?) {
            failedFiles += 1
            if downloadError == nil {
                downloadError = error
            }
            if firstFile == nil, let fileName, !fileName.isEmpty {
                firstFile = fileName
            }
            hasError.value = true
        }

        let decryptionSession = CryptoCipher.DecryptionSession(publicKey: self.publicKey, sessionKey: sessionKey)
        let builtinFolder = self.builtinFolderURL()
        let destFolder: URL
        do {
            guard !manifest.isEmpty else {
                throw NSError(
                    domain: "ManifestDownloadError",
                    code: 4,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest is empty"]
                )
            }
            try self.requireSessionKeyForEncryptedUpdate(sessionKey: sessionKey, versionName: version)
            try self.requireVersionNotBelowBuiltin(version)
            for entry in manifest {
                if let downloadUrl = entry.download_url, let url = URL(string: downloadUrl) {
                    do {
                        try self.assertAllowedScheme(url)
                    } catch {
                        recordInvalidEntry(error, entry.file_name)
                        throw error
                    }
                }
            }
            try self.runBeforeDownload()
            logger.info("downloadManifest start \(id)")
            destFolder = try self.getBundleDirectory(id: id)

            // Check disk space before starting manifest download (estimate 100KB per file, minimum 50MB)
            do {
                try checkDiskSpace(estimatedSize: Self.manifestDiskEstimate(fileCount: manifest.count))
            } catch CustomError.insufficientDiskSpace {
                // Every file was counted as a download. Refuse only if the files this device really lacks do not fit.
                // Below the fixed minimum counting cannot help: refuse without reading any file.
                try checkDiskSpace(estimatedSize: Self.manifestDiskEstimate(fileCount: 0))
                let estimate = missingFilesDiskEstimate(manifest: manifest, sessionKey: sessionKey)
                try checkDiskSpace(estimatedSize: estimate.bytes)
                countedDownloads = estimate.missing
                countedCopies = estimate.copied
            }

            try FileManager.default.createDirectory(at: cacheFolder, withIntermediateDirectories: true, attributes: nil)
            Self.cleanupOldManifestPartials(in: cacheFolder)
            try FileManager.default.createDirectory(at: destFolder, withIntermediateDirectories: true, attributes: nil)
        } catch {
            reportFailure(error)
            throw error
        }
        // Create and save BundleInfo before starting the download process
        let bundleInfo = BundleInfo(id: id, version: version, status: BundleStatus.DOWNLOADING, downloaded: Date(), checksum: "", link: link, comment: comment)
        self.saveBundleInfo(id: id, bundle: bundleInfo)

        // Send stats for manifest download start
        self.sendStats(
            action: "download_manifest_start", versionName: version,
            oldVersionName: "", metadata: ["attempt_id": id]
        )

        // Notify the start of the download process
        self.notifyDownload(id: id, percent: 0, ignoreMultipleOfTen: true)

        var tasks: [ManifestDownloadTask] = []
        var seenTargets = Set<String>()
        var batchDecrypted: [Result<CryptoCipher.BundleChecksum, Error>?]?
        if !self.publicKey.isEmpty && CryptoCipher.isValidSessionKey(sessionKey) {
            var hashesToDecrypt = [String?](repeating: nil, count: manifest.count)
            var needsBatchDecrypt = false
            for index in 0..<manifest.count {
                let entry = manifest[index]
                guard entry.file_name != nil,
                      entry.download_url != nil,
                      let rawHash = entry.file_hash, !rawHash.isEmpty else {
                    continue
                }
                if usablePredecryptedChecksum(for: entry) == nil {
                    hashesToDecrypt[index] = rawHash
                    needsBatchDecrypt = true
                }
            }
            if needsBatchDecrypt {
                batchDecrypted = CryptoCipher.decryptBundleChecksumsLenient(checksums: hashesToDecrypt, publicKey: self.publicKey)
            }
        }

        for index in 0..<manifest.count {
            let entry = manifest[index]
            autoreleasepool {
                guard let fileName = entry.file_name,
                      let downloadUrl = entry.download_url else {
                    let error = NSError(
                        domain: "ManifestEntryError",
                        code: 1,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Manifest entry is missing file_name or download_url"
                        ]
                    )
                    recordInvalidEntry(error, entry.file_name)
                    logger.error("Manifest entry is missing file_name or download_url")
                    return
                }
                guard let entryFileHash = entry.file_hash, !entryFileHash.isEmpty else {
                    logger.error("Missing file_hash for manifest entry: \(entry.file_name ?? "unknown")")
                    let error = NSError(
                        domain: "ManifestEntryError",
                        code: 2,
                        userInfo: [
                            NSLocalizedDescriptionKey: "Manifest entry is missing file_hash for \(entry.file_name ?? "unknown")"
                        ]
                    )
                    recordInvalidEntry(error, entry.file_name)
                    return
                }
                var fileHash = entryFileHash
                var ciphertextHash: String?

                // Decrypt checksum if needed (done before creating operation)
                if !self.publicKey.isEmpty {
                    if !CryptoCipher.isValidSessionKey(sessionKey) {
                        let error = NSError(
                            domain: "CapgoUpdater",
                            code: 1,
                            userInfo: [NSLocalizedDescriptionKey: "Session key required when public key is present"]
                        )
                        self.sendStats(action: "session_key_required", versionName: version)
                        recordInvalidEntry(error, entry.file_name)
                        logger.error("Public key present but no valid session key provided")
                        return
                    }
                    do {
                        let signed: CryptoCipher.BundleChecksum
                        if let predecrypted = usablePredecryptedChecksum(for: entry) {
                            signed = predecrypted
                        } else if let result = batchDecrypted?[index] {
                            signed = try result.get()
                        } else {
                            signed = try CryptoCipher.decryptBundleChecksum(
                                checksum: fileHash,
                                publicKey: self.publicKey
                            )
                        }
                        fileHash = signed.plain
                        ciphertextHash = signed.ciphertext
                    } catch {
                        recordInvalidEntry(error, entry.file_name)
                        logger.error("Checksum decryption failed")
                        logger.debug("Bundle: \(id), File: \(fileName), Error: \(error)")
                        return
                    }
                }

                let finalFileHash = fileHash
                let fileNameWithoutPath = String(Self.lastPathComponent(of: fileName))
                let isBrotli = fileName.hasSuffix(".br")
                let cacheBaseName = isBrotli ? String(fileNameWithoutPath.dropLast(3)) : fileNameWithoutPath
                let cacheFilePath: URL? = Self.isSafeCacheHash(finalFileHash)
                    ? cacheFolder.appendingPathComponent("\(finalFileHash)_\(cacheBaseName)")
                    : nil
                let legacyCacheFilePath: URL? = isBrotli && cacheFilePath != nil
                    ? cacheFolder.appendingPathComponent("\(finalFileHash)_\(fileNameWithoutPath)")
                    : nil

                let destFileName = isBrotli ? String(fileName.dropLast(3)) : fileName
                let destFilePath: URL
                let builtinFilePath: URL
                do {
                    destFilePath = try Self.resolveManifestTargetPath(baseDirectory: destFolder, fileName: fileName)
                    builtinFilePath = try Self.resolveManifestTargetPath(baseDirectory: builtinFolder, fileName: fileName)
                    if !Self.rememberManifestTarget(&seenTargets, targetFile: destFilePath) {
                        logger.error("Duplicate manifest target path: \(fileName)")
                        self.sendStats(action: "manifest_path_fail", versionName: "\(version):\(fileName)")
                        let error = NSError(
                            domain: "ManifestEntryError",
                            code: 3,
                            userInfo: [
                                NSLocalizedDescriptionKey: "Duplicate manifest target path for \(fileName)"
                            ]
                        )
                        recordInvalidEntry(error, entry.file_name)
                        return
                    }
                } catch {
                    logger.error("Invalid manifest file path: \(fileName)")
                    self.sendStats(action: "manifest_path_fail", versionName: "\(version):\(fileName)")
                    recordInvalidEntry(error, entry.file_name)
                    return
                }

                tasks.append(
                    ManifestDownloadTask(
                        fileName: fileName,
                        downloadUrl: downloadUrl,
                        finalFileHash: finalFileHash,
                        ciphertextHash: ciphertextHash,
                        isBrotli: isBrotli,
                        destFileName: destFileName,
                        destFilePath: destFilePath,
                        builtinFilePath: builtinFilePath,
                        cacheFilePath: cacheFilePath,
                        legacyCacheFilePath: legacyCacheFilePath
                    )
                )
            }
        }

        if hasError.value {
            let resolvedError = downloadError ?? NSError(
                domain: "ManifestDownloadError",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Manifest download failed due to invalid or missing entries"]
            )
            let errorBundle = bundleInfo.setStatus(status: BundleStatus.ERROR.storedValue)
            // Invalid entries (bad path, undecryptable checksum) fail before any transfer: an artifact
            // problem, not an interruption, so it uses the integrity retry budget.
            self.markIntegrityBlockedVersion(version: version)
            // An automatic replacement of an invalid manifest still spends a retry slot (a refusal at the cap ends
            // the same way), so repeated invalid offers of this version stay bounded by the retry budget.
            try? beforeTransfer?()
            self.saveBundleInfo(id: id, bundle: errorBundle)
            removePartialManifestBundleDirectory(destFolder)
            reportFailure(resolvedError)
            throw resolvedError
        }

        // Prepare every parent directory first: a failure here submits no file operation and charges no retry.
        var preparedParents = Set<URL>()
        for task in tasks {
            let parent = task.destFilePath.deletingLastPathComponent()
            guard preparedParents.insert(parent).inserted else { continue }
            do {
                try FileManager.default.createDirectory(
                    at: parent,
                    withIntermediateDirectories: true,
                    attributes: nil
                )
            } catch {
                let errorBundle = bundleInfo.setStatus(status: BundleStatus.ERROR.storedValue)
                self.markInterruptedDownloadBundle(bundleId: id)
                self.saveBundleInfo(id: id, bundle: errorBundle)
                removePartialManifestBundleDirectory(destFolder)
                self.notifyDownload(id: id, percent: 0, bundle: errorBundle)
                recordInvalidEntry(error, task.fileName)
                reportFailure(error)
                throw error
            }
        }

        // Every entry is valid and the destination is prepared: admit the transfer (an automatic retry is charged
        // here), right before the first file operation. A refusal leaves no record behind and starts no operation.
        let retryChargeReceipt = RetryChargeReceipt()
        do {
            // A nested download in the hook must not erase the receipt of an enclosing one.
            let previousReceipt = Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey]
            Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] = retryChargeReceipt
            defer {
                if let previousReceipt {
                    Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] = previousReceipt
                } else {
                    Thread.current.threadDictionary.removeObject(forKey: Self.retryChargeReceiptThreadKey)
                }
            }
            try beforeTransfer?()
        } catch {
            self.saveBundleInfo(id: id, bundle: nil)
            removePartialManifestBundleDirectory(destFolder)
            throw error
        }

        var operations: [Operation] = []
        let currentBundle = currentBundleRoot()
        let currentBundleRealPath = currentBundle.flatMap(Self.resolveCanonicalDirectoryPath)
        let taskTracker = ActiveDownloadTaskTracker()
        let retries = ManifestRetries(
            clock: manifestRetryClock,
            pause: manifestRetryPause,
            shouldStop: { [weak self] in hasError.value || (self?.isStatsStopped() ?? true) },
            launchWaiting: isLaunchWaitingForUpdate
        )
        let taskGroups = Self.groupManifestTasks(
            tasks,
            sessionKey: sessionKey,
            isEncrypted: decryptionSession.isEncrypted
        )

        let recordCompletedFile = { [weak self] in
            guard let self = self else { return }
            progressLock.lock()
            completedFiles += 1
            let percent = self.calcTotalPercent(percent: Int((Double(completedFiles) / Double(totalFiles)) * 100), min: 10, max: 70)
            if percent > lastProgressPercent {
                lastProgressPercent = percent
                self.notifyDownload(id: id, percent: percent, bundle: bundleInfo)
            }
            progressLock.unlock()
        }

        let groupContext = ManifestGroupContext(
            version: version,
            bundleId: id,
            currentBundle: currentBundle,
            currentBundleRealPath: currentBundleRealPath,
            decryptionSession: decryptionSession,
            hasError: hasError,
            retries: retries,
            recordCompletedFile: recordCompletedFile,
            admitDownload: { try admitDownload(builtinCopy: $0) }
        )

        for group in taskGroups {
            let operation = BlockOperation { [weak self] in
                guard let self = self else { return }
                guard !hasError.value else { return } // Skip if error already occurred

                Thread.current.threadDictionary[Self.manifestTaskTrackerKey] = taskTracker
                defer {
                    Thread.current.threadDictionary.removeObject(forKey: Self.manifestTaskTrackerKey)
                }

                var activeFileName = group[0].fileName
                do {
                    try self.executeManifestTaskGroup(
                        group,
                        activeFileName: &activeFileName,
                        context: groupContext
                    )
                } catch {
                    errorLock.lock()
                    failureStage = "process_file"
                    let cause = Self.manifestFailureCause(error)
                    let isSiblingCancel = hasError.value && cause.domain == NSURLErrorDomain && cause.code == NSURLErrorCancelled
                    if !isSiblingCancel {
                        failedFiles += 1
                    }
                    let nsError = error as NSError
                    let underlyingDomain = (nsError.userInfo[NSUnderlyingErrorKey] as? NSError)?.domain
                    // A rejected resume wraps its checksum error: it discarded resumed bytes, which is not a fresh
                    // response failing verification, so it must not set the version integrity block.
                    if nsError.domain != Self.manifestResumeErrorDomain
                        && (nsError.domain == "ChecksumError" || underlyingDomain == "ChecksumError") {
                        hasChecksumError.value = true
                    }
                    if downloadError == nil {
                        downloadError = error
                        firstFile = activeFileName
                    }
                    hasError.value = true
                    errorLock.unlock()
                    taskTracker.cancelAll()
                    self.logger.error("Manifest file download failed: \(activeFileName)")
                    self.logger.debug("Bundle: \(id), File: \(activeFileName), Error: \(error.localizedDescription)")
                }
            }

            operations.append(operation)
        }

        // Execute all operations concurrently and wait for completion
        manifestConcurrency.beginRun(taskTracker.runID)
        manifestDownloadQueue.addOperations(operations, waitUntilFinished: true)
        manifestConcurrency.endRun(taskTracker.runID)

        if hasError.value {
            let resolvedError = downloadError ?? NSError(
                domain: "ManifestDownloadError",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Manifest download failed due to invalid or missing entries"]
            )
            // Update bundle status to ERROR if download failed
            let errorBundle = bundleInfo.setStatus(status: BundleStatus.ERROR.storedValue)
            let decryptFailed = self.takeDecryptFailure(bundleId: id)
            let checksumFailure = hasChecksumError.value
                || (resolvedError as NSError).domain == "ChecksumError"
                || decryptFailed
            countedDownloadsLock.lock()
            var spaceRefused = refusedForSpace
            countedDownloadsLock.unlock()
            if case CustomError.insufficientDiskSpace = resolvedError {
                spaceRefused = true
            }
            if !checksumFailure, spaceRefused {
                // Same outcome as a refusal before the transfer: no record, no partial bundle, no retry charged.
                if let chargedVersion = retryChargeReceipt.chargedVersion {
                    self.refundIncompleteDownloadRetry(version: chargedVersion)
                    self.reserveIncompleteDownloadRetry(version: chargedVersion)
                }
                self.removeManifestPartials(ownedBy: id)
                self.removeDeferredDownloadingRecord(id: id)
                throw CustomError.insufficientDiskSpace
            }
            if checksumFailure {
                self.markIntegrityBlockedVersion(version: version)
            } else {
                self.markInterruptedDownloadBundle(bundleId: id)
            }
            self.saveBundleInfo(id: id, bundle: errorBundle)
            removePartialManifestBundleDirectory(destFolder)
            reportFailure(resolvedError)
            throw resolvedError
        }

        // Update bundle status to PENDING after successful download
        let updatedBundle = bundleInfo.setStatus(status: BundleStatus.PENDING.storedValue)
        self.saveBundleInfo(id: id, bundle: updatedBundle)

        // Send stats for manifest download complete
        self.sendStats(
            action: "download_manifest_complete", versionName: version,
            oldVersionName: "", metadata: ["attempt_id": id]
        )

        self.takeDecryptFailure(bundleId: id)
        self.notifyDownload(id: id, percent: 100, bundle: updatedBundle)
        logger.info("downloadManifest done \(id), \(completedFiles) files")
        return updatedBundle
    }

    private struct ManifestGroupContext {
        let version: String
        let bundleId: String
        let currentBundle: URL?
        let currentBundleRealPath: String?
        let decryptionSession: CryptoCipher.DecryptionSession
        let hasError: AtomicBool
        let retries: ManifestRetries
        let recordCompletedFile: () -> Void
        /// Low-space admission before a builtin copy (file name) or a network download (nil).
        let admitDownload: (String?) throws -> Void
    }

    private struct ManifestGroupSource {
        let index: Int
        let fromCache: Bool
        let fromNetwork: Bool
    }

    private func tryCopyTaskFromCache(_ task: ManifestDownloadTask) -> Bool {
        if let cachePath = task.cacheFilePath,
           self.tryCopyFromCache(from: cachePath, to: task.destFilePath, expectedHash: task.finalFileHash) {
            return true
        }
        if let legacyPath = task.legacyCacheFilePath,
           self.tryCopyFromCache(from: legacyPath, to: task.destFilePath, expectedHash: task.finalFileHash) {
            return true
        }
        return false
    }

    private func tryResolveManifestGroupLocally(
        _ group: [ManifestDownloadTask],
        activeFileName: inout String,
        context: ManifestGroupContext
    ) throws -> ManifestGroupSource? {
        for (index, task) in group.enumerated() where !context.hasError.value {
            if self.tryCopyTaskFromCache(task) {
                self.logger.debug("downloadManifest \(task.fileName) copy from cache \(context.bundleId)")
                return ManifestGroupSource(index: index, fromCache: true, fromNetwork: false)
            }
        }
        for (index, task) in group.enumerated() where !context.hasError.value {
            if self.builtinFileMatches(task.builtinFilePath, expectedHash: task.finalFileHash) {
                activeFileName = task.fileName
                try context.admitDownload(task.fileName)
                try self.copyItemReplacing(from: task.builtinFilePath, to: task.destFilePath)
                self.logger.debug("downloadManifest \(task.fileName) using builtin file \(context.bundleId)")
                return ManifestGroupSource(index: index, fromCache: false, fromNetwork: false)
            }
        }
        for (index, task) in group.enumerated() where !context.hasError.value {
            if self.tryReuseCurrentBundleFile(
                bundleRoot: context.currentBundle,
                fileName: task.fileName,
                to: task.destFilePath,
                expectedHash: task.finalFileHash,
                bundleRealPath: context.currentBundleRealPath,
                cacheFilePath: task.cacheFilePath
            ) {
                self.logger.debug("downloadManifest \(task.fileName) using current bundle file \(context.bundleId)")
                return ManifestGroupSource(index: index, fromCache: false, fromNetwork: false)
            }
        }
        return nil
    }

    /// Materializes a singleflight group: resolves one verified source (cache, builtin, current bundle, or one network download)
    /// and hardlinks/copies any coalesced followers from that verified file.
    private func executeManifestTaskGroup(
        _ group: [ManifestDownloadTask],
        activeFileName: inout String,
        context: ManifestGroupContext
    ) throws {
        let source: ManifestGroupSource
        if let local = try self.tryResolveManifestGroupLocally(group, activeFileName: &activeFileName, context: context) {
            source = local
        } else {
            guard !context.hasError.value else { return }
            let leader = group[0]
            activeFileName = leader.fileName
            try context.admitDownload(nil)
            try self.downloadManifestFile(
                leader,
                version: context.version,
                bundleId: context.bundleId,
                decryptionSession: context.decryptionSession,
                retries: context.retries
            )
            source = ManifestGroupSource(index: 0, fromCache: false, fromNetwork: true)
        }

        context.recordCompletedFile()
        guard group.count > 1 else { return }

        try self.materializeManifestFollowers(
            group,
            source: source,
            activeFileName: &activeFileName,
            context: context
        )
    }

    private func materializeManifestFollowers(
        _ group: [ManifestDownloadTask],
        source: ManifestGroupSource,
        activeFileName: inout String,
        context: ManifestGroupContext
    ) throws {
        let sourceTask = group[source.index]
        let populateFollowerCache = source.fromNetwork || source.fromCache
        var populatedCaches = Set<String>()
        if populateFollowerCache, let sourceCachePath = sourceTask.cacheFilePath?.path {
            populatedCaches.insert(sourceCachePath)
        }

        for (index, follower) in group.enumerated() where index != source.index {
            guard !context.hasError.value else { return }
            activeFileName = follower.fileName
            try self.linkOrCopyImmutableFile(from: sourceTask.destFilePath, to: follower.destFilePath)
            if populateFollowerCache, let followerCache = follower.cacheFilePath, populatedCaches.insert(followerCache.path).inserted {
                self.cacheManifestFileIfNeeded(from: follower.destFilePath, to: followerCache)
            }
            let mode = source.fromCache ? "copy from cache" : "deduplicated"
            self.logger.debug("downloadManifest \(follower.fileName) \(mode) \(context.bundleId)")
            context.recordCompletedFile()
        }
    }

    /// Downloads a single manifest file synchronously
    /// Used by downloadManifest for concurrent file downloads
    private func downloadManifestFile(
        _ task: ManifestDownloadTask, version: String, bundleId: String, decryptionSession: CryptoCipher.DecryptionSession,
        retries: ManifestRetries
    ) throws {
        let resume = ManifestResumeState()
        var attempt = 1
        var usedCleanGetFallback = false
        var lastError: Error?
        while true {
            try retries.requireAdmission(lastError: lastError)
            do {
                try downloadManifestFileOnce(
                    task, version: version, bundleId: bundleId, decryptionSession: decryptionSession, resume: resume, retries: retries
                )
                return
            } catch {
                let failure = Self.manifestFailureCause(error)
                let isResumeRejection = failure.domain == Self.manifestResumeErrorDomain
                let networkDrop = ManifestRetries.isNetworkDrop(failure)
                // A resumed request that lost its connection already dropped its partial: it rides out the drop.
                let useCleanGetFallback = attempt >= ManifestRetries.quickAttempts && isResumeRejection && !networkDrop
                    && !usedCleanGetFallback
                if useCleanGetFallback {
                    usedCleanGetFallback = true
                    resume.data = nil
                }
                guard retries.wait(
                    afterAttempt: attempt,
                    retryable: Self.isRetryableManifestError(error),
                    networkDrop: networkDrop,
                    cleanGetFallback: useCleanGetFallback
                ) else {
                    throw error
                }
                lastError = error
                attempt += 1
            }
        }
    }

    /// Transport errors arrive wrapped in NetworkError.sessionTaskFailed; classify the underlying error.
    static func manifestFailureCause(_ error: Error) -> NSError {
        if case let .sessionTaskFailed(underlying)? = error as? NetworkError {
            return manifestFailureCause(underlying)
        }
        return error as NSError
    }

    static func isRetryableManifestError(_ error: Error) -> Bool {
        let failure = manifestFailureCause(error)
        if failure.domain == manifestResumeErrorDomain {
            return true
        }
        if failure.domain == "StatusCodeError" {
            return failure.code == 408 || (500...599).contains(failure.code)
        }
        return failure.domain == NSURLErrorDomain && [
            NSURLErrorTimedOut, NSURLErrorNetworkConnectionLost, NSURLErrorNotConnectedToInternet,
            NSURLErrorCannotConnectToHost, NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed
        ].contains(failure.code)
    }

    /// A resumed transfer that cannot be trusted: drop the partial and fetch the whole file on the next attempt.
    static let manifestResumeErrorDomain = "ManifestResumeError"

    private func downloadManifestFileOnce(
        _ task: ManifestDownloadTask, version: String, bundleId: String, decryptionSession: CryptoCipher.DecryptionSession,
        resume: ManifestResumeState, retries: ManifestRetries
    ) throws {
        let downloadUrl = task.downloadUrl
        let destFilePath = task.destFilePath
        let cacheFilePath = task.cacheFilePath
        let fileHash = task.finalFileHash
        let fileName = task.fileName
        let destFileName = task.destFileName
        let isBrotli = task.isBrotli
        guard let url = URL(string: downloadUrl) else {
            throw NSError(
                domain: "ManifestDownloadError",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Invalid manifest download URL for file \(fileName): \(downloadUrl)"]
            )
        }

        guard var request = createRequest(url: url, method: "GET") else {
            throw NSError(
                domain: "ManifestDownloadError",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "Invalid manifest request for file \(fileName): \(downloadUrl)"]
            )
        }

        let partialURL = Self.manifestPartialURL(cacheFolder: cacheFolder, downloadId: bundleId, hash: fileHash, fileName: fileName)
        let resumeData = resume.data
        resume.data = nil
        if resumeData != nil {
            // URLSession resumes its own interrupted transfer and returns the whole file.
            try? FileManager.default.removeItem(at: partialURL)
        }
        let existingBytes: Int64
        let hasPartial = FileManager.default.fileExists(atPath: partialURL.path)
        if hasPartial {
            existingBytes = Int64((try FileManager.default.attributesOfItem(atPath: partialURL.path)[.size] as? NSNumber)?.int64Value ?? 0)
        } else {
            existingBytes = 0
        }
        if existingBytes > 0 {
            request.setValue("bytes=\(existingBytes)-", forHTTPHeaderField: "Range")
        }
        // True while the bytes on disk come from more than one response; a bad result then earns a clean GET.
        var resumed = resumeData != nil

        let label = "downloadManifestFile \(fileName)"
        let streamPlan = (resumeData == nil && !hasPartial)
            ? StreamingTransferPlan(directFileURL: partialURL, inlineMaxBytes: Self.manifestInlineMaxBytes, hashWireBytes: true)
            : nil
        guard retries.remainingProbeTime() != 0 else { throw NSError(domain: ManifestRetries.networkOutageErrorDomain, code: 1) }
        Thread.current.threadDictionary[Self.manifestProbeKey] = retries
        streamPlan?.memoryBudget = manifestMemoryBudget
        defer {
            streamPlan?.releaseMemory()
        }
        if let streamPlan {
            Thread.current.threadDictionary[Self.streamingTransferPlanKey] = streamPlan
        }
        let result = resumeData.map { performDownloadRequest(request, label: label, resumeData: $0) }
            ?? performDownloadRequest(request, label: label)
        Thread.current.threadDictionary.removeObject(forKey: Self.manifestProbeKey)
        if streamPlan != nil {
            Thread.current.threadDictionary.removeObject(forKey: Self.streamingTransferPlanKey)
        }
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }
        resume.data = result.resumeData

        // A sibling cancellation must not be counted as another HTTP failure or retried.
        // A connection drop while reading an error body still keeps the HTTP status.
        let statusCode = result.response?.statusCode ?? 200
        if !(200..<300).contains(statusCode), let error = result.error {
            let cause = Self.manifestFailureCause(error)
            if cause.domain == NSURLErrorDomain && cause.code == NSURLErrorCancelled { throw error }
        }
        if (statusCode == 416 || statusCode == 412) && resumeData != nil {
            resume.data = nil
            try? FileManager.default.removeItem(at: partialURL)
            let statusError = NSError(
                domain: "StatusCodeError",
                code: statusCode,
                userInfo: [NSLocalizedDescriptionKey: "Resumed transfer rejected with status \(statusCode) for \(fileName)"]
            )
            throw Self.resumeVerificationError(statusError, fileName: fileName)
        }
        let useExistingPartial = statusCode == 416 && existingBytes > 0 && result.error == nil && !result.timedOut
        if !(200..<300).contains(statusCode) && !useExistingPartial {
            resume.data = nil
            throw NSError(domain: "StatusCodeError", code: statusCode, userInfo: [NSLocalizedDescriptionKey: "Failed to fetch. Status code (\(statusCode)) invalid for file \(fileName) at url \(downloadUrl)"])
        }

        if result.timedOut {
            if streamPlan?.startedWritingFile != true {
                persistPartialDownload(result, id: bundleId, tempPath: partialURL, existingBytes: existingBytes)
            }
            throw NSError(
                domain: NSURLErrorDomain,
                code: NSURLErrorTimedOut,
                userInfo: [NSLocalizedDescriptionKey: "Timed out downloading manifest file \(fileName) at url \(downloadUrl)"]
            )
        }

        if let error = result.error {
            let cause = Self.manifestFailureCause(error)
            let isCancelled = cause.domain == NSURLErrorDomain && cause.code == NSURLErrorCancelled
            if resumeData != nil && !isCancelled && cause.domain != "CapgoUpdater" {
                resume.data = nil
                try? FileManager.default.removeItem(at: partialURL)
                self.logger.warn("Resumed download failed for \(fileName), falling back to clean GET")
                self.logger.debug("Bundle: \(bundleId), File: \(fileName), Error: \(error.localizedDescription)")
                throw Self.resumeVerificationError(error, fileName: fileName)
            }
            if streamPlan?.startedWritingFile != true {
                persistPartialDownload(result, id: bundleId, tempPath: partialURL, existingBytes: existingBytes)
            }
            self.logger.error("Manifest file download network error")
            self.logger.debug("Bundle: \(bundleId), File: \(fileName), Error: \(error.localizedDescription)")
            throw error
        }

        guard retries.succeeded() else { throw NSError(domain: ManifestRetries.networkOutageErrorDomain, code: 1) }

        // In-memory fast path: complete fresh HTTP 200 body <= 512 KiB (no temp file, no clonefile, no re-read).
        if let inlineData = streamPlan?.inlineData, (result.response?.statusCode ?? 200) == 200 {
            let wireSha256 = streamPlan?.streamedSha256 ?? CryptoCipher.sha256Hex(inlineData)
            let needsDecodeSemaphore = decryptionSession.isEncrypted || isBrotli
            if needsDecodeSemaphore { manifestDecodeSemaphore.wait() }
            defer { if needsDecodeSemaphore { manifestDecodeSemaphore.signal() } }
            do {
                let plainData: Data
                let plainSha256: String
                if decryptionSession.isEncrypted {
                    let plainHash = CryptoCipher.RunningChecksum()
                    do {
                        plainData = try decryptionSession.decryptData(
                            inlineData,
                            expectedCiphertextSha256: task.ciphertextHash,
                            precomputedCiphertextSha256: wireSha256,
                            checksum: plainHash
                        )
                        plainSha256 = plainHash.hex()
                    } catch {
                        throw self.handleManifestDecryptError(error, task: task, version: version, bundleId: bundleId)
                    }
                } else {
                    plainData = inlineData
                    plainSha256 = wireSha256
                }
                let finalChecksum: String
                if isBrotli {
                    do {
                        finalChecksum = try decompressBrotliData(plainData, to: destFilePath, fileName: fileName)
                    } catch {
                        self.sendStats(action: "download_manifest_brotli_fail", versionName: "\(version):\(destFileName)")
                        throw error
                    }
                } else {
                    finalChecksum = plainSha256
                    if finalChecksum.lowercased() != fileHash.lowercased() {
                        let mismatch = NSError(
                            domain: "ChecksumError",
                            code: 1,
                            userInfo: [NSLocalizedDescriptionKey: "Computed checksum is not equal to required checksum (\(finalChecksum) != \(fileHash)) for file \(fileName) at url \(downloadUrl)"]
                        )
                        self.sendStats(action: "download_manifest_checksum_fail", versionName: "\(version):\(destFileName)")
                        throw mismatch
                    }
                    try Self.writeDataDirectly(plainData, to: destFilePath)
                }
                if isBrotli && finalChecksum.lowercased() != fileHash.lowercased() {
                    try? FileManager.default.removeItem(at: destFilePath)
                    let mismatch = NSError(
                        domain: "ChecksumError",
                        code: 1,
                        userInfo: [NSLocalizedDescriptionKey: "Computed checksum is not equal to required checksum (\(finalChecksum) != \(fileHash)) for file \(fileName) at url \(downloadUrl)"]
                    )
                    self.sendStats(action: "download_manifest_checksum_fail", versionName: "\(version):\(destFileName)")
                    throw mismatch
                }
                self.cacheManifestFileIfNeeded(from: destFilePath, to: cacheFilePath)
                self.logger.debug("Bundle: \(bundleId), File: \(fileName), Brotli: \(isBrotli), Encrypted: \(decryptionSession.isEncrypted)")
                return
            } catch {
                self.logger.error("Manifest file download failed")
                self.logger.debug("Bundle: \(bundleId), File: \(fileName), Error: \(error.localizedDescription)")
                throw error
            }
        }

        var inputURL = partialURL
        var storeOffset = existingBytes
        if statusCode == 206 && existingBytes > 0 {
            switch Self.contentRangeStart(result.response?.value(forHTTPHeaderField: "Content-Range")) {
            case .some(existingBytes):
                resumed = true
            case .some(0):
                storeOffset = 0
            default:
                try? FileManager.default.removeItem(at: partialURL)
                throw NSError(
                    domain: Self.manifestResumeErrorDomain,
                    code: 1,
                    userInfo: [NSLocalizedDescriptionKey: "Content-Range does not continue the partial for \(fileName)"]
                )
            }
        }
        if useExistingPartial {
            logger.debug("Range not satisfiable, using existing partial \(partialURL.lastPathComponent)")
            resumed = true
        } else if streamPlan?.wroteDirectFile == true {
            inputURL = partialURL
        } else {
            guard let downloadedFileURL = result.fileURL, FileManager.default.fileExists(atPath: downloadedFileURL.path) else {
                throw NSError(
                    domain: "ManifestDownloadError",
                    code: 3,
                    userInfo: [NSLocalizedDescriptionKey: "Manifest file response was empty for \(fileName) at url \(downloadUrl)"]
                )
            }
            // A complete plain GET already has a private URLSession file. Snapshot it
            // directly, keeping the partial path for retries, ranges and transforms.
            if statusCode == 200 && !hasPartial && !resumed && !isBrotli && !decryptionSession.isEncrypted {
                inputURL = downloadedFileURL
            } else {
                try storeDownloadedFile(
                    downloadedFileURL, at: partialURL, existingBytes: storeOffset, response: result.response
                )
            }
        }

        guard inputURL != partialURL || FileManager.default.fileExists(atPath: partialURL.path) else {
            throw NSError(
                domain: "ManifestDownloadError",
                code: 3,
                userInfo: [NSLocalizedDescriptionKey: "Manifest file response was empty for \(fileName) at url \(downloadUrl)"]
            )
        }

        var decryptedInPlace = false
        defer {
            if decryptedInPlace {
                try? FileManager.default.removeItem(at: partialURL)
            }
        }

        do {
            let needsDecodeSemaphore = decryptionSession.isEncrypted || isBrotli
            if needsDecodeSemaphore {
                manifestDecodeSemaphore.wait()
            }
            defer {
                if needsDecodeSemaphore {
                    manifestDecodeSemaphore.signal()
                }
            }

            let streamedWireSha256 = (streamPlan?.wroteDirectFile == true && !resumed) ? streamPlan?.streamedSha256 : nil
            if decryptionSession.isEncrypted && !isBrotli {
                let plainHash = CryptoCipher.RunningChecksum()
                do {
                    // Single-pass decrypt + plaintext SHA-256 directly to destFilePath (no clonefile or ciphertext re-read).
                    try decryptionSession.decryptFile(
                        from: partialURL,
                        to: destFilePath,
                        expectedCiphertextSha256: task.ciphertextHash,
                        checksum: plainHash,
                        precomputedCiphertextSha256: streamedWireSha256
                    )
                    try? FileManager.default.removeItem(at: partialURL)
                } catch {
                    try? FileManager.default.removeItem(at: partialURL)
                    throw self.handleManifestDecryptError(error, task: task, version: version, bundleId: bundleId, resumed: resumed)
                }
                let calculatedChecksum = plainHash.hex()
                if calculatedChecksum.lowercased() != fileHash.lowercased() {
                    try? FileManager.default.removeItem(at: destFilePath)
                    let mismatch = NSError(
                        domain: "ChecksumError",
                        code: 1,
                        userInfo: [
                            NSLocalizedDescriptionKey:
                                "Computed checksum is not equal to required checksum "
                                + "(\(calculatedChecksum) != \(fileHash)) "
                                + "for file \(fileName) at url \(downloadUrl)"
                        ]
                    )
                    if resumed { throw Self.resumeVerificationError(mismatch, fileName: fileName) }
                    self.sendStats(action: "download_manifest_checksum_fail", versionName: "\(version):\(destFileName)")
                    throw mismatch
                }
                self.cacheManifestFileIfNeeded(from: destFilePath, to: cacheFilePath)
                self.logger.debug("Bundle: \(bundleId), File: \(fileName), Brotli: \(isBrotli), Encrypted: \(decryptionSession.isEncrypted)")
                return
            }

            if decryptionSession.isEncrypted {
                do {
                    // Decrypt partialURL directly in place (AES128Key streams to a temp file and replaces atomically).
                    try decryptionSession.decryptFile(
                        filePath: partialURL,
                        expectedCiphertextSha256: task.ciphertextHash,
                        precomputedCiphertextSha256: streamedWireSha256
                    )
                    decryptedInPlace = true
                } catch {
                    try? FileManager.default.removeItem(at: partialURL)
                    throw self.handleManifestDecryptError(error, task: task, version: version, bundleId: bundleId, resumed: resumed)
                }
            }

            let calculatedChecksum: String
            if isBrotli {
                do {
                    calculatedChecksum = try decompressBrotli(from: partialURL, to: destFilePath, fileName: fileName)
                } catch {
                    try? FileManager.default.removeItem(at: partialURL)
                    if resumed { throw Self.resumeVerificationError(error, fileName: fileName) }
                    self.sendStats(action: "download_manifest_brotli_fail", versionName: "\(version):\(destFileName)")
                    throw error
                }
            } else if let streamedWireSha256, inputURL == partialURL {
                if streamedWireSha256.lowercased() == fileHash.lowercased() {
                    if Darwin.rename(partialURL.path, destFilePath.path) != 0 {
                        let handle = try FileHandle(forReadingFrom: inputURL)
                        defer { try? handle.close() }
                        let length = try handle.seekToEnd()
                        try handle.seek(toOffset: 0)
                        calculatedChecksum = try streamCopy(from: handle, count: length, to: destFilePath)
                    } else {
                        calculatedChecksum = streamedWireSha256
                    }
                } else {
                    calculatedChecksum = streamedWireSha256
                }
            } else {
                // Isolate resumable bytes from outstanding writers before verification.
                if clonefile(inputURL.path, destFilePath.path, 0) == 0 {
                    calculatedChecksum = try CryptoCipher.calcChecksumOrThrow(filePath: destFilePath)
                } else {
                    let handle = try FileHandle(forReadingFrom: inputURL)
                    defer { try? handle.close() }
                    let length = try handle.seekToEnd()
                    try handle.seek(toOffset: 0)
                    calculatedChecksum = try streamCopy(from: handle, count: length, to: destFilePath)
                }
            }

            CryptoCipher.logChecksumInfo(label: "Calculated checksum", hexChecksum: calculatedChecksum)
            CryptoCipher.logChecksumInfo(label: "Expected checksum", hexChecksum: fileHash)
            if calculatedChecksum.lowercased() != fileHash.lowercased() {
                try? FileManager.default.removeItem(at: destFilePath)
                if inputURL == partialURL { try? FileManager.default.removeItem(at: partialURL) }
                let mismatch = NSError(domain: "ChecksumError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Computed checksum is not equal to required checksum (\(calculatedChecksum) != \(fileHash)) for file \(fileName) at url \(downloadUrl)"])
                if resumed { throw Self.resumeVerificationError(mismatch, fileName: fileName) }
                self.sendStats(action: "download_manifest_checksum_fail", versionName: "\(version):\(destFileName)")
                throw mismatch
            }

            self.cacheManifestFileIfNeeded(from: destFilePath, to: cacheFilePath)
            if inputURL == partialURL { try? FileManager.default.removeItem(at: partialURL) }

            self.logger.debug("Bundle: \(bundleId), File: \(fileName), Brotli: \(isBrotli), Encrypted: \(decryptionSession.isEncrypted)")
        } catch {
            self.logger.error("Manifest file download failed")
            self.logger.debug("Bundle: \(bundleId), File: \(fileName), Error: \(error.localizedDescription)")
            throw error
        }
    }

    private func handleManifestDecryptError(
        _ error: Error,
        task: ManifestDownloadTask,
        version: String,
        bundleId: String,
        resumed: Bool = false
    ) -> Error {
        if resumed {
            return Self.resumeVerificationError(error, fileName: task.fileName)
        }
        if case CryptoCipher.CiphertextChecksumError.mismatch = error {
            self.sendStats(action: "download_manifest_checksum_fail", versionName: "\(version):\(task.destFileName)")
        } else {
            self.sendStats(action: "decrypt_fail", versionName: version)
        }
        // A fresh file that cannot be decrypted is an integrity failure, not an interruption.
        self.markIntegrityBlockedVersion(version: version)
        self.recordDecryptFailure(bundleId: bundleId)
        return error
    }

    private func cacheManifestFileIfNeeded(from destFilePath: URL, to cacheFilePath: URL?) {
        guard let cacheFilePath else { return }
        do {
            try linkOrCopyImmutableFile(from: destFilePath, to: cacheFilePath)
        } catch {
            logger.debug("Delta cache write failed: \(error.localizedDescription)")
        }
    }

    /// Bad bytes after a resume earn a clean GET; local storage errors are not wrapped and stay permanent.
    private static func resumeVerificationError(_ underlying: Error, fileName: String) -> NSError {
        NSError(
            domain: manifestResumeErrorDomain,
            code: 2,
            userInfo: [NSLocalizedDescriptionKey: "Resumed transfer failed verification for \(fileName)", NSUnderlyingErrorKey: underlying]
        )
    }

    /// Start offset of a `bytes start-end/total` Content-Range header, or nil when absent or malformed.
    static func contentRangeStart(_ header: String?) -> Int64? {
        guard let header, header.hasPrefix("bytes ") else {
            return nil
        }
        let range = header.dropFirst("bytes ".count)
        guard let dash = range.firstIndex(of: "-") else {
            return nil
        }
        return Int64(range[range.startIndex..<dash].trimmingCharacters(in: .whitespaces))
    }

    /// Copy a file to the destination, replacing any existing file.
    private func copyItemReplacing(from source: URL, to destination: URL) throws {
        let fileManager = FileManager.default
        try fileManager.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: nil)
        if fileManager.fileExists(atPath: destination.path) {
            try fileManager.removeItem(at: destination)
        }
        try fileManager.copyItem(at: source, to: destination)
    }

    func copyMatchingBuiltinFilesForTests(files: [(source: URL, dest: URL, hash: String)]) throws {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = CapgoUpdater.manifestMaxConcurrentFiles
        let lock = NSLock()
        var firstError: Error?
        for file in files {
            queue.addOperation { [weak self] in
                guard let self else { return }
                do {
                    guard self.verifyChecksum(file: file.source, expectedHash: file.hash) else {
                        throw NSError(
                            domain: "CapgoInstallPerf",
                            code: 1,
                            userInfo: [NSLocalizedDescriptionKey: "builtin checksum mismatch"]
                        )
                    }
                    try self.copyItemReplacing(from: file.source, to: file.dest)
                } catch {
                    lock.lock()
                    if firstError == nil {
                        firstError = error
                    }
                    lock.unlock()
                }
            }
        }
        queue.waitUntilAllOperationsAreFinished()
        if let firstError {
            throw firstError
        }
    }

    /// Copy via a unique temp name then rename, so a crash cannot leave a
    /// non-empty partial file that `isReusableCacheFile` would trust.
    private func copyItemAtomically(from source: URL, to destination: URL) throws {
        let fileManager = FileManager.default
        try fileManager.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: nil)
        let tempURL = destination.deletingLastPathComponent().appendingPathComponent("\(destination.lastPathComponent).\(UUID().uuidString).tmp")
        defer {
            try? fileManager.removeItem(at: tempURL)
        }
        try fileManager.copyItem(at: source, to: tempURL)
        try replaceItemAtomically(at: destination, withItemAt: tempURL)
    }

    /// Only updater-owned verified bundle/cache files, which are never rewritten in place.
    func linkOrCopyImmutableFile(from source: URL, to destination: URL) throws {
        var statBuf = Darwin.stat()
        let linkSource: String
        if Darwin.lstat(source.path, &statBuf) == 0 && (statBuf.st_mode & S_IFMT) == S_IFREG {
            linkSource = source.path
        } else {
            linkSource = source.resolvingSymlinksInPath().path
        }
        if Darwin.clonefile(linkSource, destination.path, 0) == 0 { return }
        if Darwin.link(linkSource, destination.path) == 0 { return }
        let manager = FileManager.default
        let parent = destination.deletingLastPathComponent()
        try manager.createDirectory(at: parent, withIntermediateDirectories: true)
        if Darwin.clonefile(linkSource, destination.path, 0) == 0 { return }
        if Darwin.link(linkSource, destination.path) == 0 { return }
        let temp = parent.appendingPathComponent("capgo-link-\(UUID().uuidString).tmp")
        guard Darwin.clonefile(linkSource, temp.path, 0) == 0 || Darwin.link(linkSource, temp.path) == 0 else {
            try copyItemAtomically(from: URL(fileURLWithPath: linkSource), to: destination)
            return
        }
        // POSIX rename can succeed without consuming temp when both names refer to the same inode.
        defer { try? manager.removeItem(at: temp) }
        if Darwin.rename(temp.path, destination.path) != 0 {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
    }

    private static func writeDataDirectly(_ data: Data, to destination: URL) throws {
        var fd = Darwin.open(destination.path, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o644)
        if fd < 0 && errno == ENOENT {
            try FileManager.default.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true)
            fd = Darwin.open(destination.path, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o644)
        }
        guard fd >= 0 else {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
        var closed = false
        defer {
            if !closed { Darwin.close(fd) }
        }
        try data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var offset = 0
            while offset < raw.count {
                let written = Darwin.write(fd, base.advanced(by: offset), raw.count - offset)
                if written < 0 && errno == EINTR { continue }
                guard written > 0 else {
                    throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
                }
                offset += written
            }
        }
        closed = true
        if Darwin.close(fd) != 0 {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
    }

    func decompressBrotliData(_ data: Data, to dest: URL, fileName: String) throws -> String {
        let length = data.count
        if length == 0 {
            try Self.writeDataDirectly(Data(), to: dest)
            return CryptoCipher.RunningChecksum().hex()
        }
        if length == 3 && data[data.startIndex] == 0x1B && data[data.startIndex + 1] == 0x00 && data[data.startIndex + 2] == 0x06 {
            try Self.writeDataDirectly(Data(), to: dest)
            return CryptoCipher.RunningChecksum().hex()
        }
        if length > 3 && data[data.endIndex - 1] == 0x03 {
            let b0 = data[data.startIndex]
            let b1 = data[data.startIndex + 1]
            let b2 = data[data.startIndex + 2]
            let isEmptyWrapper = b0 == 0x1B && b1 == 0x00 && b2 == 0x06
            let isQualityZeroWrapper = b0 == 0x0b && b1 == 0x02 && b2 == 0x80
            if isEmptyWrapper || isQualityZeroWrapper {
                let maxDecodedBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
                let payloadLength = UInt64(length - 4)
                guard payloadLength <= maxDecodedBytes else {
                    throw NSError(domain: "BrotliDecompressionError", code: 2, userInfo: [NSLocalizedDescriptionKey: "Brotli output exceeded maximum allowed size for \(fileName)"])
                }
                let slice = data.subdata(in: (data.startIndex + 3)..<(data.endIndex - 1))
                try Self.writeDataDirectly(slice, to: dest)
                return CryptoCipher.sha256Hex(slice)
            }
        }
        let maxDecodedBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
        let chunkSize = max(CryptoCipher.ioBufferBytes(), 65536)
        let streamPointer = UnsafeMutablePointer<compression_stream>.allocate(capacity: 1)
        defer { streamPointer.deallocate() }
        var status = compression_stream_init(streamPointer, COMPRESSION_STREAM_DECODE, COMPRESSION_BROTLI)
        guard status != COMPRESSION_STATUS_ERROR else {
            throw NSError(domain: "BrotliDecompressionError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to initialize Brotli stream for \(fileName)"])
        }
        defer { compression_stream_destroy(streamPointer) }
        var fd = Darwin.open(dest.path, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o644)
        if fd < 0 && errno == ENOENT {
            try FileManager.default.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            fd = Darwin.open(dest.path, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0o644)
        }
        guard fd >= 0 else {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
        var closed = false
        var succeeded = false
        defer {
            if !closed { Darwin.close(fd) }
            if !succeeded { Darwin.unlink(dest.path) }
        }
        let outBase = UnsafeMutablePointer<UInt8>.allocate(capacity: chunkSize)
        defer { outBase.deallocate() }
        let hasher = CryptoCipher.RunningChecksum()
        var totalDecodedBytes: UInt64 = 0
        try data.withUnsafeBytes { raw in
            streamPointer.pointee.src_ptr = raw.bindMemory(to: UInt8.self).baseAddress!
            streamPointer.pointee.src_size = raw.count
            streamPointer.pointee.dst_ptr = outBase
            streamPointer.pointee.dst_size = chunkSize
            let flags = Int32(bitPattern: COMPRESSION_STREAM_FINALIZE.rawValue)
            while true {
                status = compression_stream_process(streamPointer, flags)
                let have = chunkSize - streamPointer.pointee.dst_size
                if have > 0 {
                    let (nextTotal, overflow) = totalDecodedBytes.addingReportingOverflow(UInt64(have))
                    guard !overflow, nextTotal <= maxDecodedBytes else {
                        throw NSError(domain: "BrotliDecompressionError", code: 2, userInfo: [NSLocalizedDescriptionKey: "Brotli output exceeded maximum allowed size for \(fileName)"])
                    }
                    totalDecodedBytes = nextTotal
                    hasher.update(UnsafeRawBufferPointer(start: outBase, count: have))
                    var offset = 0
                    while offset < have {
                        let written = Darwin.write(fd, outBase.advanced(by: offset), have - offset)
                        if written < 0 && errno == EINTR { continue }
                        guard written > 0 else { throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) }
                        offset += written
                    }
                }
                streamPointer.pointee.dst_ptr = outBase
                streamPointer.pointee.dst_size = chunkSize
                if status == COMPRESSION_STATUS_END { break }
                if status == COMPRESSION_STATUS_ERROR || (streamPointer.pointee.src_size == 0 && have == 0) {
                    throw NSError(domain: "BrotliDecompressionError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to decompress Brotli data for file \(fileName)"])
                }
            }
        }
        closed = true
        if Darwin.close(fd) != 0 {
            throw POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO)
        }
        succeeded = true
        return hasher.hex()
    }

    /// One-step replace when dest exists, move when it does not. Avoids the
    /// fileExists/removeItem race that can fail a verified install.
    private func replaceItemAtomically(at destination: URL, withItemAt tempURL: URL) throws {
        let fileManager = FileManager.default
        do {
            _ = try fileManager.replaceItemAt(destination, withItemAt: tempURL)
        } catch {
            if fileManager.fileExists(atPath: destination.path) {
                throw error
            }
            try fileManager.moveItem(at: tempURL, to: destination)
        }
    }

    private func removeFileIfPresent(at url: URL) {
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: url.path) else {
            return
        }
        try? fileManager.removeItem(at: url)
    }

    /// Atomically try to copy a file from cache - returns true if successful, false if file doesn't exist or copy failed
    /// This handles the race condition where OS can delete cache files between exists() check and copy
    private func tryCopyFromCache(from source: URL, to destination: URL, expectedHash: String) -> Bool {
        // First quick check - if file doesn't exist or was truncated, don't bother
        guard isReusableCacheFile(source, expectedHash: expectedHash) else {
            return false
        }

        // Hash is in the cache file name and was verified when written.
        // Re-hashing here would re-read every reused file on low-RAM devices.
        do {
            try linkOrCopyImmutableFile(from: source, to: destination)
            return true
        } catch {
            // File was deleted between check and copy, or other IO error - caller should download instead
            logger.debug("Cache copy failed (likely OS eviction): \(error.localizedDescription)")
            return false
        }
    }

    /// Stream Brotli from disk to disk. Peek only the 3-byte header and last byte
    /// for the empty/wrapper special cases; never load the whole file.
    func decompressBrotli(from source: URL, to dest: URL, fileName: String) throws -> String {
        let fileManager = FileManager.default
        try fileManager.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true, attributes: nil)
        let length = (try fileManager.attributesOfItem(atPath: source.path)[.size] as? NSNumber)?.uint64Value ?? 0
        if length == 0 {
            try Data().write(to: dest, options: .atomic)
            return CryptoCipher.RunningChecksum().hex()
        }

        let handle = try FileHandle(forReadingFrom: source)
        defer {
            try? handle.close()
        }

        let head = try handle.read(upToCount: 3) ?? Data()
        var last: UInt8 = 0
        if length >= 1 {
            try handle.seek(toOffset: length - 1)
            last = try handle.read(upToCount: 1)?.first ?? 0
        }

        if length == 3 && head.count == 3 && head[0] == 0x1B && head[1] == 0x00 && head[2] == 0x06 {
            try Data().write(to: dest, options: .atomic)
            return CryptoCipher.RunningChecksum().hex()
        }

        if length > 3 && head.count == 3 && last == 0x03 {
            let isEmptyWrapper = head[0] == 0x1B && head[1] == 0x00 && head[2] == 0x06
            let isQualityZeroWrapper = head[0] == 0x0b && head[1] == 0x02 && head[2] == 0x80
            if isEmptyWrapper || isQualityZeroWrapper {
                let maxDecodedBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
                let payloadLength = length - 4
                guard payloadLength <= maxDecodedBytes else {
                    logger.error("Brotli decompressed output exceeds size limit")
                    logger.debug("File: \(fileName), Limit: \(maxDecodedBytes)")
                    throw NSError(domain: "BrotliDecompressionError", code: 2, userInfo: [NSLocalizedDescriptionKey: "Brotli output exceeded maximum allowed size for \(fileName)"])
                }
                try handle.seek(toOffset: 3)
                return try streamCopy(from: handle, count: payloadLength, to: dest)
            }
        }

        try handle.seek(toOffset: 0)
        return try streamBrotliDecode(from: handle, to: dest, fileName: fileName)
    }

    func streamCopy(from handle: FileHandle, count: UInt64, to dest: URL) throws -> String {
        let fileManager = FileManager.default
        let tempURL = dest.deletingLastPathComponent().appendingPathComponent("capgo-br-\(UUID().uuidString).tmp")
        fileManager.createFile(atPath: tempURL.path, contents: nil)
        let output = try FileHandle(forWritingTo: tempURL)
        defer {
            try? output.close()
            try? fileManager.removeItem(at: tempURL)
        }

        let hasher = CryptoCipher.RunningChecksum()
        var remaining = count
        let chunkSize = CryptoCipher.ioBufferBytes()
        while remaining > 0 {
            let readCount: Int = try autoreleasepool {
                let toRead = Int(min(UInt64(chunkSize), remaining))
                let chunk = try handle.read(upToCount: toRead) ?? Data()
                if !chunk.isEmpty {
                    hasher.update(chunk)
                    try output.write(contentsOf: chunk)
                }
                return chunk.count
            }
            if readCount == 0 {
                break
            }
            remaining -= UInt64(readCount)
        }
        try output.close()
        try replaceItemAtomically(at: dest, withItemAt: tempURL)
        return hasher.hex()
    }

    private func streamBrotliDecode(from handle: FileHandle, to dest: URL, fileName: String) throws -> String {
        let fileManager = FileManager.default
        let tempURL = dest.deletingLastPathComponent().appendingPathComponent("capgo-br-\(UUID().uuidString).tmp")
        fileManager.createFile(atPath: tempURL.path, contents: nil)
        let output = try FileHandle(forWritingTo: tempURL)
        defer {
            try? output.close()
            try? fileManager.removeItem(at: tempURL)
        }
        let hasher = CryptoCipher.RunningChecksum()

        let chunkSize = max(CryptoCipher.ioBufferBytes(), 65536)

        let streamPointer = UnsafeMutablePointer<compression_stream>.allocate(capacity: 1)
        defer {
            streamPointer.deallocate()
        }
        var status = compression_stream_init(streamPointer, COMPRESSION_STREAM_DECODE, COMPRESSION_BROTLI)
        guard status != COMPRESSION_STATUS_ERROR else {
            logger.error("Failed to initialize Brotli stream")
            logger.debug("File: \(fileName), Status: \(status)")
            throw NSError(domain: "BrotliDecompressionError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to initialize Brotli stream for \(fileName)"])
        }
        defer {
            compression_stream_destroy(streamPointer)
        }

        let maxDecodedBytes = maxBrotliDecompressedBytesOverride ?? Self.maxBrotliDecompressedBytes
        var totalDecodedBytes: UInt64 = 0

        let inBase = UnsafeMutablePointer<UInt8>.allocate(capacity: chunkSize)
        defer { inBase.deallocate() }
        let outBase = UnsafeMutablePointer<UInt8>.allocate(capacity: chunkSize)
        defer { outBase.deallocate() }

        streamPointer.pointee.src_size = 0
        streamPointer.pointee.dst_ptr = outBase
        streamPointer.pointee.dst_size = chunkSize

        var flags: Int32 = 0
        var inputExhausted = false
        while true {
            let finished: Bool = try autoreleasepool {
                if streamPointer.pointee.src_size == 0 && !inputExhausted {
                    let chunk = try handle.read(upToCount: chunkSize) ?? Data()
                    if chunk.isEmpty {
                        inputExhausted = true
                        flags = Int32(bitPattern: COMPRESSION_STREAM_FINALIZE.rawValue)
                    } else {
                        chunk.copyBytes(to: inBase, count: chunk.count)
                        streamPointer.pointee.src_ptr = UnsafePointer(inBase)
                        streamPointer.pointee.src_size = chunk.count
                    }
                }

                status = compression_stream_process(streamPointer, flags)
                let have = chunkSize - streamPointer.pointee.dst_size
                if have > 0 {
                    let (nextTotal, overflow) = totalDecodedBytes.addingReportingOverflow(UInt64(have))
                    guard !overflow, nextTotal <= maxDecodedBytes else {
                        logger.error("Brotli decompressed output exceeds size limit")
                        logger.debug("File: \(fileName), Limit: \(maxDecodedBytes)")
                        throw NSError(domain: "BrotliDecompressionError", code: 2, userInfo: [NSLocalizedDescriptionKey: "Brotli output exceeded maximum allowed size for \(fileName)"])
                    }
                    totalDecodedBytes = nextTotal
                    let decoded = Data(bytes: outBase, count: have)
                    hasher.update(decoded)
                    try output.write(contentsOf: decoded)
                }
                streamPointer.pointee.dst_ptr = outBase
                streamPointer.pointee.dst_size = chunkSize

                if status == COMPRESSION_STATUS_END {
                    return true
                }
                if status == COMPRESSION_STATUS_ERROR {
                    logger.error("Brotli process failed")
                    logger.debug("File: \(fileName), Status: \(status)")
                    throw NSError(domain: "BrotliDecompressionError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to decompress Brotli data for file \(fileName)"])
                }
                if inputExhausted && streamPointer.pointee.src_size == 0 && have == 0 {
                    logger.error("Brotli decompression stalled")
                    logger.debug("File: \(fileName)")
                    throw NSError(domain: "BrotliDecompressionError", code: 1, userInfo: [NSLocalizedDescriptionKey: "Failed to decompress Brotli data for file \(fileName)"])
                }
                return false
            }
            if finished {
                break
            }
        }

        try output.close()
        try replaceItemAtomically(at: dest, withItemAt: tempURL)
        return hasher.hex()
    }

    /// Resolves the checksums a zip bundle must match: required, and RSA-decrypted when a public key is set
    /// (`ciphertext` is then the signed SHA-256 of the encrypted zip, checked before decrypting).
    func resolveExpectedBundleChecksum(_ checksum: String, versionName: String) throws -> CryptoCipher.BundleChecksum {
        if checksum.isEmpty {
            logger.error("No checksum provided")
            self.sendStats(action: "checksum_required", versionName: versionName)
            throw NSError(domain: "ChecksumError", code: 2, userInfo: [NSLocalizedDescriptionKey: "Checksum required"])
        }
        return try CryptoCipher.decryptBundleChecksum(checksum: checksum, publicKey: self.publicKey)
    }

    /// Downloads and extracts a zip bundle without checking its checksum; the caller must verify it.
    /// Encrypted bundles always fail here: decrypting needs the signed ciphertext checksum (`downloadVerified`).
    /// Prefer `downloadVerified`, which rejects a bad archive before extracting it.
    public func download(url: URL, version: String, sessionKey: String, link: String? = nil, comment: String? = nil) throws -> BundleInfo {
        return try self.downloadZip(url: url, version: version, sessionKey: sessionKey, link: link, comment: comment, expectedChecksum: nil)
    }

    /// Downloads a zip bundle and extracts it only when it matches `expectedChecksum`, the checksum from the
    /// update response (required, RSA-decrypted when a public key is set). The SHA-256 of the downloaded and
    /// decrypted archive is compared before anything is extracted: a mismatch deletes the archive, reports
    /// `checksum_fail` and throws `ObjectSavableError.checksum`.
    public func downloadVerified(
        url: URL,
        version: String,
        sessionKey: String,
        expectedChecksum: String,
        link: String? = nil,
        comment: String? = nil
    ) throws -> BundleInfo {
        return try self.downloadVerifiedWithTransferHook(
            url: url,
            version: version,
            sessionKey: sessionKey,
            expectedChecksum: expectedChecksum,
            link: link,
            comment: comment,
            beforeTransfer: nil
        )
    }

    /// `beforeTransfer` runs once every admission check has passed, right before the ZIP is requested;
    /// throwing from it aborts the attempt without starting a transfer.
    /// A distinct name (not an overload) keeps bare references to `downloadVerified` unambiguous.
    public func downloadVerifiedWithTransferHook(
        url: URL,
        version: String,
        sessionKey: String,
        expectedChecksum: String,
        link: String?,
        comment: String?,
        beforeTransfer: (() throws -> Void)?
    ) throws -> BundleInfo {
        return try self.downloadZip(
            url: url,
            version: version,
            sessionKey: sessionKey,
            link: link,
            comment: comment,
            expectedChecksum: expectedChecksum,
            beforeTransfer: beforeTransfer
        )
    }

    /// Downloads, verifies, and extracts a zip bundle while emitting progress from 0% to 100%.
    private func downloadZip(
        url: URL,
        version: String,
        sessionKey: String,
        link: String?,
        comment: String?,
        expectedChecksum: String?,
        beforeTransfer: (() throws -> Void)? = nil
    ) throws -> BundleInfo {
        try self.requireSessionKeyForEncryptedUpdate(sessionKey: sessionKey, versionName: version)
        try self.requireVersionNotBelowBuiltin(version)
        try self.assertAllowedScheme(url)
        if expectedChecksum == nil && !self.publicKey.isEmpty && CryptoCipher.isValidSessionKey(sessionKey) {
            // Decrypting needs the signed ciphertext checksum: fail before any download state or network I/O.
            logger.error("Encrypted bundle download needs its signed checksum, use downloadVerified")
            throw NSError(
                domain: "ChecksumError",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "Checksum required: download encrypted bundles with downloadVerified"]
            )
        }
        let expectedChecksums = try expectedChecksum.map { try self.resolveExpectedBundleChecksum($0, versionName: version) }
        let expectedHash = expectedChecksums?.plain
        try self.runBeforeDownload()
        let id: String = self.randomString(length: 10)
        // Check disk space before creating download temp files (matches Android behavior)
        try checkDiskSpace()
        // Each download uses its own temp files keyed by bundle ID to prevent collisions
        if version != getLocalUpdateVersion(for: id) {
            cleanDownloadData(for: id)
        }
        ensureResumableFilesExist(for: id)
        saveDownloadInfo(version, for: id)

        let retryChargeReceipt = RetryChargeReceipt()
        let previousReceipt = Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey]
        Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] = retryChargeReceipt
        do {
            try beforeTransfer?()
        } catch {
            if let previousReceipt {
                Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] = previousReceipt
            } else {
                Thread.current.threadDictionary.removeObject(forKey: Self.retryChargeReceiptThreadKey)
            }
            cleanDownloadData(for: id)
            throw error
        }
        if let previousReceipt {
            Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] = previousReceipt
        } else {
            Thread.current.threadDictionary.removeObject(forKey: Self.retryChargeReceiptThreadKey)
        }

        var checksum = ""
        var lastSentProgress = 0
        let tempPath = tempDataPath(for: id)
        let bundleInfo = BundleInfo(id: id, version: version, status: BundleStatus.DOWNLOADING, downloaded: Date(), checksum: checksum, link: link, comment: comment)
        self.saveBundleInfo(id: id, bundle: bundleInfo)

        // Send stats for zip download start
        self.sendStats(
            action: "download_zip_start", versionName: version,
            oldVersionName: "", metadata: ["attempt_id": id]
        )

        // Opening connection for streaming the bytes
        self.notifyDownload(id: id, percent: 0, ignoreMultipleOfTen: true)

        guard let request = createRequest(url: url, method: "GET") else {
            self.markInterruptedDownloadBundle(bundleId: id)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            cleanDownloadData(for: id)
            throw NSError(
                domain: "DownloadError",
                code: 2,
                userInfo: [NSLocalizedDescriptionKey: "Invalid download request for \(url.absoluteString)"]
            )
        }

        let progressLock = NSLock()
        // The checksum of the bytes as served: only a file it can verify may be resumed.
        let wireSha256 = self.publicKey.isEmpty ? expectedHash : expectedChecksums?.ciphertext
        let transfer = fetchZip(request, version: version, wireSha256: wireSha256, privatePath: tempPath) { [weak self] totalReceived, totalExpected in
            guard let self, totalExpected > 0 else { return }
            let rawPercent = Int((Double(totalReceived) / Double(totalExpected)) * 100)
            let scaledPercent = self.calcTotalPercent(percent: min(100, max(0, rawPercent)), min: 10, max: 70)
            progressLock.lock()
            if scaledPercent > lastSentProgress && scaledPercent < 70 {
                lastSentProgress = scaledPercent
                self.notifyDownload(id: id, percent: scaledPercent, bundle: bundleInfo)
            }
            progressLock.unlock()
        }

        if let mainError = transfer.error {
            logger.error("Failed to download bundle")
            logger.debug("Error: \(String(describing: mainError))")
            self.markInterruptedDownloadBundle(bundleId: id)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            cleanDownloadData(for: id)
            throw mainError
        }
        progressLock.lock()
        if lastSentProgress < 70 {
            lastSentProgress = 70
            self.notifyDownload(id: id, percent: 70, ignoreMultipleOfTen: true)
        }
        progressLock.unlock()
        self.logger.info("Download complete")

        let streamedZipSha256 = transfer.sha256
        let finalPath = tempPath.deletingLastPathComponent().appendingPathComponent("\(id)")
        let session = CryptoCipher.DecryptionSession(publicKey: self.publicKey, sessionKey: sessionKey)
        let plaintext = session.isEncrypted ? CryptoCipher.RunningChecksum() : nil
        do {
            // Authenticate ciphertext first (using streamed digest when available), then hash unpadded plaintext.
            try session.decryptFile(
                filePath: tempPath,
                expectedCiphertextSha256: expectedChecksums?.ciphertext,
                checksum: plaintext,
                precomputedCiphertextSha256: streamedZipSha256
            )
        } catch {
            let ciphertextMismatch: Bool
            if case CryptoCipher.CiphertextChecksumError.mismatch = error {
                ciphertextMismatch = true
                self.sendStats(action: "checksum_fail", versionName: version)
            } else {
                ciphertextMismatch = false
            }
            logger.error("Failed to decrypt file")
            logger.debug("Error: \(error)")
            self.markIntegrityBlockedVersion(version: version)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            cleanDownloadData(for: id)
            // Callers see the same checksum error whether the encrypted or the decrypted bytes mismatch.
            if ciphertextMismatch {
                // Drop the ERROR record like the plaintext mismatch does, so the next update check downloads it again.
                _ = self.delete(id: id)
                throw ObjectSavableError.checksum
            }
            throw error
        }
        do {
            try FileManager.default.moveItem(at: tempPath, to: finalPath)
        } catch {
            logger.error("Failed to move downloaded file")
            logger.debug("Error: \(error)")
            self.markInterruptedDownloadBundle(bundleId: id)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            cleanDownloadData(for: id)
            throw error
        }

        checksum = plaintext?.hex() ?? streamedZipSha256 ?? CryptoCipher.calcChecksum(filePath: finalPath)
        CryptoCipher.logChecksumInfo(label: "Calculated bundle checksum", hexChecksum: checksum)
        if let expectedHash, checksum.isEmpty || checksum.lowercased() != expectedHash.lowercased() {
            // Never extract an archive that failed verification.
            logger.error("Checksum mismatch, bundle rejected before extraction")
            CryptoCipher.logChecksumInfo(label: "Expected checksum", hexChecksum: expectedHash)
            self.sendStats(action: "checksum_fail", versionName: version)
            self.markIntegrityBlockedVersion(version: version)
            try? FileManager.default.removeItem(at: finalPath)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            cleanDownloadData(for: id)
            // Drop it like the previous post-extraction check did, so the next update check downloads it again.
            _ = self.delete(id: id)
            throw ObjectSavableError.checksum
        }

        do {
            logger.info("Downloading: 80% (unzipping)")
            try self.saveDownloaded(sourceZip: finalPath, id: id, base: self.libraryDir.appendingPathComponent(self.bundleDirectory), notify: true)
            let extractedHashes = self.takeExtractedHashes(for: id)
            self.populateDeltaCacheAsync(for: id, precomputedHashes: extractedHashes)

        } catch CustomError.insufficientDiskSpace {
            _ = self.takeExtractedHashes(for: id)
            logger.warn("Insufficient disk space to extract bundle; deferring update without charging automatic retry cap")
            if let chargedVersion = retryChargeReceipt.chargedVersion {
                self.refundIncompleteDownloadRetry(version: chargedVersion)
            }
            try? FileManager.default.removeItem(at: finalPath)
            cleanDownloadData(for: id)
            // Remove the DOWNLOADING record silently (no delete telemetry) so the version stays eligible once space is freed.
            self.removeDeferredDownloadingRecord(id: id)
            throw CustomError.insufficientDiskSpace
        } catch {
            _ = self.takeExtractedHashes(for: id)
            logger.error("Failed to unzip file")
            logger.debug("Error: \(error)")
            self.markInterruptedDownloadBundle(bundleId: id)
            self.saveBundleInfo(id: id, bundle: BundleInfo(id: id, version: version, status: BundleStatus.ERROR, downloaded: Date(), checksum: checksum, link: link, comment: comment))
            // Best-effort cleanup of the decrypted zip file when unzip fails
            do {
                if FileManager.default.fileExists(atPath: finalPath.path) {
                    try FileManager.default.removeItem(at: finalPath)
                }
            } catch {
                logger.error("Could not delete failed zip")
                logger.debug("Path: \(finalPath.path), Error: \(error)")
            }
            cleanDownloadData(for: id)
            throw error
        }

        self.notifyDownload(id: id, percent: 90)
        logger.info("Downloading: 90% (wrapping up)")
        let info = BundleInfo(id: id, version: version, status: BundleStatus.PENDING, downloaded: Date(), checksum: checksum, link: link, comment: comment)
        self.saveBundleInfo(id: id, bundle: info)
        self.cleanDownloadData(for: id)

        // Send stats for zip download complete
        self.sendStats(
            action: "download_zip_complete", versionName: version,
            oldVersionName: "", metadata: ["attempt_id": id]
        )

        self.notifyDownload(id: id, percent: 100, bundle: info)
        logger.info("Downloading: 100% (complete)")
        return info
    }

    private struct ZipTransfer {
        var error: NSError?
        /// SHA-256 of the whole file, when it is known. Never a digest of only the resumed part.
        var sha256: String?
        /// The file holds bytes of more than one response.
        var resumed = false
        /// The server refused to continue the bytes on disk: only a clean download can succeed.
        var resumeRejected = false
        /// The bytes on disk are worth continuing in a later attempt.
        var keepsPartial = false
    }

    /// Downloads a zip to `privatePath`, continuing what an earlier attempt at the same bytes left on disk.
    /// A resumed file is hashed in full here. If it is wrong, it is discarded and downloaded once from zero, so
    /// the caller only ever judges a file that is verified or came from a single response.
    private func fetchZip(
        _ request: URLRequest,
        version: String,
        wireSha256: String?,
        privatePath: URL,
        onProgress: @escaping (Int64, Int64) -> Void
    ) -> ZipTransfer {
        guard let wireSha256, !wireSha256.isEmpty, let url = request.url,
              let partial = claimZipPartial(url: url, version: version, wireSha256: wireSha256) else {
            return transferZip(request, version: version, to: privatePath, plan: makeZipPlan(privatePath), onProgress: onProgress)
        }
        defer { releaseZipPartial(partial) }
        let startUptime = ProcessInfo.processInfo.systemUptime
        let plan = makeZipPlan(partial)
        plan.isZipPartial = true

        var transfer = transferZip(request, version: version, to: partial, plan: plan, onProgress: onProgress)
        if transfer.error == nil && transfer.resumed {
            transfer.sha256 = CryptoCipher.calcChecksum(filePath: partial)
            transfer.resumeRejected = transfer.sha256?.lowercased() != wireSha256.lowercased()
        }
        if transfer.resumeRejected {
            logger.warn("Could not resume the bundle download, restarting it from zero")
            removeFileIfPresent(at: partial)
            let cleanPlan = makeZipPlan(partial)
            cleanPlan.isZipPartial = true
            // Both requests share one attempt's time limit. If it runs out, the next attempt continues the clean bytes.
            cleanPlan.overallTimeout = max(0, streamOverallTimeout - (ProcessInfo.processInfo.systemUptime - startUptime))
            transfer = transferZip(request, version: version, to: partial, plan: cleanPlan, onProgress: onProgress)
        }

        if transfer.error == nil {
            // From here the file is decrypted in place: it must no longer look like a resumable download.
            if Darwin.rename(partial.path, privatePath.path) != 0 {
                transfer.error = POSIXError(POSIXErrorCode(rawValue: errno) ?? .EIO) as NSError
                removeFileIfPresent(at: partial)
            }
        } else if !transfer.keepsPartial || fileSize(at: partial) == 0 {
            removeFileIfPresent(at: partial)
        }
        return transfer
    }

    private func makeZipPlan(_ path: URL) -> StreamingTransferPlan {
        StreamingTransferPlan(directFileURL: path, inlineMaxBytes: 0, hashWireBytes: true)
    }

    /// Runs one request, appending to the bytes already in `path` when the server allows it.
    private func transferZip(
        _ baseRequest: URLRequest,
        version: String,
        to path: URL,
        plan: StreamingTransferPlan,
        onProgress: @escaping (Int64, Int64) -> Void
    ) -> ZipTransfer {
        var request = baseRequest
        let existingBytes = fileSize(at: path)
        if existingBytes > 0 {
            logger.info("Resuming bundle download at byte \(existingBytes)")
            request.setValue("bytes=\(existingBytes)-", forHTTPHeaderField: "Range")
            // Offsets are only meaningful in the unencoded file.
            request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
            if let entityTag = Self.loadEntityTag(at: path) {
                request.setValue(entityTag, forHTTPHeaderField: "If-Range")
            }
        }

        Thread.current.threadDictionary[Self.streamingTransferPlanKey] = plan
        let result = performDownloadRequest(request, label: "download \(version)", onProgress: onProgress)
        Thread.current.threadDictionary.removeObject(forKey: Self.streamingTransferPlanKey)
        // Error responses (e.g. an HTTP 404 body) are also saved to a temp file; never leave them behind.
        defer {
            if let fileURL = result.fileURL {
                try? FileManager.default.removeItem(at: fileURL)
            }
        }

        var transfer = ZipTransfer(resumed: plan.resumedFile, resumeRejected: plan.resumeRejected)
        if result.timedOut {
            transfer.keepsPartial = true
            transfer.error = NSError(
                domain: NSURLErrorDomain,
                code: NSURLErrorTimedOut,
                userInfo: [NSLocalizedDescriptionKey: "Timed out downloading bundle from \(baseRequest.url?.absoluteString ?? "")"]
            )
        } else if let error = result.error {
            logger.error("Download failed")
            // A local write error (such as a full disk) is not worth keeping the file for.
            transfer.keepsPartial = !(error is POSIXError)
            transfer.error = error as NSError
        } else if let statusCode = result.response?.statusCode, statusCode < 200 || statusCode >= 300 {
            if statusCode == 416 && existingBytes > 0 {
                let total = Self.parseContentRange(result.response?.value(forHTTPHeaderField: "Content-Range"))?.total
                if total == existingBytes {
                    // Every byte had already arrived before the last attempt ended; the caller's checksum decides.
                    transfer.resumed = true
                    return transfer
                }
                transfer.resumeRejected = true
            }
            logger.error("Download failed")
            transfer.keepsPartial = Self.isTemporaryHTTPFailure(statusCode)
            transfer.error = NSError(
                domain: "DownloadError",
                code: statusCode,
                userInfo: [NSLocalizedDescriptionKey: "Download request failed with status code \(statusCode)"]
            )
        } else if plan.wroteDirectFile {
            transfer.sha256 = plan.streamedSha256
        } else if let downloadedFileURL = result.fileURL {
            do {
                try storeDownloadedFile(downloadedFileURL, at: path, existingBytes: existingBytes, response: result.response)
            } catch {
                transfer.error = error as NSError
            }
        } else {
            transfer.error = NSError(
                domain: "DownloadError",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Downloaded file is missing at \(path.path)"]
            )
        }
        return transfer
    }

    /// The server is overloaded or broken, which says nothing about the file.
    static func isTemporaryHTTPFailure(_ statusCode: Int) -> Bool {
        statusCode >= 500 || statusCode == 408 || statusCode == 429
    }

    // MARK: - Resumable zip partials

    private static let zipPartialPrefix = "partial_zip_"
    /// Only the newest idle partial is kept. Two days let an app that is opened once a day continue its download.
    static let maxZipPartials = 1
    static let zipPartialMaxAge: TimeInterval = 2 * 24 * 60 * 60
    private static let zipPartialsLock = NSLock()
    /// Names of the partials a running download writes to. Static: every updater instance shares the folder.
    private static var activeZipPartials = Set<String>()

    static func isZipPartialFileName(_ fileName: String) -> Bool {
        fileName.hasPrefix(zipPartialPrefix) && fileName.hasSuffix(".tmp")
    }

    /// Same version, location and checksum mean the same bytes. The query is left out because signed URLs change it
    /// on every check, and the checksum already pins the content.
    static func zipPartialFileName(url: URL, version: String, wireSha256: String) -> String {
        var components = URLComponents(url: url, resolvingAgainstBaseURL: true)
        components?.query = nil
        components?.fragment = nil
        let key = [version, components?.string ?? url.absoluteString, wireSha256.lowercased()].joined(separator: "\n")
        return zipPartialPrefix + CryptoCipher.sha256Hex(Data(key.utf8)) + ".tmp"
    }

    /// Makes the caller the only writer of a partial, or returns nil while another download owns it.
    private func claimZipPartial(url: URL, version: String, wireSha256: String) -> URL? {
        let name = Self.zipPartialFileName(url: url, version: version, wireSha256: wireSha256)
        let partial = cacheFolder.appendingPathComponent(name)
        Self.zipPartialsLock.lock()
        defer { Self.zipPartialsLock.unlock() }
        guard Self.activeZipPartials.insert(name).inserted else {
            return nil
        }
        // Pruning skips active partials, so the claimed one is checked here.
        if modificationDate(of: partial) < Date().addingTimeInterval(-Self.zipPartialMaxAge) {
            removeFileIfPresent(at: partial)
        }
        pruneIdleZipPartialsLocked(keeping: Self.maxZipPartials - 1)
        return partial
    }

    private func releaseZipPartial(_ partial: URL) {
        Self.zipPartialsLock.lock()
        defer { Self.zipPartialsLock.unlock() }
        Self.activeZipPartials.remove(partial.lastPathComponent)
        // Downloads that ran at the same time may each leave one behind.
        if fileSize(at: partial) > 0 {
            pruneIdleZipPartialsLocked(keeping: Self.maxZipPartials)
        }
    }

    private func modificationDate(of file: URL) -> Date {
        (try? file.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .distantPast
    }

    /// Deletes expired partials, then the oldest ones until `limit` are left. Partials being written are skipped.
    /// Returns how many were deleted.
    @discardableResult
    func pruneZipPartials(keeping limit: Int) -> Int {
        Self.zipPartialsLock.lock()
        defer { Self.zipPartialsLock.unlock() }
        return pruneIdleZipPartialsLocked(keeping: limit)
    }

    /// The caller holds `zipPartialsLock`.
    @discardableResult
    private func pruneIdleZipPartialsLocked(keeping limit: Int) -> Int {
        // The delta cache shares this folder and can hold thousands of files: only read the dates of partials.
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: cacheFolder.path) else {
            return 0
        }
        let cutoff = Date().addingTimeInterval(-Self.zipPartialMaxAge)
        let idle = names
            .filter { Self.isZipPartialFileName($0) && !Self.activeZipPartials.contains($0) }
            .map { name in
                let url = cacheFolder.appendingPathComponent(name)
                return (url: url, modified: modificationDate(of: url))
            }
            .sorted { $0.modified > $1.modified }
        let removable = idle.enumerated().filter { $0.offset >= limit || $0.element.modified < cutoff }
        removable.forEach { removeFileIfPresent(at: $0.element.url) }
        return removable.count
    }

    struct ContentRange: Equatable {
        var start: Int64?
        var end: Int64?
        var total: Int64?
    }

    /// Parses `bytes start-end/total`, `bytes start-end/*` and `bytes */total`. An unknown (`*`) part is nil.
    /// Anything else is malformed and returns nil.
    static func parseContentRange(_ header: String?) -> ContentRange? {
        guard let header, header.lowercased().hasPrefix("bytes ") else {
            return nil
        }
        let parts = header.dropFirst("bytes ".count).split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 2 else {
            return nil
        }
        let total = parseDecimal(parts[1])
        guard total.map({ $0 > 0 }) ?? (parts[1] == "*") else {
            return nil
        }
        if parts[0] == "*" {
            return total.map { ContentRange(total: $0) }
        }
        let bounds = parts[0].split(separator: "-", omittingEmptySubsequences: false).map(parseDecimal)
        guard bounds.count == 2, let start = bounds[0], let end = bounds[1], start <= end, end < total ?? .max else {
            return nil
        }
        return ContentRange(start: start, end: end, total: total)
    }

    /// ASCII digits only: `Int64` alone also accepts a sign.
    private static func parseDecimal(_ text: Substring) -> Int64? {
        text.utf8.allSatisfy { (0x30...0x39).contains($0) } ? Int64(text) : nil
    }

    /// True when a `206` holds exactly the bytes missing after `existingBytes`.
    static func isContinuation(_ response: HTTPURLResponse?, of existingBytes: Int64) -> Bool {
        if let encoding = response?.value(forHTTPHeaderField: "Content-Encoding"), encoding.lowercased() != "identity" {
            return false
        }
        guard let range = parseContentRange(response?.value(forHTTPHeaderField: "Content-Range")),
              range.start == existingBytes, let end = range.end else {
            return false
        }
        // Parsed bounds satisfy 0 <= start <= end < Int64.max, so neither sum can overflow.
        if let length = response?.value(forHTTPHeaderField: "Content-Length"),
           parseDecimal(Substring(length)) != end - existingBytes + 1 {
            return false
        }
        return range.total.map { $0 == end + 1 } ?? true
    }

    private static let entityTagAttribute = "app.capgo.etag"

    /// The tag is an extended attribute of the partial, so it can never outlive or be paired with another file.
    static func storeEntityTag(_ entityTag: String?, at file: URL) {
        guard let entityTag, isStrongEntityTag(entityTag) else {
            removexattr(file.path, entityTagAttribute, XATTR_NOFOLLOW)
            return
        }
        let bytes = Array(entityTag.utf8)
        if setxattr(file.path, entityTagAttribute, bytes, bytes.count, 0, XATTR_NOFOLLOW) != 0 {
            removexattr(file.path, entityTagAttribute, XATTR_NOFOLLOW)
        }
    }

    static func loadEntityTag(at file: URL) -> String? {
        var bytes = [UInt8](repeating: 0, count: 1024)
        let count = getxattr(file.path, entityTagAttribute, &bytes, bytes.count, 0, XATTR_NOFOLLOW)
        guard count > 0, let entityTag = String(bytes: bytes.prefix(count), encoding: .utf8), isStrongEntityTag(entityTag) else {
            return nil
        }
        return entityTag
    }

    /// `If-Range` only accepts one strong tag: a quoted string of visible ASCII without quotes inside.
    private static func isStrongEntityTag(_ entityTag: String) -> Bool {
        let bytes = Array(entityTag.utf8)
        let quote = UInt8(ascii: "\"")
        return (2...1024).contains(bytes.count) && bytes.first == quote && bytes.last == quote
            && bytes.dropFirst().dropLast().allSatisfy { $0 != quote && (0x21...0x7E).contains($0) }
    }

    private func ensureResumableFilesExist(for id: String) {
        let fileManager = FileManager.default
        do {
            try fileManager.createDirectory(at: cacheFolder, withIntermediateDirectories: true, attributes: nil)
            var excludedDir = cacheFolder
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try? excludedDir.setResourceValues(values)
        } catch {
            logger.error("Cannot create download temp directory")
            logger.debug("Path: \(cacheFolder.path), Error: \(error.localizedDescription)")
        }
        let tempPath = tempDataPath(for: id)
        let infoPath = updateInfoPath(for: id)
        if !fileManager.fileExists(atPath: tempPath.path) {
            if !fileManager.createFile(atPath: tempPath.path, contents: Data()) {
                logger.error("Cannot ensure temp data file exists")
                logger.debug("Path: \(tempPath.path)")
            }
        }

        if !fileManager.fileExists(atPath: infoPath.path) {
            if !fileManager.createFile(atPath: infoPath.path, contents: Data()) {
                logger.error("Cannot ensure update info file exists")
                logger.debug("Path: \(infoPath.path)")
            }
        }
    }

    private func cleanDownloadData(for id: String) {
        let fileManager = FileManager.default
        let tempPath = tempDataPath(for: id)
        let infoPath = updateInfoPath(for: id)
        // Deleting package_<id>.tmp
        if fileManager.fileExists(atPath: tempPath.path) {
            do {
                try fileManager.removeItem(at: tempPath)
            } catch {
                logger.error("Could not delete temp data file")
                logger.debug("Path: \(tempPath), Error: \(error)")
            }
        }
        // Deleting update_<id>.dat
        if fileManager.fileExists(atPath: infoPath.path) {
            do {
                try fileManager.removeItem(at: infoPath)
            } catch {
                logger.error("Could not delete update info file")
                logger.debug("Path: \(infoPath), Error: \(error)")
            }
        }
        // Best-effort cleanup of legacy Documents staging files from pre-upgrade interrupted downloads
        for legacyURL in legacyDownloadTempPaths(for: id) {
            var isDirectory: ObjCBool = false
            if fileManager.fileExists(atPath: legacyURL.path, isDirectory: &isDirectory), !isDirectory.boolValue {
                try? fileManager.removeItem(at: legacyURL)
            }
        }
    }

    private func savePartialData(startingAt byteOffset: UInt64, for id: String) {
        let fileManager = FileManager.default
        let tempPath = tempDataPath(for: id)
        do {
            // Check if package_<id>.tmp exist
            if !fileManager.fileExists(atPath: tempPath.path) {
                try self.tempData.write(to: tempPath, options: .atomicWrite)
            } else {
                // If yes, it start writing on it
                let fileHandle = try FileHandle(forWritingTo: tempPath)
                defer {
                    try? fileHandle.close()
                }
                try fileHandle.seek(toOffset: byteOffset) // Moving at the specified position to start writing
                try fileHandle.write(contentsOf: self.tempData)
            }
        } catch {
            logger.error("Failed to write partial data")
            logger.debug("Byte offset: \(byteOffset), Error: \(error)")
        }
        self.tempData.removeAll() // Clearing tempData to avoid writing the same data multiple times
    }

    private func saveDownloadInfo(_ version: String, for id: String) {
        let infoPath = updateInfoPath(for: id)
        do {
            try "\(version)".write(to: infoPath, atomically: true, encoding: .utf8)
        } catch {
            logger.error("Failed to save download progress")
            logger.debug("Error: \(error)")
        }
    }

    private func getLocalUpdateVersion(for id: String) -> String { // Return the version that was tried to be downloaded on last download attempt
        let infoPath = updateInfoPath(for: id)
        if !FileManager.default.fileExists(atPath: infoPath.path) {
            return "nil"
        }
        guard let versionString = try? String(contentsOf: infoPath),
              let version = Optional(versionString) else {
            return "nil"
        }
        return version
    }

    private func fileSize(at url: URL) -> Int64 {
        let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
        return (attributes?[.size] as? NSNumber)?.int64Value ?? 0
    }

    public func list(raw: Bool = false) -> [BundleInfo] {
        if !raw {
            // UserDefaults.standard.dictionaryRepresentation().values
            let dest: URL = libraryDir.appendingPathComponent(bundleDirectory)
            do {
                let files: [String] = try FileManager.default.contentsOfDirectory(atPath: dest.path)
                var res: [BundleInfo] = []
                logger.info("list File : \(dest.path)")
                if dest.exist {
                    for id: String in files {
                        res.append(self.getBundleInfo(id: id))
                    }
                }
                return res
            } catch {
                logger.info("No version available \(dest.path)")
                return []
            }
        } else {
            guard let regex = try? NSRegularExpression(pattern: "^[0-9A-Za-z]{10}_info$") else {
                logger.error("Invalid regex ?????")
                return []
            }
            return UserDefaults.standard.dictionaryRepresentation().keys.filter {
                let range = NSRange($0.startIndex..., in: $0)
                let matches = regex.matches(in: $0, range: range)
                return !matches.isEmpty
            }.map {
                $0.components(separatedBy: "_")[0]
            }.map {
                self.getBundleInfo(id: $0)
            }
        }

    }

    public func delete(id: String, removeInfo: Bool) -> Bool {
        self.deleteLock.lock()
        defer { self.deleteLock.unlock() }
        _ = self.takeExtractedHashes(for: id)

        let destPersist: URL
        do {
            destPersist = try self.getBundleDirectory(id: id)
        } catch {
            logger.error("Cannot delete bundle with invalid id")
            logger.debug("Bundle ID: \(id), Error: \(error.localizedDescription)")
            return false
        }

        let deleted: BundleInfo = self.getBundleInfo(id: id)
        if deleted.isBuiltin() || self.getCurrentBundleId() == id {
            logger.info("Cannot delete current or builtin bundle")
            logger.debug("Bundle ID: \(id)")
            return false
        }

        #if CAPGO_UPDATER_PREVIEW
        if let previewFallback = self.getPreviewFallbackBundle(),
           !previewFallback.isDeleted(),
           !previewFallback.isErrorStatus(),
           !previewFallback.isDeleting(),
           previewFallback.getId() == id {
            logger.info("Cannot delete the preview fallback bundle")
            logger.debug("Bundle ID: \(id)")
            return false
        }
        #endif

        // Check if this is the next bundle and prevent deletion if it is
        if let next = self.getNextBundle(),
           !next.isDeleted() &&
            !next.isErrorStatus() &&
            !next.isDeleting() &&
            next.getId() == id {
            logger.info("Cannot delete the next bundle")
            logger.debug("Bundle ID: \(id)")
            return false
        }

        let hadRegistry = self.hasStoredBundleInfo(id: id)
        let hadFolder = FileManager.default.fileExists(atPath: destPersist.path)
        if !hadRegistry && !hadFolder {
            logger.error("Cannot delete unknown bundle")
            logger.debug("Bundle ID: \(id)")
            self.pendingDeletes.remove(id)
            return false
        }

        // Persist DELETING before touching disk so kill/OOM can resume on next launch.
        if !deleted.isDeleting() {
            if !self.saveBundleInfo(id: id, bundle: deleted.setStatus(status: BundleStatus.DELETING.storedValue)) {
                logger.error("Failed to persist DELETING marker, aborting disk delete")
                logger.debug("Bundle ID: \(id)")
                return false
            }
            UserDefaults.standard.synchronize()
        }

        if FileManager.default.fileExists(atPath: destPersist.path) {
            do {
                try self.removeDirectoryAsync(destPersist, trashParent: self.bundleTrashParentDirectory())
            } catch {
                logger.error("Bundle folder not removed, will retry later")
                logger.debug("Path: \(destPersist.path), Error: \(error.localizedDescription)")
                return false
            }
        }

        // Only drop registry after the folder is confirmed gone.
        if FileManager.default.fileExists(atPath: destPersist.path) {
            logger.error("Bundle folder still present after delete, will retry later")
            logger.debug("Bundle ID: \(id)")
            return false
        }

        let finalized: Bool
        if removeInfo {
            finalized = self.saveBundleInfo(id: id, bundle: nil)
        } else {
            finalized = self.saveBundleInfo(id: id, bundle: deleted.setStatus(status: BundleStatus.DELETED.storedValue))
        }
        guard finalized else {
            logger.error("Failed to finalize delete registry update, will retry later")
            logger.debug("Bundle ID: \(id)")
            return false
        }
        UserDefaults.standard.synchronize()
        self.pendingDeletes.remove(id)
        logger.info("Bundle deleted and confirmed gone")
        logger.debug("Version: \(deleted.getVersionName())")
        self.sendStats(action: "delete", versionName: deleted.getVersionName())
        return true
    }

    private func removeDeferredDownloadingRecord(id: String) {
        self.deleteLock.lock()
        defer { self.deleteLock.unlock() }
        if let destPersist = try? self.getBundleDirectory(id: id),
           FileManager.default.fileExists(atPath: destPersist.path) {
            try? self.removeDirectoryAsync(destPersist, trashParent: self.bundleTrashParentDirectory())
        }
        _ = self.saveBundleInfo(id: id, bundle: nil)
        UserDefaults.standard.synchronize()
        self.pendingDeletes.remove(id)
        self.clearInterruptedDownloadBundle(bundleId: id)
    }

    static func canonicalTrashPath(parent: URL, name: String) -> String {
        return parent.resolvingSymlinksInPath().standardizedFileURL.appendingPathComponent(name).path
    }

    static func canonicalTrashPath(for url: URL) -> String {
        return canonicalTrashPath(parent: url.deletingLastPathComponent(), name: url.lastPathComponent)
    }

    /// Marker proving the updater created `trashDirectoryName`; an app directory with the same name is never adopted.
    internal static let trashOwnerMarkerName = ".capgo_trash_owner"

    /// Returns the updater-owned trash root in `parent`, creating it (with its owner marker) when allowed.
    /// A new root is built with its marker under a private staging name and published with an exclusive rename,
    /// so a crash never leaves an unmarked root; stale staging is swept. A pre-existing directory without the
    /// marker is never adopted, even when empty, because an app may populate it later.
    internal static func ownedTrashRoot(in parent: URL, createIfNeeded: Bool) -> URL? {
        // Serialized with `removeStaleTrashStaging` so a sweep never deletes a live publisher's staging marker.
        trashRootPublicationLock.lock()
        defer { trashRootPublicationLock.unlock() }
        let root = parent.appendingPathComponent(trashDirectoryName, isDirectory: true)
        let marker = root.appendingPathComponent(trashOwnerMarkerName, isDirectory: false)
        var info = stat()
        if Darwin.lstat(root.path, &info) != 0 {
            guard createIfNeeded, errno == ENOENT else {
                return nil
            }
            // Build the root with its marker under a private staging name, then publish it with an exclusive
            // rename: a crash can never leave an unmarked `capgo_trash` behind (stale staging is swept).
            let staging = parent.appendingPathComponent("\(trashStagingPrefix)\(UUID().uuidString)", isDirectory: true)
            guard Darwin.mkdir(staging.path, 0o700) == 0 else {
                return nil
            }
            let stagingMarker = staging.appendingPathComponent(trashOwnerMarkerName, isDirectory: false)
            let fd = Darwin.open(stagingMarker.path, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0o600)
            if fd >= 0 {
                Darwin.close(fd)
                if renamex_np(staging.path, root.path, UInt32(RENAME_EXCL)) == 0 {
                    return root
                }
            }
            Darwin.unlink(stagingMarker.path)
            Darwin.rmdir(staging.path)
            // Another caller may have published the root meanwhile; only a marked directory is accepted below.
            guard Darwin.lstat(root.path, &info) == 0 else {
                return nil
            }
        }
        guard (info.st_mode & S_IFMT) == S_IFDIR else {
            return nil
        }
        var markerInfo = stat()
        guard Darwin.lstat(marker.path, &markerInfo) == 0, (markerInfo.st_mode & S_IFMT) == S_IFREG else {
            return nil
        }
        // Cache eviction removes the oldest files first: keep the marker newer than any trash it guards, so the
        // marker never disappears while UUID trash folders remain (which would disable the sweep for that root).
        if createIfNeeded {
            try? FileManager.default.setAttributes([.modificationDate: Date()], ofItemAtPath: marker.path)
        }
        return root
    }

    /// Staging name used while publishing a new trash root; only ever holds the owner marker.
    internal static let trashStagingPrefix = "capgo_trash.staging-"

    /// Serializes trash-root publication with stale-staging cleanup (both only run in this process).
    private static let trashRootPublicationLock = NSLock()

    /// Removes staging roots left by a crash during publication. Only `trashStagingPrefix<UUID>` directories whose
    /// sole entry is the owner marker are removed, so nothing else in `parent` is ever touched.
    internal static func removeStaleTrashStaging(in parent: URL) {
        trashRootPublicationLock.lock()
        defer { trashRootPublicationLock.unlock() }
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: parent.path) else {
            return
        }
        for name in names where name.hasPrefix(trashStagingPrefix) {
            guard UUID(uuidString: String(name.dropFirst(trashStagingPrefix.count))) != nil else {
                continue
            }
            let staging = parent.appendingPathComponent(name, isDirectory: true)
            var info = stat()
            guard Darwin.lstat(staging.path, &info) == 0, (info.st_mode & S_IFMT) == S_IFDIR,
                  let contents = try? FileManager.default.contentsOfDirectory(atPath: staging.path),
                  contents.allSatisfy({ $0 == trashOwnerMarkerName }) else {
                continue
            }
            Darwin.unlink(staging.appendingPathComponent(trashOwnerMarkerName).path)
            Darwin.rmdir(staging.path)
        }
    }

    /// Only UUID-named children of `trashDirectoryName` are swept; nothing outside that directory is ever touched.
    static func isUpdaterTrashFolderName(_ name: String) -> Bool {
        return UUID(uuidString: name) != nil
    }

    static func isTrashPathInFlight(_ url: URL) -> Bool {
        let key = canonicalTrashPath(for: url)
        asyncDeleteLock.lock()
        defer { asyncDeleteLock.unlock() }
        return inFlightTrashPaths.contains(key)
    }

    public static func hasPendingBundleDeletions() -> Bool {
        asyncDeleteLock.lock()
        defer { asyncDeleteLock.unlock() }
        return pendingAsyncDeleteCount > 0
    }

    @discardableResult
    public static func drainPendingBundleDeletions(timeout: TimeInterval = 30) -> Bool {
        if DispatchQueue.getSpecific(key: asyncDeleteQueueKey) != nil {
            return true
        }
        // The group (left after the worker's teardown) is the completion barrier; the pending count drops earlier.
        return asyncDeleteGroup.wait(timeout: .now() + max(0, timeout)) == .success
    }

    internal func bundleTrashParentDirectory() -> URL {
        return libraryDir.appendingPathComponent("NoCloud", isDirectory: true)
    }

    /// Atomically renames `source` aside into `<trashParent>/capgo_trash/<UUID>` (updater-owned, same volume)
    /// and unlinks it on a serial background queue. Falls back to synchronous deletion if rename fails
    /// or if `source` is not a regular directory (e.g. symlink or file).
    internal func removeDirectoryAsync(_ source: URL, trashParent: URL? = nil) throws {
        var statBuf = stat()
        if Darwin.lstat(source.path, &statBuf) != 0 {
            if errno == ENOENT {
                return
            }
            try FileManager.default.removeItem(atPath: source.path)
            return
        }
        if (statBuf.st_mode & S_IFMT) != S_IFDIR {
            try FileManager.default.removeItem(atPath: source.path)
            return
        }

        let resolvedTrashParent = trashParent ?? source.deletingLastPathComponent()
        guard let trashRoot = Self.ownedTrashRoot(in: resolvedTrashParent, createIfNeeded: true) else {
            // Never rename into (or later sweep) a directory the updater does not own.
            try FileManager.default.removeItem(atPath: source.path)
            return
        }
        let trashName = UUID().uuidString
        let trashURL = trashRoot.appendingPathComponent(trashName, isDirectory: true)
        let trashKey = Self.canonicalTrashPath(parent: trashRoot, name: trashName)

        // Track before rename so a concurrent orphan sweep cannot observe and double-unlink it, and reserve the
        // drain before rename so a concurrent low-space check never misses blocks held by the moved tree.
        Self.asyncDeleteLock.lock()
        Self.inFlightTrashPaths.insert(trashKey)
        Self.asyncDeleteLock.unlock()
        Self.reserveAsyncDelete()

        let renameResult: Int32
        if let override = Self.asyncDeleteRenameOverrideForTesting {
            renameResult = override(source, trashURL)
        } else {
            renameResult = Darwin.rename(source.path, trashURL.path)
        }

        if renameResult == 0 {
            scheduleAsyncTrashUnlink(trashURL: trashURL, trashName: trashName, trashKey: trashKey)
            return
        }

        let renameErrno = errno
        Self.releaseAsyncDeleteReservation(trashKey: trashKey)

        if !FileManager.default.fileExists(atPath: source.path) {
            return
        }
        logger?.debug("Atomic rename-aside failed (errno=\(renameErrno)), falling back to synchronous delete for \(source.lastPathComponent)")
        try FileManager.default.removeItem(atPath: source.path)
    }

    private static func isAsyncDeleteEpochActive(_ epoch: UInt64) -> Bool {
        asyncDeleteLock.lock()
        defer { asyncDeleteLock.unlock() }
        return pendingAsyncDeleteCount > 0 && asyncDeleteActiveEpoch == epoch
    }

    private static func beginAsyncDeleteBackgroundTaskIfNeeded(forEpoch epoch: UInt64) {
        guard isAsyncDeleteEpochActive(epoch) else {
            return
        }
        asyncDeleteBgTaskLock.lock()
        guard asyncDeleteBgTaskId == .invalid,
              let begin = asyncDeleteBackgroundTaskBegin,
              let end = asyncDeleteBackgroundTaskEnd else {
            asyncDeleteBgTaskLock.unlock()
            return
        }
        asyncDeleteBgTaskGeneration &+= 1
        let generation = asyncDeleteBgTaskGeneration
        asyncDeleteBgTaskLock.unlock()

        let started = begin("CapgoAsyncBundleDelete") {
            asyncDeleteBgTaskLock.lock()
            let taskToEnd: UIBackgroundTaskIdentifier
            if asyncDeleteBgTaskGeneration == generation {
                asyncDeleteBgTaskGeneration &+= 1
                taskToEnd = asyncDeleteBgTaskId
                asyncDeleteBgTaskId = .invalid
            } else {
                taskToEnd = .invalid
            }
            asyncDeleteBgTaskLock.unlock()
            if taskToEnd != .invalid {
                end(taskToEnd)
            }
        }
        guard started != .invalid else {
            return
        }

        let stillActive = isAsyncDeleteEpochActive(epoch)
        var shouldEndImmediately = false
        asyncDeleteBgTaskLock.lock()
        if stillActive && asyncDeleteBgTaskGeneration == generation {
            asyncDeleteBgTaskId = started
        } else {
            shouldEndImmediately = true
        }
        asyncDeleteBgTaskLock.unlock()
        if shouldEndImmediately {
            end(started)
        }
    }

    /// After a background assertion expires, pending unlinks can outlive the assertion. Foreground return must
    /// acquire a replacement when work is still pending, even if the pending count never reached zero.
    internal static func reacquireAsyncDeleteBackgroundTaskForPendingWork() {
        asyncDeleteAssertionGate.lock()
        defer { asyncDeleteAssertionGate.unlock() }
        asyncDeleteLock.lock()
        let pending = pendingAsyncDeleteCount > 0
        let epoch = asyncDeleteActiveEpoch
        asyncDeleteLock.unlock()
        if pending {
            beginAsyncDeleteBackgroundTaskIfNeeded(forEpoch: epoch)
        }
    }

    private static func endAsyncDeleteBackgroundTaskIfNeeded() {
        asyncDeleteBgTaskLock.lock()
        asyncDeleteBgTaskGeneration &+= 1
        let taskToEnd = asyncDeleteBgTaskId
        asyncDeleteBgTaskId = .invalid
        let end = asyncDeleteBackgroundTaskEnd
        asyncDeleteBgTaskLock.unlock()
        if taskToEnd != .invalid, let end {
            end(taskToEnd)
        }
    }

    /// Counts a pending async delete (and enters the drain group) before the rename that moves blocks into trash.
    private static func reserveAsyncDelete() {
        asyncDeleteReserveHookForTesting?()
        asyncDeleteAssertionGate.lock()
        defer { asyncDeleteAssertionGate.unlock() }
        asyncDeleteLock.lock()
        let becameActive = pendingAsyncDeleteCount == 0
        if becameActive {
            asyncDeleteActiveEpoch &+= 1
        }
        let activeEpoch = asyncDeleteActiveEpoch
        pendingAsyncDeleteCount += 1
        asyncDeleteGroup.enter()
        asyncDeleteLock.unlock()
        // The background assertion follows the reservation count: the 0 -> 1 transition acquires it, so any
        // successful rename that follows is always covered, whichever reservation happens to fail.
        if becameActive {
            beginAsyncDeleteBackgroundTaskIfNeeded(forEpoch: activeEpoch)
        }
    }

    /// Undoes `reserveAsyncDelete` when the rename-aside did not happen.
    private static func releaseAsyncDeleteReservation(trashKey: String) {
        finishAsyncDeleteSlot(trashKey: trashKey)
    }

    /// Single exit for a reservation (worker teardown or failed rename): every transition to idle releases the
    /// background assertion before the drain group can complete; a later reservation re-acquires it.
    private static func finishAsyncDeleteSlot(trashKey: String) {
        asyncDeleteAssertionGate.lock()
        defer {
            asyncDeleteAssertionGate.unlock()
            asyncDeleteGroup.leave()
        }
        asyncDeleteLock.lock()
        inFlightTrashPaths.remove(trashKey)
        pendingAsyncDeleteCount -= 1
        let becameIdle = pendingAsyncDeleteCount == 0
        if becameIdle {
            asyncDeleteActiveEpoch &+= 1
        }
        asyncDeleteLock.unlock()
        // Reservations cannot change while the gate is held, so going idle simply ends the assertion.
        if becameIdle {
            endAsyncDeleteBackgroundTaskIfNeeded()
        }
    }

    private func scheduleAsyncTrashUnlink(trashURL: URL, trashName: String, trashKey: String) {
        let bgLogger = self.logger
        Self.asyncDeleteQueue.async {
            defer {
                Self.finishAsyncDeleteSlot(trashKey: trashKey)
            }
            if let hook = Self.asyncDeleteBeforeUnlinkHookForTesting {
                hook(trashURL)
            }
            do {
                if FileManager.default.fileExists(atPath: trashURL.path) {
                    try FileManager.default.removeItem(at: trashURL)
                }
            } catch {
                bgLogger?.debug("Async trash cleanup error for \(trashName): \(error.localizedDescription)")
            }
        }
    }

    public func delete(id: String) -> Bool {
        return self.delete(id: id, removeInfo: true)
    }

    /// Resume incomplete deletes one-by-one. Safe across app kill / OOM because
    /// delete() marks DELETING before disk work and only clears registry after confirm.
    public func drainPendingDeletes() {
        var pendingIds = Set(self.list(raw: true).filter { $0.isDeleting() }.map { $0.getId() }.filter { !$0.isEmpty })
        pendingIds.formUnion(self.pendingDeletes.ids())
        for id in pendingIds {
            if Thread.current.isCancelled {
                logger.warn("drainPendingDeletes was cancelled")
                return
            }
            autoreleasepool {
                logger.info("Resuming pending delete for bundle: \(id)")
                // delete owns retirement. A second removal could erase a newer retry for this ID.
                _ = self.delete(id: id, removeInfo: true)
            }
        }
    }

    public func cleanupDeltaCache() {
        cleanupDeltaCache(threadToCheck: nil)
    }

    public func cleanupDeltaCache(threadToCheck: Thread?) {
        // Check if thread was cancelled
        if let thread = threadToCheck, thread.isCancelled {
            logger.warn("cleanupDeltaCache was cancelled before starting")
            return
        }

        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: cacheFolder.path) else {
            return
        }
        do {
            try self.removeDirectoryAsync(cacheFolder, trashParent: cacheFolder.deletingLastPathComponent())
            logger.info("Cleaned up delta cache folder")
        } catch {
            logger.error("Failed to cleanup delta cache")
            logger.debug("Error: \(error.localizedDescription)")
        }
    }

    public func cleanupDownloadDirectories(allowedIds: Set<String>) {
        cleanupDownloadDirectories(allowedIds: allowedIds, threadToCheck: nil)
    }

    public func cleanupDownloadDirectories(allowedIds: Set<String>, threadToCheck: Thread?) {
        let bundleRoot = libraryDir.appendingPathComponent(bundleDirectory)
        let fileManager = FileManager.default

        guard fileManager.fileExists(atPath: bundleRoot.path) else {
            return
        }

        do {
            let contents = try fileManager.contentsOfDirectory(at: bundleRoot, includingPropertiesForKeys: [.isDirectoryKey], options: [.skipsHiddenFiles])

            for url in contents {
                // Check if thread was cancelled
                if let thread = threadToCheck, thread.isCancelled {
                    logger.warn("cleanupDownloadDirectories was cancelled")
                    return
                }

                let resourceValues = try url.resourceValues(forKeys: [.isDirectoryKey])
                if resourceValues.isDirectory != true {
                    continue
                }

                let id = url.lastPathComponent

                if allowedIds.contains(id) {
                    continue
                }

                do {
                    try self.removeDirectoryAsync(url, trashParent: self.bundleTrashParentDirectory())
                    if fileManager.fileExists(atPath: url.path) {
                        logger.error("Orphan bundle directory still present after delete")
                        logger.debug("Bundle ID: \(id)")
                        continue
                    }
                    self.removeBundleInfo(id: id)
                    logger.info("Deleted orphan bundle directory")
                    logger.debug("Bundle ID: \(id)")
                } catch {
                    logger.error("Failed to delete orphan bundle directory")
                    logger.debug("Bundle ID: \(id), Error: \(error.localizedDescription)")
                }
            }
        } catch {
            logger.error("Failed to enumerate bundle directory for cleanup")
            logger.debug("Error: \(error.localizedDescription)")
        }
    }

    public func allowedBundleIdsForCleanup() -> Set<String> {
        var allowedIds = Set(self.list(raw: true).compactMap { info -> String? in
            let id = info.getId()
            // DELETED tombstones must not protect leftover folders.
            // DELETING stays protected so drainPendingDeletes owns the removal.
            if id.isEmpty || info.isDeleted() {
                return nil
            }
            return id
        })
        let currentId = self.getCurrentBundleId()
        if !currentId.isEmpty {
            allowedIds.insert(currentId)
        }
        let fallback = self.getFallbackBundle()
        let fallbackId = fallback.getId()
        if !fallbackId.isEmpty && !fallback.isDeleting() {
            allowedIds.insert(fallbackId)
        }
        if let next = self.getNextBundle() {
            let nextId = next.getId()
            if !nextId.isEmpty && !next.isDeleting() {
                allowedIds.insert(nextId)
            }
        }
        #if CAPGO_UPDATER_PREVIEW
        if let previewFallback = self.getPreviewFallbackBundle() {
            let previewId = previewFallback.getId()
            if !previewId.isEmpty && !previewFallback.isDeleting() {
                allowedIds.insert(previewId)
            }
        }
        #endif
        return allowedIds
    }

    public func cleanupOrphanedTempFolders(threadToCheck: Thread?) {
        // Temp unzip folders live in Library; trash only ever lives in updater-owned `capgo_trash` directories.
        var sweepRoots: [(directory: URL, allowTempUnzip: Bool)] = [(libraryDir, true)]
        for parent in [bundleTrashParentDirectory(), cacheFolder.deletingLastPathComponent()] {
            Self.removeStaleTrashStaging(in: parent)
            if let ownedRoot = Self.ownedTrashRoot(in: parent, createIfNeeded: false) {
                sweepRoots.append((ownedRoot, false))
            }
        }

        for root in sweepRoots {
            if let thread = threadToCheck, thread.isCancelled {
                logger.warn("cleanupOrphanedTempFolders was cancelled")
                return
            }
            sweepOrphanedFolders(in: root.directory, allowTempUnzip: root.allowTempUnzip, threadToCheck: threadToCheck)
        }

        if let thread = threadToCheck, thread.isCancelled {
            logger.warn("cleanupOrphanedTempFolders was cancelled")
            return
        }

        // Also cleanup old download temp files (package_*.tmp and update_*.dat)
        cleanupOldDownloadTempFiles(threadToCheck: threadToCheck)
        pruneZipPartials(keeping: Self.maxZipPartials)
    }

    private func sweepOrphanedFolders(in directory: URL, allowTempUnzip: Bool, threadToCheck: Thread?) {
        let fileManager = FileManager.default
        guard fileManager.fileExists(atPath: directory.path) else {
            return
        }
        do {
            let contents = try fileManager.contentsOfDirectory(
                at: directory,
                includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey],
                options: [.skipsHiddenFiles]
            )
            for url in contents {
                if let thread = threadToCheck, thread.isCancelled {
                    logger.warn("cleanupOrphanedTempFolders was cancelled")
                    return
                }
                guard let kind = orphanedFolderKind(at: url, allowTempUnzip: allowTempUnzip) else {
                    continue
                }
                do {
                    try fileManager.removeItem(at: url)
                    logger.info(kind == .trash ? "Deleted orphaned async trash folder" : "Deleted orphaned temp unzip folder")
                    logger.debug("Folder: \(url.lastPathComponent)")
                } catch {
                    if kind == .trash && Self.isMissingFileError(error) {
                        logger.debug("Orphaned async trash folder already removed concurrently: \(url.lastPathComponent)")
                        continue
                    }
                    logger.error("Failed to delete orphaned temp folder")
                    logger.debug("Folder: \(url.lastPathComponent), Error: \(error.localizedDescription)")
                }
            }
        } catch {
            logger.error("Failed to enumerate directory for temp folder cleanup")
            logger.debug("Directory: \(directory.path), Error: \(error.localizedDescription)")
        }
    }

    internal static func isMissingFileError(_ error: Error) -> Bool {
        let nsError = error as NSError
        if nsError.domain == NSCocoaErrorDomain && nsError.code == NSFileNoSuchFileError {
            return true
        }
        if nsError.domain == NSPOSIXErrorDomain && nsError.code == Int(ENOENT) {
            return true
        }
        if let underlying = nsError.userInfo[NSUnderlyingErrorKey] as? Error {
            return isMissingFileError(underlying)
        }
        return false
    }

    private enum OrphanedFolderKind {
        case tempUnzip
        case trash
    }

    private func orphanedFolderKind(at url: URL, allowTempUnzip: Bool) -> OrphanedFolderKind? {
        guard let resourceValues = try? url.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey]),
              resourceValues.isDirectory == true,
              resourceValues.isSymbolicLink != true else {
            return nil
        }
        let folderName = url.lastPathComponent
        if url.deletingLastPathComponent().lastPathComponent == Self.trashDirectoryName, Self.isUpdaterTrashFolderName(folderName) {
            return Self.isTrashPathInFlight(url) ? nil : .trash
        }
        if allowTempUnzip && folderName.hasPrefix(TEMP_UNZIP_PREFIX) {
            return .tempUnzip
        }
        return nil
    }

    private struct TempCleanupTarget {
        let directory: URL
        let matches: (String) -> Bool
        let regularFilesOnly: Bool
    }

    private func cleanupOldDownloadTempFiles(threadToCheck: Thread? = nil) {
        let fileManager = FileManager.default
        var targets = [
            TempCleanupTarget(directory: cacheFolder, matches: Self.isStaleUpdaterTempFileName, regularFilesOnly: false)
        ]
        if let documentsDir = legacyDocumentsDirectory() {
            // Only clean legacy updater package/metadata files in the app-shared Documents directory.
            targets.append(
                TempCleanupTarget(directory: documentsDir, matches: Self.isLegacyDocumentsUpdaterTempFileName, regularFilesOnly: true)
            )
        }
        let oneHourAgo = Date().addingTimeInterval(-3600)

        for target in targets {
            guard fileManager.fileExists(atPath: target.directory.path) else {
                continue
            }
            do {
                let contents = try fileManager.contentsOfDirectory(
                    at: target.directory,
                    includingPropertiesForKeys: [.contentModificationDateKey, .isDirectoryKey],
                    options: [.skipsHiddenFiles]
                )

                for url in contents {
                    if let thread = threadToCheck, thread.isCancelled {
                        logger.warn("cleanupOldDownloadTempFiles was cancelled")
                        return
                    }
                    let fileName = url.lastPathComponent
                    guard target.matches(fileName) else {
                        continue
                    }

                    let resourceValues = try? url.resourceValues(forKeys: [.contentModificationDateKey, .isDirectoryKey])
                    if target.regularFilesOnly, resourceValues?.isDirectory == true {
                        continue
                    }

                    // Only delete files older than 1 hour
                    if let modDate = resourceValues?.contentModificationDate,
                       modDate < oneHourAgo {
                        do {
                            try fileManager.removeItem(at: url)
                            logger.debug("Deleted old download temp file: \(fileName)")
                        } catch {
                            logger.debug("Failed to delete old download temp file: \(fileName), Error: \(error.localizedDescription)")
                        }
                    }
                }
            } catch {
                logger.debug("Failed to enumerate directory for temp file cleanup: \(error.localizedDescription)")
            }
        }
    }

    public func getBundleDirectory(id: String) throws -> URL {
        return try Self.resolveBundleDirectory(libraryDir: libraryDir, bundleId: id)
    }

    struct ResetState {
        let currentBundlePath: String
        let fallbackBundleId: String
        let nextBundleId: String?
    }

    func captureResetState() -> ResetState {
        ResetState(
            currentBundlePath: UserDefaults.standard.string(forKey: self.CAP_SERVER_PATH) ?? self.DEFAULT_FOLDER,
            fallbackBundleId: UserDefaults.standard.string(forKey: self.FALLBACK_VERSION) ?? BundleInfo.ID_BUILTIN,
            nextBundleId: UserDefaults.standard.string(forKey: self.NEXT_VERSION)
        )
    }

    func restoreResetState(_ state: ResetState) {
        let currentBundlePath = state.currentBundlePath.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? self.DEFAULT_FOLDER
            : state.currentBundlePath
        let fallbackBundleId = state.fallbackBundleId.isEmpty ? BundleInfo.ID_BUILTIN : state.fallbackBundleId

        self.setCurrentBundle(bundle: currentBundlePath)
        UserDefaults.standard.set(fallbackBundleId, forKey: self.FALLBACK_VERSION)
        nextBundleLock.lock()
        let targetNext = state.nextBundleId.flatMap { $0.isEmpty ? nil : $0 }
        if let targetNext {
            UserDefaults.standard.set(targetNext, forKey: self.NEXT_VERSION)
        } else {
            UserDefaults.standard.removeObject(forKey: self.NEXT_VERSION)
        }
        UserDefaults.standard.synchronize()
        nextBundleLock.unlock()
    }

    func prepareResetStateForTransition() {
        self.setCurrentBundle(bundle: "")
        self.setFallbackBundle(fallback: Optional<BundleInfo>.none)
        _ = self.setNextBundle(next: Optional<String>.none)
    }

    /// Persists (or clears) the queued next-bundle ID without emitting `setNext` events,
    /// sending `set_next` stats, or rewriting the bundle's stored status.
    func preserveNextBundleId(_ nextId: String?) {
        nextBundleLock.lock()
        let targetNext = nextId.flatMap { $0.isEmpty ? nil : $0 }
        if let targetNext {
            UserDefaults.standard.set(targetNext, forKey: self.NEXT_VERSION)
        } else {
            UserDefaults.standard.removeObject(forKey: self.NEXT_VERSION)
        }
        UserDefaults.standard.synchronize()
        nextBundleLock.unlock()
    }

    /// Startup floor fallback: an internal reset to builtin that keeps a distinct queued update pending,
    /// because activating that update runs its own floor check.
    func resetRejectedStartupBundle() {
        self.clearNextBundleIfCurrent()
        self.setCurrentBundle(bundle: "")
        self.setFallbackBundle(fallback: Optional<BundleInfo>.none)
    }

    func finalizeResetTransition(previousBundleName: String, isInternal: Bool) {
        if !isInternal {
            self.sendStats(action: "reset", versionName: self.getCurrentBundle().getVersionName(), oldVersionName: previousBundleName)
        }
    }

    /// Retries for interrupted downloads only. Checksum/signature blocks use `markIntegrityBlockedVersion(version:)`.
    public static let maxIncompleteDownloadRetries = 3
    private let incompleteRetryCountPrefix = "capgo_incomplete_retry_count_"
    private let incompleteFailReportedPrefix = "capgo_incomplete_fail_reported_"
    private let integrityBlockedVersionPrefix = "capgo_integrity_blocked_version_"
    private let interruptedDownloadBundlePrefix = "capgo_interrupted_download_bundle_"
    private let incompleteRetryReservationPrefix = "capgo_incomplete_retry_reserved_"

    func incompleteDownloadRetryCount(version: String) -> Int {
        guard !version.isEmpty else {
            return 0
        }
        return max(0, UserDefaults.standard.integer(forKey: incompleteRetryCountPrefix + self.retryScopedVersion(version)))
    }

    func incrementIncompleteDownloadRetryCount(version: String) {
        guard !version.isEmpty else {
            return
        }
        let next = self.incompleteDownloadRetryCount(version: version) + 1
        UserDefaults.standard.set(next, forKey: incompleteRetryCountPrefix + self.retryScopedVersion(version))
        UserDefaults.standard.synchronize()
    }

    private func clearIncompleteDownloadRetryKeys(version: String) -> Bool {
        guard !version.isEmpty else {
            return false
        }
        let defaults = UserDefaults.standard
        let scoped = self.retryScopedVersion(version)
        let keys = [
            incompleteRetryCountPrefix + scoped,
            incompleteRetryReservationPrefix + scoped,
            self.integrityBlockedVersionKey(version: version)
        ]
        var dirty = false
        for key in keys where defaults.object(forKey: key) != nil {
            defaults.removeObject(forKey: key)
            dirty = true
        }
        return dirty
    }

    func resetIncompleteDownloadRetryCount(version: String) {
        if self.clearIncompleteDownloadRetryKeys(version: version) {
            UserDefaults.standard.synchronize()
        }
    }

    /// Persist that the next download of `version` replaces a failed or interrupted attempt, before the old
    /// record is deleted, so process death between the delete and the download start cannot skip the charge.
    func reserveIncompleteDownloadRetry(version: String) {
        guard !version.isEmpty else {
            return
        }
        UserDefaults.standard.set(true, forKey: incompleteRetryReservationPrefix + self.retryScopedVersion(version))
        UserDefaults.standard.synchronize()
    }

    func hasIncompleteDownloadRetryReservation(version: String) -> Bool {
        !version.isEmpty && UserDefaults.standard.bool(forKey: incompleteRetryReservationPrefix + self.retryScopedVersion(version))
    }

    private static let retryChargeReceiptThreadKey = "CapgoUpdater.activeRetryChargeReceipt"

    private final class RetryChargeReceipt {
        var chargedVersion: String?
    }

    func refundIncompleteDownloadRetry(version: String) {
        CapgoUpdater.retryAccountingLock.lock()
        defer { CapgoUpdater.retryAccountingLock.unlock() }
        guard !version.isEmpty else {
            return
        }
        let scoped = self.retryScopedVersion(version)
        let countKey = incompleteRetryCountPrefix + scoped
        let count = UserDefaults.standard.integer(forKey: countKey)
        if count > 1 {
            UserDefaults.standard.set(count - 1, forKey: countKey)
        } else {
            UserDefaults.standard.removeObject(forKey: countKey)
        }
        UserDefaults.standard.synchronize()
    }

    /// Charge one retry slot right before a replacement download starts and consume the reservation.
    /// Downloads on iOS run synchronously, so a started attempt keeps its charge even if it throws.
    /// The cap check and the charge are atomic: returns false (refused, nothing charged) once the cap is reached.
    @discardableResult
    func chargeIncompleteDownloadRetry(version: String, admittedRetry: Bool) -> Bool {
        CapgoUpdater.retryAccountingLock.lock()
        defer { CapgoUpdater.retryAccountingLock.unlock() }
        guard !version.isEmpty else {
            return true
        }
        // Derive the preview/production scope once so the read, the write and the reservation use one key.
        let scoped = self.retryScopedVersion(version)
        let countKey = incompleteRetryCountPrefix + scoped
        let reservationKey = incompleteRetryReservationPrefix + scoped
        guard admittedRetry || UserDefaults.standard.bool(forKey: reservationKey) else {
            return true
        }
        let count = UserDefaults.standard.integer(forKey: countKey)
        if count >= CapgoUpdater.maxIncompleteDownloadRetries {
            return false
        }
        UserDefaults.standard.set(count + 1, forKey: countKey)
        UserDefaults.standard.removeObject(forKey: reservationKey)
        UserDefaults.standard.synchronize()
        if let receipt = Thread.current.threadDictionary[Self.retryChargeReceiptThreadKey] as? RetryChargeReceipt {
            receipt.chargedVersion = version
        }
        return true
    }

    /// A transfer-start hook that refuses the download because the retry cap is already reached.
    struct IncompleteRetryRefusedError: Error {}

    /// The slot owner could not delete an incomplete stored record before replacing it.
    struct IncompleteBundleDeletionPendingError: Error {}

    /// Preview sessions keep their own retry budget and reservation (same scope as the integrity block).
    private func retryScopedVersion(_ version: String) -> String {
        #if CAPGO_UPDATER_PREVIEW
        return (self.previewSession ? "preview:" : "") + version
        #else
        return version
        #endif
    }

    private func integrityBlockedVersionKey(version: String) -> String {
        #if CAPGO_UPDATER_PREVIEW
        let scope = self.previewSession ? "preview:" : ""
        return integrityBlockedVersionPrefix + scope + version
        #else
        return integrityBlockedVersionPrefix + version
        #endif
    }

    func markIntegrityBlockedVersion(version: String) {
        guard !version.isEmpty else {
            return
        }
        UserDefaults.standard.set(true, forKey: self.integrityBlockedVersionKey(version: version))
        UserDefaults.standard.synchronize()
    }

    func isIntegrityBlockedVersion(version: String) -> Bool {
        !version.isEmpty && UserDefaults.standard.bool(forKey: self.integrityBlockedVersionKey(version: version))
    }

    /// One persisted record of the last bundle rolled back for missing notifyAppReady (version + checksum).
    /// A single key keeps storage bounded; a different offer, an explicit set/next/reset/setChannel or a
    /// native app update clears it.
    static let failedActivationKey = "capgo_failed_activation"

    func markFailedActivation(bundle: BundleInfo) {
        let version = bundle.getVersionName()
        guard !version.isEmpty, !bundle.isBuiltin() else {
            return
        }
        Self.failedActivationLock.lock()
        defer { Self.failedActivationLock.unlock() }
        UserDefaults.standard.set([version, bundle.getChecksum()], forKey: Self.failedActivationKey)
        UserDefaults.standard.set(self.failedActivationGeneration() + 1, forKey: Self.failedActivationGenerationKey)
        UserDefaults.standard.synchronize()
    }

    /// Bumped on every recorded failure so an in-flight up_to_date check cannot erase a newer one.
    static let failedActivationGenerationKey = "capgo_failed_activation_generation"
    private static let failedActivationLock = NSLock()

    func failedActivationGeneration() -> Int {
        UserDefaults.standard.integer(forKey: Self.failedActivationGenerationKey)
    }

    /// Snapshot taken before an update check; pass it to `clearFailedActivationOnUpToDate`. It changes when a
    /// failure is recorded or the running bundle changes (e.g. a rollback) while the check is in flight.
    func failedActivationSnapshot() -> String {
        Self.failedActivationLock.lock()
        defer { Self.failedActivationLock.unlock() }
        return self.unlockedFailedActivationSnapshot()
    }

    private func unlockedFailedActivationSnapshot() -> String {
        "\(self.failedActivationGeneration()):\(self.getCurrentBundle().getId())"
    }

    /// True when the automatic offer is the exact bundle that already failed activation. Any other offer
    /// clears the record so the next failure starts fresh. A nil/empty offered checksum matches on version.
    func isFailedActivationOffer(version: String, offeredChecksum: String?) -> Bool {
        guard let record = UserDefaults.standard.stringArray(forKey: Self.failedActivationKey), record.count == 2 else {
            return false
        }
        let offered = offeredChecksum ?? ""
        let sameChecksum = record[1].isEmpty || offered.isEmpty || record[1].caseInsensitiveCompare(offered) == .orderedSame
        if record[0] == version && sameChecksum {
            return true
        }
        self.clearFailedActivation()
        return false
    }

    static let channelPausedError = "channel_paused"

    /// An up_to_date answer means the channel stopped offering the failed bundle, so a later re-promotion may
    /// download it again. A paused channel still targets it: unpausing must not retry the same broken bundle.
    func clearFailedActivationOnUpToDate(error: String?, snapshotAtCheckStart: String, statusCode: Int) {
        // A non-2xx status is a failed check: the channel did not move. 0 means unknown.
        if error == Self.channelPausedError || statusCode >= 300 {
            return
        }
        Self.failedActivationLock.lock()
        defer { Self.failedActivationLock.unlock() }
        // A failure recorded, or a rollback done, while the check was in flight is newer than this answer: keep it.
        guard self.unlockedFailedActivationSnapshot() == snapshotAtCheckStart else {
            return
        }
        self.clearFailedActivation()
    }

    func clearFailedActivation() {
        guard UserDefaults.standard.object(forKey: Self.failedActivationKey) != nil else {
            return
        }
        UserDefaults.standard.removeObject(forKey: Self.failedActivationKey)
        UserDefaults.standard.synchronize()
    }

    func markInterruptedDownloadBundle(bundleId: String) {
        guard !bundleId.isEmpty else {
            return
        }
        UserDefaults.standard.set(true, forKey: interruptedDownloadBundlePrefix + bundleId)
        UserDefaults.standard.synchronize()
    }

    func isInterruptedDownloadBundle(bundleId: String) -> Bool {
        !bundleId.isEmpty && UserDefaults.standard.bool(forKey: interruptedDownloadBundlePrefix + bundleId)
    }

    private func clearInterruptedDownloadBundleKey(bundleId: String) -> Bool {
        guard !bundleId.isEmpty else {
            return false
        }
        let key = interruptedDownloadBundlePrefix + bundleId
        let defaults = UserDefaults.standard
        guard defaults.object(forKey: key) != nil else {
            return false
        }
        defaults.removeObject(forKey: key)
        return true
    }

    func clearInterruptedDownloadBundle(bundleId: String) {
        if self.clearInterruptedDownloadBundleKey(bundleId: bundleId) {
            UserDefaults.standard.synchronize()
        }
    }

    static func shouldRetryDownloadForExistingBundle(
        _ bundle: BundleInfo,
        bundleOnDisk: Bool,
        incompleteRetryCount: Int,
        integrityBlocked: Bool,
        interruptedDownloadFailure: Bool,
        isCurrentBundle: Bool,
        isQueuedNext: Bool
    ) -> Bool {
        if incompleteRetryCount >= CapgoUpdater.maxIncompleteDownloadRetries {
            return false
        }
        // An integrity block (left by an earlier attempt) stops on-disk rows from being reused, but a later attempt
        // that was interrupted is still a retry candidate: its files are deleted and the replacement is verified again.
        if integrityBlocked, !(bundle.isErrorStatus() && (!bundleOnDisk || interruptedDownloadFailure)) {
            return false
        }
        if bundle.isDeleted() || bundle.isDeleting() || bundle.isDownloading() {
            return incompleteRetryCount < CapgoUpdater.maxIncompleteDownloadRetries
        }
        if bundle.isErrorStatus() {
            if !bundleOnDisk {
                return incompleteRetryCount < CapgoUpdater.maxIncompleteDownloadRetries
            }
            return interruptedDownloadFailure
        }
        if bundle.getStatus() == BundleStatus.SUCCESS.storedValue {
            if isCurrentBundle || bundleOnDisk {
                return false
            }
            return incompleteRetryCount < CapgoUpdater.maxIncompleteDownloadRetries
        }
        if bundle.getStatus() == BundleStatus.PENDING.storedValue {
            if bundleOnDisk {
                return false
            }
            return true
        }
        return false
    }

    private func recordDecryptFailure(bundleId: String) {
        decryptFailureLock.lock()
        decryptFailedBundleIds.insert(bundleId)
        decryptFailureLock.unlock()
    }

    @discardableResult
    private func takeDecryptFailure(bundleId: String) -> Bool {
        decryptFailureLock.lock()
        defer { decryptFailureLock.unlock() }
        return decryptFailedBundleIds.remove(bundleId) != nil
    }

    func isBundleOnDisk(id: String) -> Bool {
        self.bundleExists(id: id)
    }

    /// Interrupted `downloading` records (e.g. process kill) emit `download_fail` once on the next launch, then move to `error`.
    func reconcileInterruptedDownloadsOnLaunch() {
        for info in self.list(raw: true) {
            if info.isBuiltin() || info.getId().isEmpty {
                continue
            }
            if info.getId() == self.getCurrentBundleId() {
                continue
            }
            let version = info.getVersionName()
            if info.isErrorStatus() {
                // Recoverable capped cleanup: a previous launch may have died after the ERROR write, or failed to
                // remove the files. Retry on every launch until they are gone.
                self.deleteLock.lock()
                if self.getBundleInfo(id: info.getId()).isErrorStatus() {
                    self.removeCappedInterruptedBundleFilesLocked(id: info.getId(), version: version)
                }
                self.deleteLock.unlock()
                continue
            }
            if !info.isDownloading() {
                continue
            }
            let reportedKey = incompleteFailReportedPrefix + info.getId()
            // Claim the row under deleteLock so a concurrent delete/replacement cannot interleave between the
            // reread and the ERROR write. The stat is sent outside the lock.
            var shouldReport = false
            self.deleteLock.lock()
            let currentInfo = self.getBundleInfo(id: info.getId())
            if !currentInfo.isDeleted() && !currentInfo.isDeleting() && currentInfo.isDownloading() {
                self.markInterruptedDownloadBundle(bundleId: info.getId())
                _ = self.saveBundleInfo(id: info.getId(), bundle: currentInfo.setStatus(status: BundleStatus.ERROR.storedValue))
                // The decrypted ZIP renamed to <staging>/<id> before extraction is not covered by cleanDownloadData,
                // and no later attempt reuses this id: drop it from both Caches and the legacy Documents staging path.
                let partialDir = try? self.getBundleDirectory(id: info.getId())
                for renamedZip in self.interruptedZipStagingPaths(for: info.getId()) {
                    var isDirectory: ObjCBool = false
                    if FileManager.default.fileExists(atPath: renamedZip.path, isDirectory: &isDirectory),
                       !isDirectory.boolValue,
                       renamedZip.standardizedFileURL.path != partialDir?.standardizedFileURL.path {
                        try? FileManager.default.removeItem(at: renamedZip)
                    }
                }
                self.removeCappedInterruptedBundleFilesLocked(id: info.getId(), version: version)
                if !UserDefaults.standard.bool(forKey: reportedKey) {
                    UserDefaults.standard.set(true, forKey: reportedKey)
                    UserDefaults.standard.synchronize()
                    shouldReport = true
                }
            }
            self.deleteLock.unlock()
            if shouldReport {
                self.sendStats(action: "download_fail", versionName: version)
            }
        }
    }

    /// No retry will replace a capped interrupted bundle, and cleanup protects every non-deleted record: drop its
    /// partial files. The record and interruption marker stay for retry accounting. Caller holds `deleteLock`.
    private func removeCappedInterruptedBundleFilesLocked(id: String, version: String) {
        guard self.isInterruptedDownloadBundle(bundleId: id),
              self.incompleteDownloadRetryCount(version: version) >= CapgoUpdater.maxIncompleteDownloadRetries,
              let partialDir = try? self.getBundleDirectory(id: id) else {
            return
        }
        removePartialManifestBundleDirectory(partialDir)
        cleanDownloadData(for: id)
        self.removeManifestPartials(ownedBy: id)
    }

    /// Removes manifest partial files owned by one download ID (see `manifestPartialURL`). Verified cache files
    /// and partials owned by other downloads are kept.
    private func removeManifestPartials(ownedBy id: String) {
        let prefix = "partial_\(CryptoCipher.shortPathKey(id))_"
        guard let files = try? FileManager.default.contentsOfDirectory(at: cacheFolder, includingPropertiesForKeys: nil) else {
            return
        }
        for url in files where url.lastPathComponent.hasPrefix(prefix) && url.lastPathComponent.hasSuffix(".tmp") {
            try? FileManager.default.removeItem(at: url)
        }
    }

    func canSet(bundle: BundleInfo) -> Bool {
        bundle.isBuiltin() || self.bundleExists(id: bundle.getId())
    }

    public func set(bundle: BundleInfo) -> Bool {
        return self.set(id: bundle.getId())
    }

    /// True when `id` still has a stored record and an installed folder (not deleted or being deleted).
    func hasStoredDownloadedBundle(id: String) -> Bool {
        self.hasStoredBundleInfo(id: id) && self.bundleExists(id: id)
    }

    func hasListedBundleEntry(id: String) -> Bool {
        let entry: URL
        do {
            entry = try self.getBundleDirectory(id: id)
        } catch {
            return false
        }
        var entryStat = stat()
        return lstat(entry.path, &entryStat) == 0
    }

    func bundleExists(id: String) -> Bool {
        let destPersist: URL
        do {
            destPersist = try self.getBundleDirectory(id: id)
        } catch {
            return false
        }
        var destStat = stat()
        guard lstat(destPersist.path, &destStat) == 0, (destStat.st_mode & S_IFMT) == S_IFDIR else {
            return false
        }
        let indexPersist: URL = destPersist.appendingPathComponent("index.html")
        var indexIsDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: indexPersist.path, isDirectory: &indexIsDir), !indexIsDir.boolValue else {
            return false
        }
        let bundleIndo: BundleInfo = self.getBundleInfo(id: id)
        return !bundleIndo.isDeleted() && !bundleIndo.isDeleting()
    }

    /// Activates a stored bundle only if it meets the native version floor. Builtin reset is always allowed.
    public func set(id: String) -> Bool {
        let newBundle: BundleInfo = self.getBundleInfo(id: id)
        if newBundle.isBuiltin() {
            self.reset()
            return true
        }
        if bundleExists(id: id) {
            do {
                try self.requireVersionNotBelowBuiltin(newBundle.getVersionName())
            } catch {
                return false
            }
            let currentBundleName = self.getCurrentBundle().getVersionName()
            guard let bundleDir = try? self.getBundleDirectory(id: id) else {
                self.setBundleStatus(id: id, status: BundleStatus.ERROR)
                self.sendStats(action: "set_fail", versionName: newBundle.getVersionName())
                return false
            }
            self.setCurrentBundle(bundle: bundleDir.path)
            self.setBundleStatus(id: id, status: BundleStatus.PENDING)
            self.sendStats(action: "set", versionName: newBundle.getVersionName(), oldVersionName: currentBundleName)
            return true
        }
        self.setBundleStatus(id: id, status: BundleStatus.ERROR)
        self.sendStats(action: "set_fail", versionName: newBundle.getVersionName())
        return false
    }

    /// Stages a pending bundle without finalizing it, checking the version floor before changing the active path.
    func stagePendingReload(bundle: BundleInfo) -> Bool {
        guard !bundle.isBuiltin(), bundleExists(id: bundle.getId()) else {
            return false
        }
        do {
            try self.requireVersionNotBelowBuiltin(bundle.getVersionName())
            let bundleDir = try self.getBundleDirectory(id: bundle.getId())
            self.setCurrentBundle(bundle: bundleDir.path)
            return true
        } catch {
            return false
        }
    }

    /// Points the current bundle back at `bundle` without sending stats, after an
    /// install whose reload failed left the WebView on it.
    func restoreCurrentBundle(_ bundle: BundleInfo) {
        if bundle.isBuiltin() {
            self.setCurrentBundle(bundle: "")
        } else if bundleExists(id: bundle.getId()),
                  let bundleDir = try? self.getBundleDirectory(id: bundle.getId()) {
            self.setCurrentBundle(bundle: bundleDir.path)
        }
    }

    #if CAPGO_UPDATER_PREVIEW
    func stagePreviewFallbackReload(bundle: BundleInfo) -> Bool {
        guard !bundle.isErrorStatus() else {
            return false
        }
        if bundle.isBuiltin() {
            self.setCurrentBundle(bundle: self.DEFAULT_FOLDER)
            return true
        }
        guard bundleExists(id: bundle.getId()) else {
            return false
        }
        guard let bundleDir = try? self.getBundleDirectory(id: bundle.getId()) else {
            return false
        }
        self.setCurrentBundle(bundle: bundleDir.path)
        return true
    }
    #endif

    func finalizePendingReload(bundle: BundleInfo, previousBundleName: String) {
        guard !bundle.isBuiltin() else {
            return
        }
        self.sendStats(action: "set", versionName: bundle.getVersionName(), oldVersionName: previousBundleName)
    }

    public func autoReset() {
        let currentBundle: BundleInfo = self.getCurrentBundle()
        if !currentBundle.isBuiltin() && !self.bundleExists(id: currentBundle.getId()) {
            logger.info("Folder at bundle path does not exist. Triggering reset.")
            self.reset()
            return
        }
        let bundlePath = UserDefaults.standard.string(forKey: self.CAP_SERVER_PATH)
        if Self.shouldResetForForeignBundle(
            bundlePath: bundlePath,
            isBuiltin: currentBundle.isBuiltin(),
            hasStoredBundleInfo: self.hasStoredBundleInfo(id: currentBundle.getId())
        ) {
            logger.info("Current bundle id is not one of the bundle ids stored by this plugin. Triggering reset.")
            self.reset()
        }
    }

    public func reset() {
        self.reset(isInternal: false)
    }

    public func reset(isInternal: Bool) {
        logger.info("reset: \(isInternal)")
        let currentBundleName = self.getCurrentBundle().getVersionName()
        self.prepareResetStateForTransition()
        self.finalizeResetTransition(previousBundleName: currentBundleName, isInternal: isInternal)
    }

    /// Flushes `UserDefaults` for `setSuccess`; overridable so tests can count and order flushes.
    func synchronizeDefaults() {
        UserDefaults.standard.synchronize()
    }

    public func setSuccess(bundle: BundleInfo, autoDeletePrevious: Bool) {
        let bundleId = bundle.getId()
        let fallback: BundleInfo = self.getFallbackBundle()
        var defaultsDirty = false
        if bundleId != BundleInfo.ID_BUILTIN && bundleId != BundleInfo.VERSION_UNKNOWN {
            let hasStoredInfo = UserDefaults.standard.data(forKey: "\(bundleId)\(self.INFO_SUFFIX)") != nil
            let alreadyPersistedSuccess = hasStoredInfo &&
                fallback.getId() == bundleId &&
                fallback.getStatus() == BundleStatus.SUCCESS.storedValue
            if !alreadyPersistedSuccess {
                let info = self.getBundleInfo(id: bundleId)
                if !hasStoredInfo || info.getId() != bundleId || info.getStatus() != BundleStatus.SUCCESS.storedValue {
                    logger.info("Setting status for bundle [\(bundleId)] to \(BundleStatus.SUCCESS)")
                    if self.saveBundleInfo(id: bundleId, bundle: info.setStatus(status: BundleStatus.SUCCESS.storedValue)) {
                        defaultsDirty = true
                    }
                }
            }
        }
        let versionName = bundle.getVersionName()
        if !versionName.isEmpty && self.clearIncompleteDownloadRetryKeys(version: versionName) {
            defaultsDirty = true
        }
        if self.clearInterruptedDownloadBundleKey(bundleId: bundleId) {
            defaultsDirty = true
        }
        #if CAPGO_UPDATER_PREVIEW
        let previewFallback = self.getPreviewFallbackBundle()
        let fallbackIsPreviewFallback = previewFallback?.getId() == fallback.getId()
        #else
        let fallbackIsPreviewFallback = false
        #endif
        logger.info("Fallback bundle is: \(fallback.toString())")
        logger.info("Version successfully loaded: \(bundle.toString())")
        let previousFallbackId = fallback.getId()
        let nextBundle = self.getNextBundle()
        let previousIsNext = nextBundle?.getId() == previousFallbackId &&
            !(nextBundle?.isDeleted() ?? true) &&
            !(nextBundle?.isErrorStatus() ?? true) &&
            !(nextBundle?.isDeleting() ?? true)
        let shouldDeletePrevious = autoDeletePrevious &&
            !fallback.isBuiltin() &&
            previousFallbackId != bundleId &&
            !fallbackIsPreviewFallback &&
            !previousIsNext
        if shouldDeletePrevious {
            // Mark durable intent before fallback switch so a kill mid-flight still retries.
            if !self.saveBundleInfo(id: previousFallbackId, bundle: fallback.setStatus(status: BundleStatus.DELETING.storedValue)) {
                self.logger.error("Failed to persist DELETING for previous bundle; queueing durable retry")
                self.logger.debug("Bundle ID: \(previousFallbackId)")
                self.pendingDeletes.insert(previousFallbackId)
            }
            self.synchronizeDefaults()
        }
        if self.updateFallbackBundleKey(fallback: bundle) {
            defaultsDirty = true
        }
        if defaultsDirty {
            self.synchronizeDefaults()
        }
        if shouldDeletePrevious {
            DispatchQueue.global(qos: .utility).async {
                let res = self.delete(id: previousFallbackId)
                if res {
                    self.logger.info("Deleted previous bundle")
                    self.logger.debug("Bundle ID: \(previousFallbackId)")
                } else {
                    self.logger.info("Previous bundle delete incomplete, will retry")
                    self.logger.debug("Bundle ID: \(previousFallbackId)")
                }
            }
        }
    }

    public func setError(bundle: BundleInfo) {
        self.setBundleStatus(id: bundle.getId(), status: BundleStatus.ERROR)
    }

    func unsetChannel(
        defaultChannelKey: String,
        defaultChannelFromSetChannelKey: String,
        configDefaultChannel: String,
        allowSetDefaultChannel: Bool,
        commitLocalChange: ((() -> Void) -> Bool)? = nil
    ) -> SetChannel {
        let setChannel: SetChannel = SetChannel()

        if !allowSetDefaultChannel {
            logger.error("unsetChannel is disabled by allowSetDefaultChannel config")
            setChannel.message = "unsetChannel is disabled by configuration"
            setChannel.error = "disabled_by_config"
            return setChannel
        }

        let applyLocalChange = {
            // Clear persisted defaultChannel and revert to config value
            UserDefaults.standard.removeObject(forKey: defaultChannelKey)
            UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelKey)
            UserDefaults.standard.synchronize()
            self.defaultChannel = configDefaultChannel
            self.logger.info("Persisted defaultChannel cleared, reverted to config value: \(configDefaultChannel)")
        }
        if let commitLocalChange {
            _ = commitLocalChange(applyLocalChange)
        } else {
            applyLocalChange()
        }

        setChannel.status = "ok"
        setChannel.message = "Channel override removed"
        return setChannel
    }

    func setChannel(
        channel: String,
        defaultChannelKey: String,
        defaultChannelFromSetChannelKey: String,
        allowSetDefaultChannel: Bool,
        configDefaultChannel: String = "",
        commitLocalChange: ((() -> Void) -> Bool)? = nil
    ) -> SetChannel {
        let setChannel: SetChannel = SetChannel()

        // Check if setting defaultChannel is allowed
        if !allowSetDefaultChannel {
            logger.error("setChannel is disabled by allowSetDefaultChannel config")
            setChannel.message = "setChannel is disabled by configuration"
            setChannel.error = "disabled_by_config"
            return setChannel
        }

        if isRemoteBlocked() {
            let blocked = remoteBlockedClientError()
            logger.debug("Skipping setChannel due to remote block (\(blocked.error)).")
            setChannel.message = blocked.message
            setChannel.error = blocked.error
            return setChannel
        }

        if (self.channelUrl ).isEmpty {
            logger.error("Channel URL is not set")
            setChannel.message = "Channel URL is not set"
            setChannel.error = "missing_config"
            return setChannel
        }
        guard let channelURL = URL(string: self.channelUrl) else {
            logger.error("Invalid channel URL")
            setChannel.message = "Channel URL is invalid"
            setChannel.error = "invalid_config"
            return setChannel
        }
        var parameters: InfoObject = self.createInfoObject()
        parameters.channel = channel
        guard let request = createRequest(url: channelURL, method: "POST", parameters: parameters.toParameters()) else {
            setChannel.error = "Request failed: invalid request"
            return setChannel
        }

        let result = performRequest(request, label: "setChannel")

        let rateLimit = self.checkAndHandleRateLimitResponse(
            statusCode: result.response?.statusCode,
            data: result.data,
            response: result.response
        )
        if rateLimit.blocked {
            setChannel.message = rateLimit.message
            setChannel.error = rateLimit.error
            return setChannel
        }

        if result.timedOut {
            setChannel.error = "Request timed out"
            return setChannel
        }

        if let error = result.error {
            self.logger.error("Error setting channel")
            self.logger.debug("Error: \(error.localizedDescription)")
            setChannel.error = "Request failed: \(error.localizedDescription)"
            return setChannel
        }

        guard let data = result.data else {
            setChannel.error = "Request failed: empty response"
            return setChannel
        }

        guard let responseValue = try? JSONDecoder().decode(SetChannelDec.self, from: data) else {
            setChannel.error = "decode_error"
            return setChannel
        }

        let statusCode = result.response?.statusCode ?? 0
        if statusCode < 200 || statusCode >= 300 {
            setChannel.message = responseValue.message ?? "Server error: \(statusCode)"
            setChannel.error = responseValue.error ?? "response_error"
            return setChannel
        }

        if let error = responseValue.error {
            setChannel.error = error
        } else if responseValue.unset == true {
            let applyLocalChange = {
                UserDefaults.standard.removeObject(forKey: defaultChannelKey)
                UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelKey)
                UserDefaults.standard.synchronize()
                self.defaultChannel = configDefaultChannel
                self.logger.info("Public channel requested, channel override removed")
            }
            if let commitLocalChange {
                _ = commitLocalChange(applyLocalChange)
            } else {
                applyLocalChange()
            }

            setChannel.status = responseValue.status ?? "ok"
            setChannel.message = responseValue.message
                ?? "Public channel requested, channel override removed. Device will use public channel automatically."
        } else {
            let applyLocalChange = {
                self.defaultChannel = channel
                UserDefaults.standard.set(channel, forKey: defaultChannelKey)
                UserDefaults.standard.set(true, forKey: defaultChannelFromSetChannelKey)
                UserDefaults.standard.synchronize()
                self.logger.info("defaultChannel persisted locally: \(channel)")
            }
            if let commitLocalChange {
                _ = commitLocalChange(applyLocalChange)
            } else {
                applyLocalChange()
            }

            setChannel.status = responseValue.status ?? ""
            setChannel.message = responseValue.message ?? ""
        }
        return setChannel
    }

    func getChannel(
        defaultChannelKey: String? = nil,
        defaultChannelFromSetChannelKey: String? = nil,
        configDefaultChannel: String = "",
        commitLocalChange: ((() -> Void) -> Bool)? = nil
    ) -> GetChannel {
        let getChannel: GetChannel = GetChannel()
        // Check if rate limit was exceeded
        if isRemoteBlocked() {
            let blocked = remoteBlockedClientError()
            logger.debug("Skipping getChannel due to remote block (\(blocked.error)).")
            getChannel.message = blocked.message
            getChannel.error = blocked.error
            return getChannel
        }

        if (self.channelUrl ).isEmpty {
            logger.error("Channel URL is not set")
            getChannel.message = "Channel URL is not set"
            getChannel.error = "missing_config"
            return getChannel
        }
        guard let channelURL = URL(string: self.channelUrl) else {
            logger.error("Invalid channel URL")
            getChannel.message = "Channel URL is invalid"
            getChannel.error = "invalid_config"
            return getChannel
        }
        let parameters: InfoObject = self.createInfoObject()
        guard let request = createRequest(url: channelURL, method: "PUT", parameters: parameters.toParameters()) else {
            getChannel.error = "Request failed: invalid request"
            return getChannel
        }

        let result = performRequest(request, label: "getChannel")

        let rateLimit = self.checkAndHandleRateLimitResponse(
            statusCode: result.response?.statusCode,
            data: result.data,
            response: result.response
        )
        if rateLimit.blocked {
            getChannel.message = rateLimit.message
            getChannel.error = rateLimit.error
            return getChannel
        }

        if result.timedOut {
            getChannel.error = "Request timed out"
            return getChannel
        }

        if let error = result.error {
            if let data = result.data, let bodyString = String(data: data, encoding: .utf8) {
                if bodyString.contains("channel_not_found") && result.response?.statusCode == 400 && !self.defaultChannel.isEmpty {
                    getChannel.channel = self.defaultChannel
                    getChannel.status = "default"
                    return getChannel
                }
            }

            self.logger.error("Error getting channel")
            self.logger.debug("Error: \(error.localizedDescription)")
            getChannel.error = "Request failed: \(error.localizedDescription)"
            return getChannel
        }

        guard let data = result.data else {
            getChannel.error = "Request failed: empty response"
            return getChannel
        }

        guard let responseValue = try? JSONDecoder().decode(GetChannelDec.self, from: data) else {
            getChannel.error = "decode_error"
            return getChannel
        }

        let statusCode = result.response?.statusCode ?? 0
        if let error = responseValue.error {
            if error == "channel_not_found", statusCode == 400, !self.defaultChannel.isEmpty {
                getChannel.channel = self.defaultChannel
                getChannel.status = "default"
                return getChannel
            }
            getChannel.error = error
            getChannel.message = responseValue.message ?? ""
            return getChannel
        }

        if statusCode < 200 || statusCode >= 300 {
            getChannel.message = responseValue.message ?? "Server error: \(statusCode)"
            getChannel.error = "response_error"
        } else {
            getChannel.status = responseValue.status ?? ""
            getChannel.message = responseValue.message ?? ""
            getChannel.channel = responseValue.channel ?? ""
            getChannel.allowSet = responseValue.allowSet ?? true
            let applyLocalChange = {
                self.persistDefaultChannelFromResponse(
                    channel: responseValue.channel,
                    status: responseValue.status,
                    defaultChannelKey: defaultChannelKey,
                    defaultChannelFromSetChannelKey: defaultChannelFromSetChannelKey,
                    configDefaultChannel: configDefaultChannel
                )
            }
            if let commitLocalChange {
                _ = commitLocalChange(applyLocalChange)
            } else {
                applyLocalChange()
            }
        }
        return getChannel
    }

    func persistDefaultChannelFromResponse(
        channel: String?,
        status: String?,
        defaultChannelKey: String?,
        defaultChannelFromSetChannelKey: String? = nil,
        configDefaultChannel: String = ""
    ) {
        if status == "default" {
            guard let channelName = channel?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !channelName.isEmpty else {
                return
            }
            var persisted = defaultChannel.trimmingCharacters(in: .whitespacesAndNewlines)
            if let defaultChannelKey, !defaultChannelKey.isEmpty,
               let stored = UserDefaults.standard.string(forKey: defaultChannelKey) {
                let trimmedStored = stored.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmedStored.isEmpty {
                    persisted = trimmedStored
                }
            }
            let fromSetChannel: Bool
            if let defaultChannelFromSetChannelKey, !defaultChannelFromSetChannelKey.isEmpty {
                fromSetChannel = UserDefaults.standard.bool(forKey: defaultChannelFromSetChannelKey)
            } else {
                fromSetChannel = false
            }
            // Upgrades: values from setChannel() before this marker existed read as stale fallbacks and may clear here.
            if channelName == persisted, !fromSetChannel {
                self.defaultChannel = configDefaultChannel
                if let defaultChannelKey, !defaultChannelKey.isEmpty {
                    UserDefaults.standard.removeObject(forKey: defaultChannelKey)
                    if let defaultChannelFromSetChannelKey, !defaultChannelFromSetChannelKey.isEmpty {
                        UserDefaults.standard.removeObject(forKey: defaultChannelFromSetChannelKey)
                    }
                    UserDefaults.standard.synchronize()
                }
                logger.info("defaultChannel cleared stale getChannel() fallback: \(channelName)")
            }
            return
        }
        guard let channelName = channel?.trimmingCharacters(in: .whitespacesAndNewlines),
              !channelName.isEmpty,
              channelName != BundleInfo.ID_BUILTIN else {
            return
        }

        let preserveSetChannelMarker: Bool
        if let defaultChannelFromSetChannelKey, !defaultChannelFromSetChannelKey.isEmpty {
            preserveSetChannelMarker =
                UserDefaults.standard.bool(forKey: defaultChannelFromSetChannelKey) && channelName == defaultChannel
        } else {
            preserveSetChannelMarker = false
        }

        self.defaultChannel = channelName
        if let defaultChannelKey, !defaultChannelKey.isEmpty {
            UserDefaults.standard.set(channelName, forKey: defaultChannelKey)
            if let defaultChannelFromSetChannelKey, !defaultChannelFromSetChannelKey.isEmpty, !preserveSetChannelMarker {
                UserDefaults.standard.set(false, forKey: defaultChannelFromSetChannelKey)
            }
            UserDefaults.standard.synchronize()
        }
        logger.info("defaultChannel synchronized from getChannel(): \(channelName)")
    }

    func listChannels() -> ListChannels {
        let listChannels: ListChannels = ListChannels()

        // Check if rate limit was exceeded
        if isRemoteBlocked() {
            let blocked = remoteBlockedClientError()
            logger.debug("Skipping listChannels due to remote block (\(blocked.error)).")
            listChannels.error = blocked.error
            return listChannels
        }

        if (self.channelUrl).isEmpty {
            logger.error("Channel URL is not set")
            listChannels.error = "Channel URL is not set"
            return listChannels
        }

        // Create info object and convert to query parameters
        let infoObject = self.createInfoObject()
        var urlComponents = URLComponents(string: self.channelUrl)
        var queryItems: [URLQueryItem] = urlComponents?.queryItems ?? []

        for (key, value) in infoObject.toParameters() {
            queryItems.append(URLQueryItem(name: key, value: String(describing: value)))
        }

        urlComponents?.queryItems = queryItems

        guard let url = urlComponents?.url else {
            logger.error("Invalid channel URL")
            listChannels.error = "Invalid channel URL"
            return listChannels
        }

        guard let request = createRequest(url: url, method: "GET", expectsJSONResponse: true) else {
            listChannels.error = "Invalid channel URL"
            return listChannels
        }

        let result = performRequest(request, label: "listChannels")

        let rateLimit = self.checkAndHandleRateLimitResponse(
            statusCode: result.response?.statusCode,
            data: result.data,
            response: result.response
        )
        if rateLimit.blocked {
            listChannels.error = rateLimit.error
            return listChannels
        }

        if result.timedOut {
            listChannels.error = "Request timed out"
            return listChannels
        }

        if let error = result.error {
            self.logger.error("Error listing channels")
            self.logger.debug("Error: \(error.localizedDescription)")
            listChannels.error = "Request failed: \(error.localizedDescription)"
            return listChannels
        }

        guard let data = result.data else {
            listChannels.error = "Request failed: empty response"
            return listChannels
        }

        guard let responseValue = try? JSONDecoder().decode(ListChannelsDec.self, from: data) else {
            listChannels.error = "decode_error"
            return listChannels
        }

        let statusCode = result.response?.statusCode ?? 0
        if let error = responseValue.error {
            listChannels.error = error
            return listChannels
        }

        if statusCode < 200 || statusCode >= 300 {
            listChannels.error = "response_error"
            return listChannels
        }

        if let channels = responseValue.channels {
            listChannels.channels = channels.map { channel in
                var channelDict: [String: Any] = [:]
                channelDict["id"] = channel.id
                channelDict["name"] = channel.name ?? ""
                channelDict["public"] = channel.public ?? false
                channelDict["allow_self_set"] = channel.allow_self_set ?? false
                return channelDict
            }
        }

        return listChannels
    }

    private let operationQueue = OperationQueue()

    let manifestConcurrency = ManifestConcurrencyPolicy(
        baseLimit: CapgoUpdater.manifestMaxConcurrentFiles,
        rampLimit: CapgoUpdater.manifestMultiplexedConcurrentFiles
    )
    let manifestMemoryBudget = ManifestMemoryBudget(
        capacity: CapgoUpdater.manifestMaxConcurrentFiles * CapgoUpdater.manifestTransferBufferBytes
    )

    private var manifestDownloadQueue: OperationQueue {
        manifestConcurrency.queue
    }

    func sendStats(action: String, versionName: String? = nil, oldVersionName: String? = "") {
        sendStatsWithMetadata(action: action, versionName: versionName, oldVersionName: oldVersionName, metadata: nil, onSent: nil)
    }

    func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String]) {
        sendStatsWithMetadata(action: action, versionName: versionName, oldVersionName: oldVersionName, metadata: metadata, onSent: nil)
    }

    func sendStats(action: String, versionName: String?, oldVersionName: String?, metadata: [String: String], onSent: @escaping () -> Void) {
        sendStatsWithMetadata(action: action, versionName: versionName, oldVersionName: oldVersionName, metadata: metadata, onSent: onSent)
    }

    private func sendStatsWithMetadata(
        action: String,
        versionName: String?,
        oldVersionName: String?,
        metadata: [String: String]?,
        onSent: (() -> Void)?
    ) {
        if isStatsStopped() {
            return
        }

        #if CAPGO_UPDATER_PREVIEW
        if previewSession {
            logger.debug("Skipping sendStats during preview session.")
            return
        }
        #endif

        guard !statsUrl.isEmpty else {
            return
        }

        let resolvedVersionName = versionName ?? getCurrentBundle().getVersionName()
        let info = createInfoObject()

        let event = StatsEvent(
            platform: info.platform,
            device_id: info.device_id,
            app_id: info.app_id,
            custom_id: info.custom_id,
            version_build: info.version_build,
            version_code: info.version_code,
            version_os: info.version_os,
            version_name: resolvedVersionName,
            old_version_name: oldVersionName ?? "",
            plugin_version: info.plugin_version,
            is_emulator: info.is_emulator,
            is_prod: info.is_prod,
            installSource: info.installSource,
            action: action,
            channel: info.channel,
            defaultChannel: info.defaultChannel,
            key_id: info.key_id,
            metadata: metadata,
            timestamp: Int64(Date().timeIntervalSince1970 * 1000)
        )

        statsQueueLock.lock()
        if statsStopped {
            statsQueueLock.unlock()
            return
        }
        // A cleanup burst must not displace earlier reports from the combined retry snapshot.
        if action == "delete" && statsQueue.count + statsInFlight.count >= CapgoUpdater.maxPendingStats {
            statsQueueLock.unlock()
            return
        }
        if statsQueue.count >= CapgoUpdater.maxPendingStats {
            statsQueue.removeFirst(statsQueue.count - CapgoUpdater.maxPendingStats + 1)
        }
        statsQueue.append(QueuedStatsEvent(event: event, onSent: onSent))
        statsUnsaved = true
        statsQueueLock.unlock()

        ensureStatsTimerStarted()
    }

    func restorePendingStats() {
        statsPersistLock.lock()
        let rootDir = pendingStatsRootDirectory()
        let fileURL = rootDir.appendingPathComponent(pendingStatsFileName)
        let filePath = fileURL.path
        CapgoUpdater.pendingStatsFileWriteLock.lock()
        let fileExists = FileManager.default.fileExists(atPath: filePath)
        let writeGen = CapgoUpdater.pendingStatsWriteGeneration
        // Keep the stamp only if the file did not change while it was read.
        let stampBefore = fileExists
            ? CapgoUpdater.readPendingStatsFileStamp(directory: rootDir, path: filePath, writeGeneration: writeGen)
            : nil
        let rawData = fileExists ? (try? Data(contentsOf: fileURL)) : nil
        afterPendingStatsReadForTests?()
        let stampAfter = rawData != nil
            ? CapgoUpdater.readPendingStatsFileStamp(directory: rootDir, path: filePath, writeGeneration: writeGen)
            : nil
        let stamp = stampBefore == stampAfter ? stampAfter : nil
        CapgoUpdater.pendingStatsFileWriteLock.unlock()

        guard fileExists else {
            statsQueueLock.lock()
            if statsInFlight.isEmpty && statsQueue.isEmpty && !statsUnsaved {
                pendingStatsDiskState = .cleanEmpty(stamp: nil, content: nil)
            }
            statsQueueLock.unlock()
            statsPersistLock.unlock()
            return
        }
        guard let data = rawData,
              let events = try? JSONDecoder().decode([StatsEvent].self, from: data) else {
            statsPersistLock.unlock()
            return
        }

        statsQueueLock.lock()
        let wasEmpty = statsInFlight.isEmpty && statsQueue.isEmpty
        for event in events {
            if statsQueue.count >= CapgoUpdater.maxPendingStats {
                break
            }
            statsQueue.append(QueuedStatsEvent(event: event, onSent: nil))
        }
        let restoredCount = statsQueue.count
        updatePendingStatsDiskStateAfterRestore(
            wasEmpty: wasEmpty,
            restoredEventCount: events.count,
            stamp: stamp,
            content: data
        )
        statsQueueLock.unlock()
        statsPersistLock.unlock()

        if restoredCount > 0 {
            logger.info("Restored \(restoredCount) pending stats events")
            ensureStatsTimerStarted()
        }
    }

    /// Caller must hold both statsPersistLock and statsQueueLock.
    private func updatePendingStatsDiskStateAfterRestore(
        wasEmpty: Bool,
        restoredEventCount: Int,
        stamp: PendingStatsFileStamp?,
        content: Data
    ) {
        if wasEmpty && !statsUnsaved {
            if restoredEventCount == 0 {
                pendingStatsDiskState = stamp.map { .cleanEmpty(stamp: $0, content: content) } ?? .unknown
            } else if restoredEventCount <= CapgoUpdater.maxPendingStats, let stamp {
                pendingStatsDiskState = .cleanNonEmpty(stamp, content: content)
            } else {
                pendingStatsDiskState = .unknown
            }
        } else if restoredEventCount > 0 {
            statsUnsaved = true
            pendingStatsDiskState = .unknown
        }
    }

    func persistPendingStats() {
        persistStatsQueue()
    }

    private func pendingStatsRootDirectory() -> URL {
        pendingStatsDirectoryOverride ?? libraryDir
    }

    /// Caller must hold statsPersistLock.
    private func writePendingStatsFile(
        events: [StatsEvent],
        root: URL
    ) -> (stamp: PendingStatsFileStamp?, content: Data?, succeeded: Bool) {
        let fileURL = root.appendingPathComponent(pendingStatsFileName)
        do {
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            let data = try statsJSONEncoder.encode(events)
            let temp = root.appendingPathComponent("\(pendingStatsFileName).\(UUID().uuidString).tmp")
            defer { self.removeFileIfPresent(at: temp) }
            try data.write(to: temp)

            CapgoUpdater.pendingStatsFileWriteLock.lock()
            defer { CapgoUpdater.pendingStatsFileWriteLock.unlock() }
            do {
                try replaceItemAtomically(at: fileURL, withItemAt: temp)
                var resourceURL = fileURL
                var values = URLResourceValues()
                values.isExcludedFromBackup = true
                try resourceURL.setResourceValues(values)
                CapgoUpdater.pendingStatsWriteGeneration &+= 1
                let writeGen = CapgoUpdater.pendingStatsWriteGeneration
                let stamp = CapgoUpdater.readPendingStatsFileStamp(
                    directory: root,
                    path: fileURL.path,
                    writeGeneration: writeGen
                )
                return (stamp, data, true)
            } catch {
                CapgoUpdater.pendingStatsWriteGeneration &+= 1
                throw error
            }
        } catch {
            logger.error("Failed to persist stats queue")
            logger.debug("Error: \(error.localizedDescription)")
            return (nil, nil, false)
        }
    }

    private func persistStatsQueue() {
        statsPersistLock.lock()
        defer { statsPersistLock.unlock() }
        guard !isStatsStopped() else { return }
        persistStatsQueueLocked()
    }

    private func persistStatsQueueAsync() {
        guard !isStatsStopped() else { return }
        statsPersistQueue.async { [weak self] in
            self?.persistStatsQueue()
        }
    }

    /// Returns true if on-disk state matches a clean empty queue (caller holds statsPersistLock).
    private func canSkipCleanEmptyPendingStats(rootDir: URL, cachedState: PendingStatsDiskState) -> Bool {
        let cachedStamp: PendingStatsFileStamp?
        let cachedContent: Data?
        if case let .cleanEmpty(stamp, content) = cachedState, stamp?.directory == rootDir {
            cachedStamp = stamp
            cachedContent = content
        } else {
            cachedStamp = nil
            cachedContent = nil
        }
        let filePath = cachedStamp?.path ?? rootDir.appendingPathComponent(pendingStatsFileName).path
        CapgoUpdater.pendingStatsFileWriteLock.lock()
        let currentGen = CapgoUpdater.pendingStatsWriteGeneration
        let diskStamp = CapgoUpdater.readPendingStatsFileStamp(
            directory: rootDir,
            path: filePath,
            writeGeneration: currentGen
        )
        let matchesDisk = diskStamp == nil || (
            cachedStamp != nil && cachedStamp?.writeGeneration == currentGen && diskStamp == cachedStamp &&
                CapgoUpdater.pendingStatsFileContentMatches(path: filePath, expected: cachedContent)
        )
        CapgoUpdater.pendingStatsFileWriteLock.unlock()
        guard matchesDisk else {
            return false
        }
        statsQueueLock.lock()
        let stillCleanEmpty = statsInFlight.isEmpty && statsQueue.isEmpty && !statsUnsaved
        if stillCleanEmpty && diskStamp == nil {
            pendingStatsDiskState = .cleanEmpty(stamp: nil, content: nil)
        }
        statsQueueLock.unlock()
        return stillCleanEmpty
    }

    /// Returns true if on-disk state already matches the clean in-memory queue (caller holds statsPersistLock).
    private func canSkipCleanPendingStatsPersist(rootDir: URL) -> Bool {
        statsQueueLock.lock()
        guard !statsUnsaved else {
            statsQueueLock.unlock()
            return false
        }
        let isEmpty = statsInFlight.isEmpty && statsQueue.isEmpty
        let cachedState = pendingStatsDiskState
        statsQueueLock.unlock()

        if isEmpty {
            return canSkipCleanEmptyPendingStats(rootDir: rootDir, cachedState: cachedState)
        }

        guard case let .cleanNonEmpty(stamp, content) = cachedState, stamp.directory == rootDir else {
            return false
        }
        CapgoUpdater.pendingStatsFileWriteLock.lock()
        let currentGen = CapgoUpdater.pendingStatsWriteGeneration
        let matchesDisk = stamp.writeGeneration == currentGen &&
            CapgoUpdater.readPendingStatsFileStamp(
                directory: rootDir,
                path: stamp.path,
                writeGeneration: currentGen
            ) == stamp &&
            CapgoUpdater.pendingStatsFileContentMatches(path: stamp.path, expected: content)
        CapgoUpdater.pendingStatsFileWriteLock.unlock()
        guard matchesDisk else {
            return false
        }
        statsQueueLock.lock()
        let stillCleanNonEmpty = !statsUnsaved && !(statsInFlight.isEmpty && statsQueue.isEmpty)
        statsQueueLock.unlock()
        return stillCleanNonEmpty
    }

    /// Caller must hold statsPersistLock, including for the final shutdown snapshot.
    private func persistStatsQueueLocked() {
        let rootDir = pendingStatsRootDirectory()
        if canSkipCleanPendingStatsPersist(rootDir: rootDir) {
            return
        }

        pendingStatsDiskState = .unknown
        statsQueueLock.lock()
        var events = statsInFlight.map(\.event) + statsQueue.map(\.event)
        statsUnsaved = false
        statsQueueLock.unlock()
        if events.count > CapgoUpdater.maxPendingStats {
            events = Array(events.suffix(CapgoUpdater.maxPendingStats))
        }

        let result = writePendingStatsFile(events: events, root: rootDir)
        if result.succeeded {
            if events.isEmpty {
                pendingStatsDiskState = result.stamp.map { .cleanEmpty(stamp: $0, content: result.content) } ?? .unknown
            } else if let stamp = result.stamp, let content = result.content {
                pendingStatsDiskState = .cleanNonEmpty(stamp, content: content)
            } else {
                pendingStatsDiskState = .unknown
            }
        } else {
            pendingStatsDiskState = .unknown
            statsQueueLock.lock()
            statsUnsaved = true
            statsQueueLock.unlock()
        }
    }

    private func ensureStatsTimerStarted() {
        if isStatsStopped() {
            return
        }
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.statsQueueLock.lock()
            guard !self.statsStopped else {
                self.statsQueueLock.unlock()
                return
            }
            if self.statsFlushTimer == nil || !self.statsFlushTimer!.isValid {
                // Use closure-based timer to avoid strong reference cycle
                self.statsFlushTimer = Timer.scheduledTimer(
                    withTimeInterval: CapgoUpdater.statsFlushInterval,
                    repeats: true
                ) { [weak self] _ in
                    self?.flushStatsQueue()
                }
            }
            self.statsQueueLock.unlock()
        }
    }

    /// Lets the next periodic flush send right away: the stats server answered, or the app returned to the foreground.
    func resetStatsBackoff() {
        statsQueueLock.lock()
        statsFailedAttempts = 0
        statsQueueLock.unlock()
    }

    /// Delays the next stats retry. Caller must hold statsQueueLock.
    private func backOffStatsLocked() {
        let ceiling = min(CapgoUpdater.statsBackoffMax, CapgoUpdater.statsFlushInterval * pow(2, Double(min(statsFailedAttempts, 20))))
        statsFailedAttempts += 1
        // Jitter keeps devices that failed together from retrying together.
        statsRetryAt = statsBackoffClock() + Double.random(in: (ceiling / 2)...ceiling)
    }

    internal func flushStatsQueue() {
        if isStatsStopped() {
            return
        }
        let hasRetryAfter = isRemoteBlocked()
        if hasRetryAfter {
            logger.debug("Deferring stats flush until Retry-After expires.")
        }

        statsQueueLock.lock()
        guard !statsStopped, statsInFlight.isEmpty, !statsQueue.isEmpty else {
            statsQueueLock.unlock()
            return
        }
        // Retry-After and the backoff only delay the network call.
        // Save events queued since the last write, as a send would.
        if hasRetryAfter || (statsFailedAttempts > 0 && statsBackoffClock() < statsRetryAt) {
            let unsaved = statsUnsaved
            statsQueueLock.unlock()
            if unsaved {
                persistStatsQueueAsync()
            }
            return
        }
        let queuedEvents = statsQueue
        statsQueue.removeAll()
        statsInFlight = queuedEvents
        statsQueueLock.unlock()

        let eventsToSend = queuedEvents.map(\.event)

        operationQueue.maxConcurrentOperationCount = 1

        let operation = BlockOperation {
            if self.abandonStoppedStatsFlush() {
                return
            }
            // Persist the selected in-flight batch on the background operation queue before starting the POST.
            self.persistStatsQueue()
            let semaphore = DispatchSemaphore(value: 0)
            let waitTimeout = self.statsWaitTimeout()
            let finishedLock = NSLock()
            var finished = false
            let task = self.sendJSONPost(urlString: self.statsUrl, completionQueue: nil, body: {
                try JSONEncoder().encode(eventsToSend)
            }, completion: { responseData, httpResponse, responseError in
                finishedLock.lock()
                let alreadyTimedOut = finished
                finished = true
                finishedLock.unlock()
                if alreadyTimedOut {
                    return
                }
                if self.abandonStoppedStatsFlush() {
                    semaphore.signal()
                    return
                }
                if self.checkAndHandleRateLimitResponse(statusCode: httpResponse?.statusCode, data: responseData, response: httpResponse).blocked {
                    self.requeueStatsEvents(queuedEvents)
                    semaphore.signal()
                    return
                }

                if let statusCode = httpResponse?.statusCode, !(200...299).contains(statusCode) {
                    if CapgoUpdater.isTransientStatsFailure(statusCode) {
                        self.requeueStatsEvents(queuedEvents)
                        self.logger.error("Error sending stats batch")
                        self.logger.debug("Retrying later, response code: \(statusCode)")
                    } else {
                        self.clearStatsInFlight()
                        self.logger.error("Dropping stats batch after permanent error")
                        self.logger.debug("Response code: \(statusCode)")
                    }
                    semaphore.signal()
                    return
                }

                if let error = responseError {
                    self.requeueStatsEvents(queuedEvents)
                    self.logger.error("Error sending stats batch")
                    self.logger.debug("Response: nil, Error: \(error.localizedDescription)")
                } else {
                    self.clearStatsInFlight()
                    self.logger.info("Stats batch sent successfully")
                    self.logger.debug("Sent \(eventsToSend.count) events")
                    self.runStatsCallbacks(queuedEvents)
                }
                semaphore.signal()
            })
            if semaphore.wait(timeout: .now() + waitTimeout) == .timedOut {
                finishedLock.lock()
                let alreadyFinished = finished
                finished = true
                finishedLock.unlock()
                if !alreadyFinished {
                    task?.cancel()
                    self.logger.error("Stats batch request timed out after \(Int(waitTimeout))s")
                    if !self.abandonStoppedStatsFlush() {
                        self.requeueStatsEvents(queuedEvents)
                    }
                }
            }
        }
        operationQueue.addOperation(operation)
    }

    /// Unit tests only: returns after the current send, if any, and every queued save have finished.
    internal func waitForStatsIdleForTesting() {
        operationQueue.waitUntilAllOperationsAreFinished()
        statsPersistQueue.sync { /* Returns once every queued save has run. */ }
    }

    private func abandonStoppedStatsFlush() -> Bool {
        isStatsStopped()
    }

    /// Only 429, request timeout and 5xx are worth retrying; other 4xx are permanent rejections.
    private static func isTransientStatsFailure(_ statusCode: Int) -> Bool {
        return statusCode == 429 || statusCode == 408 || statusCode >= 500
    }

    private func runStatsCallbacks(_ sentEvents: [QueuedStatsEvent]) {
        for sentEvent in sentEvents {
            sentEvent.onSent?()
        }
    }

    private func requeueStatsEvents(_ events: [QueuedStatsEvent]) {
        guard !events.isEmpty else { return }
        // Retry-After replaces the backoff when the server sent one.
        let hasRetryAfter = isRemoteBlocked()
        statsQueueLock.lock()
        guard !statsStopped else {
            statsQueueLock.unlock()
            return
        }
        if !hasRetryAfter {
            backOffStatsLocked()
        }
        statsInFlight.removeAll()
        statsQueue.insert(contentsOf: events, at: 0)
        if statsQueue.count > CapgoUpdater.maxPendingStats {
            statsQueue.removeFirst(statsQueue.count - CapgoUpdater.maxPendingStats)
            statsUnsaved = true
        }
        statsQueueLock.unlock()
        persistStatsQueueAsync()
        ensureStatsTimerStarted()
    }

    private func clearStatsInFlight() {
        statsQueueLock.lock()
        let stopped = statsStopped
        let hadInFlight = !statsInFlight.isEmpty
        statsFailedAttempts = 0
        statsInFlight.removeAll()
        if hadInFlight {
            statsUnsaved = true
        }
        statsQueueLock.unlock()
        if !stopped && hadInFlight {
            persistStatsQueueAsync()
        }
    }

    public func getBundleInfo(id: String?) -> BundleInfo {
        var trueId = BundleInfo.VERSION_UNKNOWN
        if id != nil {
            trueId = id!
        }
        let result: BundleInfo
        if BundleInfo.ID_BUILTIN == trueId {
            result = BundleInfo(id: trueId, version: self.versionBuild, status: BundleStatus.SUCCESS, checksum: "")
        } else if BundleInfo.VERSION_UNKNOWN == trueId {
            result = BundleInfo(id: trueId, version: "", status: BundleStatus.ERROR, checksum: "")
        } else {
            do {
                result = try self.bundleInfoCache.get(id: trueId, key: "\(trueId)\(self.INFO_SUFFIX)")
            } catch {
                logger.error("Failed to parse bundle info")
                logger.debug("Bundle ID: \(trueId), Error: \(error.localizedDescription)")
                result = BundleInfo(id: trueId, version: "", status: BundleStatus.PENDING, checksum: "")
            }
        }
        return result
    }

    /// Fills a missing link/comment on the stored record of `id` and returns it, or returns nil without writing
    /// when the record or its folder no longer exists. Runs under `deleteLock` so it cannot race `delete`.
    func fillStoredBundleMetadataIfPresent(id: String, link: String?, comment: String?) -> BundleInfo? {
        self.deleteLock.lock()
        defer { self.deleteLock.unlock() }
        guard self.hasStoredBundleInfo(id: id), self.bundleExists(id: id) else {
            return nil
        }
        var stored = self.getBundleInfo(id: id)
        guard stored.getId() == id else {
            return nil
        }
        var changed = false
        if let link, stored.getLink() == nil {
            stored = stored.setLink(link: link)
            changed = true
        }
        if let comment, stored.getComment() == nil {
            stored = stored.setComment(comment: comment)
            changed = true
        }
        if changed {
            self.saveBundleInfo(id: id, bundle: stored)
        }
        return stored
    }

    /// Every stored bundle whose version name matches `version`, in `list()` order.
    public func getBundleInfosByVersionName(version: String) -> [BundleInfo] {
        self.list().filter { $0.getVersionName() == version }
    }

    public func getBundleInfoByVersionName(version: String) -> BundleInfo? {
        let installed: [BundleInfo] = self.list()
        for i in installed {
            if i.getVersionName() == version {
                return i
            }
        }
        return nil
    }

    /// Includes deleted or incomplete registry entries omitted from the default non-raw list.
    func findRegistryBundleByVersionName(version: String) -> BundleInfo? {
        guard !version.isEmpty else {
            return nil
        }
        var tombstoneMatch: BundleInfo?
        for i in self.list(raw: true) {
            if i.isBuiltin() || i.isUnknown() || i.getVersionName() != version {
                continue
            }
            if !i.isDeleted() && !i.isDeleting() {
                return i
            }
            if tombstoneMatch == nil {
                tombstoneMatch = i
            }
        }
        return tombstoneMatch
    }

    private func removeBundleInfo(id: String) {
        self.saveBundleInfo(id: id, bundle: nil)
    }

    @discardableResult
    public func saveBundleInfo(id: String, bundle: BundleInfo?) -> Bool {
        if bundle != nil && (bundle!.isBuiltin() || bundle!.isUnknown()) {
            logger.info("Not saving info for bundle [\(id)] \(bundle?.toString() ?? "")")
            return false
        }
        if bundle == nil {
            logger.info("Removing info for bundle [\(id)]")
            self.bundleInfoCache.remove(id: id, key: "\(id)\(self.INFO_SUFFIX)")
            return true
        }
        let update = bundle!.setId(id: id)
        logger.info("Storing info for bundle [\(id)] \(update.toString())")
        do {
            try self.bundleInfoCache.save(id: id, key: "\(id)\(self.INFO_SUFFIX)", bundle: update)
            return true
        } catch {
            logger.error("Failed to save bundle info")
            logger.debug("Bundle ID: \(id), Error: \(error.localizedDescription)")
            return false
        }
    }

    private func setBundleStatus(id: String, status: BundleStatus) {
        logger.info("Setting status for bundle [\(id)] to \(status)")
        let info = self.getBundleInfo(id: id)
        self.saveBundleInfo(id: id, bundle: info.setStatus(status: status.storedValue))
    }

    public func getCurrentBundle() -> BundleInfo {
        return self.getBundleInfo(id: self.getCurrentBundleId())
    }

    public func getCurrentBundleId() -> String {
        guard let bundlePath: String = UserDefaults.standard.string(forKey: self.CAP_SERVER_PATH) else {
            return BundleInfo.ID_BUILTIN
        }
        if (bundlePath).isEmpty {
            return BundleInfo.ID_BUILTIN
        }
        // Split on the last UTF-8 `/` so an id that starts with a combining mark stays one component.
        // A trailing slash still yields the empty last component, matching `components(separatedBy:)`.
        let utf8 = bundlePath.utf8
        if let lastSlash = utf8.lastIndex(of: 0x2F) {
            return String(bundlePath[utf8.index(after: lastSlash)...])
        }
        return bundlePath
    }

    public func isUsingBuiltin() -> Bool {
        return (UserDefaults.standard.string(forKey: self.CAP_SERVER_PATH) ?? "") == self.DEFAULT_FOLDER
    }

    public func getFallbackBundle() -> BundleInfo {
        let id: String = UserDefaults.standard.string(forKey: self.FALLBACK_VERSION) ?? BundleInfo.ID_BUILTIN
        return self.getBundleInfo(id: id)
    }

    private func updateFallbackBundleKey(fallback: BundleInfo?) -> Bool {
        let targetId = fallback == nil ? BundleInfo.ID_BUILTIN : fallback!.getId()
        let defaults = UserDefaults.standard
        if defaults.string(forKey: self.FALLBACK_VERSION) == targetId {
            return false
        }
        defaults.set(targetId, forKey: self.FALLBACK_VERSION)
        return true
    }

    private func setFallbackBundle(fallback: BundleInfo?) {
        if self.updateFallbackBundleKey(fallback: fallback) {
            UserDefaults.standard.synchronize()
        }
    }

    public func getNextBundle() -> BundleInfo? {
        let id: String? = UserDefaults.standard.string(forKey: self.NEXT_VERSION)
        return self.getBundleInfo(id: id)
    }

    /// Clears the stored next bundle when it is already the running bundle, so nothing stays pending.
    @discardableResult
    public func clearNextBundleIfCurrent() -> Bool {
        guard let next = self.getNextBundle(), !next.isUnknown(), next.getId() == self.getCurrentBundle().getId() else {
            return false
        }
        logger?.info("Next bundle \(next.getId()) is already the current bundle. Clearing next.")
        _ = self.setNextBundle(next: Optional<String>.none)
        return true
    }

    #if CAPGO_UPDATER_PREVIEW
    public func getPreviewFallbackBundle() -> BundleInfo? {
        guard let id = UserDefaults.standard.string(forKey: self.PREVIEW_FALLBACK_VERSION) else {
            return nil
        }
        let bundle = self.getBundleInfo(id: id)
        if !bundle.isBuiltin() && !self.bundleExists(id: id) {
            _ = self.setPreviewFallbackBundle(fallback: nil)
            return nil
        }
        return bundle
    }

    public func setPreviewFallbackBundle(fallback: String?) -> Bool {
        guard let fallbackId = fallback else {
            UserDefaults.standard.removeObject(forKey: self.PREVIEW_FALLBACK_VERSION)
            UserDefaults.standard.synchronize()
            return true
        }
        let newBundle: BundleInfo = self.getBundleInfo(id: fallbackId)
        if !newBundle.isBuiltin() && !self.bundleExists(id: fallbackId) {
            return false
        }
        UserDefaults.standard.set(fallbackId, forKey: self.PREVIEW_FALLBACK_VERSION)
        UserDefaults.standard.synchronize()
        return true
    }
    #endif

    /// Captures the raw stored next bundle ID atomically under `nextBundleLock`.
    func captureNextBundleId() -> String? {
        nextBundleLock.lock()
        defer { nextBundleLock.unlock() }
        let rawCurrent = UserDefaults.standard.string(forKey: self.NEXT_VERSION)
        return rawCurrent.flatMap { $0.isEmpty ? nil : $0 }
    }

    private func clearRejectedBelowFloorMarkerLocked() {
        guard UserDefaults.standard.object(forKey: self.rejectedBelowFloorNextBundleIdKey) != nil else {
            return
        }
        UserDefaults.standard.removeObject(forKey: self.rejectedBelowFloorNextBundleIdKey)
        UserDefaults.standard.synchronize()
    }

    private func isNextBundleEligibleLocked(bundleId: String) -> Bool {
        if bundleId == BundleInfo.ID_BUILTIN {
            return true
        }
        let hasStoredInfo = self.hasStoredBundleInfo(id: bundleId)
        let info = self.getBundleInfo(id: bundleId)
        return hasStoredInfo
            && !info.isErrorStatus()
            && !info.isDeleted()
            && !info.isDeleting()
            && !self.isVersionBelowBuiltin(info.getVersionName())
            && self.bundleExists(id: bundleId)
    }

    /// Restores or clears the pre-preview `next` bundle atomically under `deleteLock` and `nextBundleLock`.
    /// Discards preview-owned selections by returning the slot to the eligible pre-preview snapshot (or empty
    /// when there was none), never revives a bundle cleared by `reload()` for `VERSION_BELOW_NATIVE`,
    /// normalizes a restored non-current bundle back to `PENDING` for readiness protection, clears an
    /// ineligible or below-floor snapshot, and returns the bundle to emit via `setNext` whenever an eligible
    /// bundle changes the slot so callers can notify after releasing their own locks.
    func restoreNextBundleSnapshotOutcome(previousNextBundleId: String?) -> (changed: Bool, notifiedBundle: BundleInfo?) {
        let normalizedSnapshot = previousNextBundleId.flatMap { $0.isEmpty ? nil : $0 }
        deleteLock.lock()
        defer { deleteLock.unlock() }
        nextBundleLock.lock()
        defer { nextBundleLock.unlock() }
        let rawCurrent = UserDefaults.standard.string(forKey: self.NEXT_VERSION)
        let currentNextId = rawCurrent.flatMap { $0.isEmpty ? nil : $0 }
        let rawRejected = UserDefaults.standard.string(forKey: self.rejectedBelowFloorNextBundleIdKey)
        let rejectedNextId = rawRejected.flatMap { $0.isEmpty ? nil : $0 }

        let targetNextId: String?
        if let normalizedSnapshot, normalizedSnapshot != rejectedNextId {
            if self.isNextBundleEligibleLocked(bundleId: normalizedSnapshot) {
                targetNextId = normalizedSnapshot
            } else {
                logger?.warn("Clearing ineligible or below-floor pre-preview next bundle: \(normalizedSnapshot)")
                targetNextId = nil
            }
        } else {
            targetNextId = nil
        }

        if let targetNextId, targetNextId != BundleInfo.ID_BUILTIN {
            let currentBundle = self.getCurrentBundle()
            let isCurrentSuccess = targetNextId == currentBundle.getId()
                && currentBundle.getStatus() == BundleStatus.SUCCESS.storedValue
            if !isCurrentSuccess {
                let targetInfo = self.getBundleInfo(id: targetNextId)
                if !targetInfo.isUnknown() && targetInfo.getStatus() != BundleStatus.PENDING.storedValue {
                    self.setBundleStatus(id: targetNextId, status: BundleStatus.PENDING)
                }
            }
        }

        guard currentNextId != targetNextId else {
            self.clearRejectedBelowFloorMarkerLocked()
            return (false, nil)
        }
        if let targetNextId {
            UserDefaults.standard.set(targetNextId, forKey: self.NEXT_VERSION)
        } else {
            UserDefaults.standard.removeObject(forKey: self.NEXT_VERSION)
        }
        UserDefaults.standard.removeObject(forKey: self.rejectedBelowFloorNextBundleIdKey)
        UserDefaults.standard.synchronize()
        let notifiedBundle = targetNextId.map { self.getBundleInfo(id: $0) }
        return (true, notifiedBundle)
    }

    /// Restores or clears the pre-preview `next` bundle and emits `setNext` outside `deleteLock` and `nextBundleLock`
    /// when an eligible bundle changes the slot.
    /// Returns true only when `NEXT_VERSION` was modified (cleared or restored).
    @discardableResult
    func restoreNextBundleSnapshot(previousNextBundleId: String?) -> Bool {
        let outcome = self.restoreNextBundleSnapshotOutcome(previousNextBundleId: previousNextBundleId)
        if let notifiedBundle = outcome.notifiedBundle {
            self.notifyListeners("setNext", ["bundle": notifiedBundle.toJSON()])
        }
        return outcome.changed
    }

    /// Clears the stored next bundle only while it still refers to `bundleId` (atomic with `setNextBundle`).
    /// When `recordBelowFloorRejection` is true, records `bundleId` so preview exit will not revive it.
    @discardableResult
    func clearNextBundleIfMatches(bundleId: String, recordBelowFloorRejection: Bool = false) -> Bool {
        nextBundleLock.lock()
        defer { nextBundleLock.unlock() }
        guard !bundleId.isEmpty, UserDefaults.standard.string(forKey: self.NEXT_VERSION) == bundleId else {
            return false
        }
        UserDefaults.standard.removeObject(forKey: self.NEXT_VERSION)
        if recordBelowFloorRejection {
            UserDefaults.standard.set(bundleId, forKey: self.rejectedBelowFloorNextBundleIdKey)
        }
        UserDefaults.standard.synchronize()
        return true
    }

    public func setNextBundle(next: String?) -> Bool {
        guard let nextId: String = next else {
            nextBundleLock.lock()
            UserDefaults.standard.removeObject(forKey: self.NEXT_VERSION)
            UserDefaults.standard.synchronize()
            nextBundleLock.unlock()
            return false
        }
        let newBundle: BundleInfo = self.getBundleInfo(id: nextId)
        if !newBundle.isBuiltin() && !self.bundleExists(id: nextId) {
            return false
        }
        nextBundleLock.lock()
        UserDefaults.standard.set(nextId, forKey: self.NEXT_VERSION)
        if UserDefaults.standard.string(forKey: self.rejectedBelowFloorNextBundleIdKey) == nextId {
            UserDefaults.standard.removeObject(forKey: self.rejectedBelowFloorNextBundleIdKey)
        }
        UserDefaults.standard.synchronize()
        nextBundleLock.unlock()
        self.setBundleStatus(id: nextId, status: BundleStatus.PENDING)
        self.sendStats(action: "set_next", versionName: newBundle.getVersionName(), oldVersionName: self.getCurrentBundle().getVersionName())
        self.notifyListeners("setNext", ["bundle": newBundle.toJSON()])
        return true
    }
}

private enum CurrentBundleParentVerdict {
    case rejected
    case allowed(descriptor: Int32, device: dev_t, inode: ino_t)
}

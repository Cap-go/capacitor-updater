import Capacitor
import Foundation
import os
#if canImport(Synchronization)
import Synchronization
#endif

private protocol LogLevelStorage: AnyObject {
    func load() -> Int
    func store(_ value: Int)
}

#if canImport(Synchronization)
@available(iOS 18.0, macOS 15.0, *)
private final class AtomicLogLevelStorage: LogLevelStorage, @unchecked Sendable {
    private let rawLevel: Atomic<Int>

    init(_ initial: Int) {
        self.rawLevel = Atomic(initial)
    }

    func load() -> Int {
        rawLevel.load(ordering: .relaxed)
    }

    func store(_ value: Int) {
        rawLevel.store(value, ordering: .relaxed)
    }
}
#endif

private final class LockedLogLevelStorage: LogLevelStorage {
    private let lock: OSAllocatedUnfairLock<Int>

    init(_ initial: Int) {
        self.lock = OSAllocatedUnfairLock(initialState: initial)
    }

    func load() -> Int {
        lock.withLock { $0 }
    }

    func store(_ value: Int) {
        lock.withLock { $0 = value }
    }
}

public class Logger {
    static let maxWebViewLogPayloadChars = 4096
    static let maxBufferedJSLogs = 200

    public enum LogLevel: Int {
        case silent = 0
        case error
        case warn
        case info
        case debug

        public static subscript(_ str: String) -> LogLevel? {
            var index = 0

            while let item = LogLevel(rawValue: index) {
                if str == "\(item)" {
                    return item
                }

                index += 1
            }

            return nil
        }

        public func asOSLogType() -> OSLogType {
            switch self {
            case .debug:
                return OSLogType.debug
            case .info:
                return OSLogType.info
            case .warn:
                return OSLogType.default
            case .error:
                return OSLogType.error
            case .silent:
                return OSLogType.info // Compiler wants this, it will never be used
            }
        }
        public func asString() -> String {
            switch self {
            case .debug:
                return "debug"
            case .info:
                return "info"
            case .warn:
                return "warn"
            case .error:
                return "error"
            case .silent:
                return "info"
            }
        }
    }

    public struct Options {
        public var level: LogLevel
        public var labels: [String: String]
        public var useSyslog: Bool

        public init(level: LogLevel = LogLevel.info, labels: [String: String] = [:], useSyslog: Bool = false) {
            self.level = level
            self.labels = labels
            self.useSyslog = useSyslog
        }
    }

    private let stateLock = NSLock()
    private let fastLevelStorage: LogLevelStorage

    private var _labels: [LogLevel: String] = [
        LogLevel.silent: "",
        LogLevel.error: "🔴",
        LogLevel.warn: "🟠",
        LogLevel.info: "🟢",
        LogLevel.debug: "🔎"
    ]

    public var labels: [String: String] {
        get {
            stateLock.lock()
            let snapshot = _labels
            stateLock.unlock()

            var result: [String: String] = [:]

            for (level, label) in snapshot {
                result[String(describing: level)] = label
            }

            return result
        }

        set {
            stateLock.lock()
            for (level, label) in newValue {
                if let logLevel = LogLevel[level] {
                    _labels[logLevel] = label
                }
            }
            stateLock.unlock()
        }
    }

    private var storedLevel = LogLevel.info

    public var level: LogLevel {
        get {
            LogLevel(rawValue: fastLevelStorage.load()) ?? .info
        }
        set {
            stateLock.lock()
            storedLevel = newValue
            fastLevelStorage.store(newValue.rawValue)
            stateLock.unlock()
        }
    }

    public var levelName: String {
        get {
            String(describing: level)
        }
        set {
            if let newLevel = LogLevel[newValue] {
                level = newLevel
            }
        }
    }

    private var _tag = ""

    public var tag: String {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return _tag
        }
        set {
            if !newValue.isEmpty {
                stateLock.lock()
                _tag = newValue
                stateLock.unlock()
            }
        }
    }

    private let kDefaultTimerLabel = "default"
    private var timers: [String: Date] = [:]
    private var storedUseSyslog = false
    public var useSyslog: Bool {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return storedUseSyslog
        }
        set {
            stateLock.lock()
            storedUseSyslog = newValue
            stateLock.unlock()
        }
    }
    private var storedJSLogHandler: ((_ level: String, _ message: String) -> Void)?
    private var jsLogListenerReady = true
    private var pendingJSLogs: [(level: String, message: String)] = []

    public func setJSLogHandler(_ handler: ((_ level: String, _ message: String) -> Void)?) {
        stateLock.lock()
        storedJSLogHandler = handler
        if handler == nil {
            pendingJSLogs.removeAll()
        }
        stateLock.unlock()
    }

    public func setJSLogListenerReady(_ ready: Bool) {
        stateLock.lock()
        jsLogListenerReady = ready
        stateLock.unlock()
    }

    public func flushBufferedJSLogsAndMarkReady() {
        stateLock.lock()
        jsLogListenerReady = true
        let handler = storedJSLogHandler
        let drained = pendingJSLogs
        pendingJSLogs.removeAll()
        stateLock.unlock()

        guard let handler else {
            return
        }
        for entry in drained {
            handler(entry.level, entry.message)
        }
    }

    public init(
        withTag tag: String,
        config: InstanceConfiguration? = nil,
        options: Options? = nil
    ) {
        #if canImport(Synchronization)
        if #available(iOS 18.0, macOS 15.0, *) {
            self.fastLevelStorage = AtomicLogLevelStorage(LogLevel.info.rawValue)
        } else {
            self.fastLevelStorage = LockedLogLevelStorage(LogLevel.info.rawValue)
        }
        #else
        self.fastLevelStorage = LockedLogLevelStorage(LogLevel.info.rawValue)
        #endif
        self.tag = tag
        if let config = config {
            // The logger plugin's name is LoggerBridge, we want to look at the config
            // named "Logger", so we can't use the Capacitor plugin config helper.
            if let configLevel = instanceConfigValue("level", from: config) as? String,
               let logLevel = LogLevel[configLevel] {
                level = logLevel
            }

            if let configLabels = instanceConfigValue("labels", from: config) as? [String: String] {
                labels = configLabels
            }

            if let configSyslog = instanceConfigValue("useSyslog", from: config) as? Bool {
                useSyslog = configSyslog
            }
        }

        if let options = options {
            self.level = options.level
            self.labels = options.labels
            self.useSyslog = options.useSyslog
        }
    }

    private func instanceConfigValue(_ configKey: String, from config: InstanceConfiguration) -> Any? {
        if let config = config.pluginConfigurations as? JSObject {
            return config[keyPath: KeyPath(stringLiteral: "Logger.\(configKey)")]
        }

        return nil
    }

    public func error(_ message: String) {
        log(atLevel: LogLevel.error, message: message)
    }

    public func warn(_ message: String) {
        log(atLevel: LogLevel.warn, message: message)
    }

    public func info(_ message: String) {
        log(atLevel: LogLevel.info, message: message)
    }

    public func log(_ message: String) {
        log(atLevel: LogLevel.info, message: message)
    }

    public func debug(_ message: String) {
        log(atLevel: LogLevel.debug, message: message)
    }

    func errorLazy(_ message: @autoclosure () -> String) {
        logLazy(atLevel: LogLevel.error, message: message())
    }

    func warnLazy(_ message: @autoclosure () -> String) {
        logLazy(atLevel: LogLevel.warn, message: message())
    }

    func infoLazy(_ message: @autoclosure () -> String) {
        logLazy(atLevel: LogLevel.info, message: message())
    }

    func debugLazy(_ message: @autoclosure () -> String) {
        logLazy(atLevel: LogLevel.debug, message: message())
    }

    func logLazy(atLevel level: LogLevel, message: @autoclosure () -> String) {
        guard canLog(atLevel: level) else {
            return
        }
        log(atLevel: level, message: message())
    }

    func logLazy(atLevel level: LogLevel, label: String?, tag: String, message: @autoclosure () -> String) {
        guard canLog(atLevel: level) else {
            return
        }
        log(atLevel: level, label: label, tag: tag, message: message())
    }

    public func dir(_ value: Any?) {
        // Check the log level here to avoid conversion to string
        if canLog(atLevel: LogLevel.info) {
            log(atLevel: LogLevel.info, message: String(describing: value))
        }
    }

    public func log(atLevel level: LogLevel, message: String) {
        guard canLog(atLevel: level) else {
            return
        }

        stateLock.lock()
        let allowed = storedLevel.rawValue >= level.rawValue
        let label = _labels[level]
        let currentTag = _tag
        let currentUseSyslog = storedUseSyslog
        let hasJSLogHandler = storedJSLogHandler != nil
        stateLock.unlock()

        guard allowed, let label else {
            return
        }

        print(atLevel: level, label: label, tag: currentTag, message: message, useSyslog: currentUseSyslog)
        guard hasJSLogHandler,
              let entry = buildWebViewLogEntry(level: level, label: label, tag: currentTag, message: message) else {
            return
        }
        var handlerToInvoke: ((_ level: String, _ message: String) -> Void)?
        stateLock.lock()
        if let handler = storedJSLogHandler {
            if jsLogListenerReady {
                handlerToInvoke = handler
            } else {
                pendingJSLogs.append((level: entry.level, message: entry.message))
                if pendingJSLogs.count > Self.maxBufferedJSLogs {
                    pendingJSLogs.removeFirst(pendingJSLogs.count - Self.maxBufferedJSLogs)
                }
            }
        }
        stateLock.unlock()
        handlerToInvoke?(entry.level, entry.message)
    }

    public func log(atLevel level: LogLevel, label: String?, tag: String, message: String) {
        guard canLog(atLevel: level) else {
            return
        }

        stateLock.lock()
        let allowed = storedLevel.rawValue >= level.rawValue
        let resolvedLabel = label ?? _labels[level]
        let currentUseSyslog = storedUseSyslog
        stateLock.unlock()

        guard allowed, let resolvedLabel else {
            return
        }
        print(atLevel: level, label: resolvedLabel, tag: tag, message: message, useSyslog: currentUseSyslog)
    }

    private func canLog(atLevel level: LogLevel) -> Bool {
        fastLevelStorage.load() >= level.rawValue
    }

    private func print(atLevel level: LogLevel, label: String, tag: String, message: String, useSyslog: Bool) {
        var msg = message

        if !label.isEmpty {
            // If the label is ASCII, put it after the tag, otherwise before.
            if label[label.startIndex].isASCII {
                msg = "[\(tag)] \(label): \(message)"
            } else {
                msg = "\(label) [\(tag)]: \(message)"
            }
        } else {
            msg = "[\(tag)]: \(message)"
        }

        if useSyslog {
            os_log("%{public}@", type: level.asOSLogType(), msg)
        } else {
            Swift.print(msg)
        }
    }

    public func time(_ label: String?) {
        let key = label ?? ""
        stateLock.lock()
        timers[key] = Date()
        stateLock.unlock()
    }

    public func timeLog(_ label: String?) {
        let key = label ?? ""
        stateLock.lock()
        let timer = timers[key]
        stateLock.unlock()

        if let timer {
            infoLazy(formatTimeInterval(timer.timeIntervalSinceNow))
        } else {
            warnLazy("timer \(label ?? kDefaultTimerLabel) does not exist")
        }
    }

    public func timeEnd(_ label: String?) {
        timeLog(label)
        let key = label ?? ""
        stateLock.lock()
        timers.removeValue(forKey: key)
        timers.removeValue(forKey: label ?? kDefaultTimerLabel)
        stateLock.unlock()
    }
}

extension Logger {
    func consoleMethodName(for level: LogLevel) -> String? {
        switch level {
        case .error:
            return "error"
        case .warn:
            return "warn"
        case .info:
            return "info"
        case .debug:
            return "debug"
        case .silent:
            return nil
        }
    }

    private func utf8SequenceLength(_ lead: UInt8) -> Int {
        if (lead & 0x80) == 0 {
            return 1
        }
        if (lead & 0xE0) == 0xC0 {
            return 2
        }
        if (lead & 0xF0) == 0xE0 {
            return 3
        }
        if (lead & 0xF8) == 0xF0 {
            return 4
        }
        return 0
    }

    func capWebViewLogPayload(_ payload: String) -> String {
        let maxPayloadBytes = Logger.maxWebViewLogPayloadChars
        if payload.utf8.count <= maxPayloadBytes {
            return payload
        }

        let suffix = "..."
        let payloadBytes = Array(payload.utf8.prefix(maxPayloadBytes))
        var end = maxPayloadBytes
        while end > 0 && (payloadBytes[end - 1] & 0xC0) == 0x80 {
            end -= 1
        }
        while end > 0 {
            let leadIndex = end - 1
            let lead = payloadBytes[leadIndex]
            let seqLength = utf8SequenceLength(lead)
            if seqLength == 0 {
                end -= 1
                continue
            }
            if leadIndex + seqLength <= maxPayloadBytes {
                end = leadIndex + seqLength
                break
            }
            end -= 1
        }

        return String(decoding: payloadBytes[0..<end], as: UTF8.self) + suffix
    }

    func buildWebViewLogEntry(level: LogLevel, label: String, tag: String, message: String) -> (level: String, message: String)? {
        guard let consoleMethod = consoleMethodName(for: level) else {
            return nil
        }

        let payload = capWebViewLogPayload("\(label) \(tag) : \(message)")
        return (level: consoleMethod, message: payload)
    }

    static func encodeJSLogEventJSON(level: String, message: String) -> String? {
        let object: [String: Any] = [
            "detail": [
                "level": level,
                "message": message
            ]
        ]
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: []),
              let json = String(data: data, encoding: .utf8) else {
            return nil
        }
        return json
            .replacingOccurrences(of: "\u{2028}", with: "\\u2028")
            .replacingOccurrences(of: "\u{2029}", with: "\\u2029")
    }

    fileprivate func formatTimeInterval(_ interval: TimeInterval) -> String {
        let int = Int(interval)
        let millis = Int(((1 + interval.remainder(dividingBy: 1)) * 1000).rounded())
        let seconds = int % 60
        let minutes = (int / 60) % 60
        let hours = (int / 3600)

        if seconds < 1 {
            return "\(millis)ms"
        }

        if minutes < 1 {
            return "\(seconds).\(String(format: "%0.3d", millis))s"
        }

        if hours < 1 {
            return "\(minutes):\(String(format: "%0.2d", seconds)).\(String(format: "%0.3d", millis)) (min:sec.ms)"
        }

        return "\(hours):\(String(format: "%0.2d", minutes)):\(String(format: "%0.2d", seconds)) (hr:min:sec)"
    }

    public func trace() {
        infoLazy(String(format: "%@", Thread.callStackSymbols))
    }
}

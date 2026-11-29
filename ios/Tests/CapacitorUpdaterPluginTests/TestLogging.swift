@testable import CapacitorUpdaterPlugin

extension Logger {
    /// Logger for tests: errors only. Info and debug lines are written synchronously to the test runner's
    /// stdout/stderr, and xcodebuild drains that pipe. On a busy CI runner xcodebuild reads it late, the pipe
    /// fills, and the test thread blocks inside a log call (a core-b test stalled 17 s and 27 s this way).
    static func quietForTests(_ tag: String = "TestLogger") -> Logger {
        Logger(withTag: tag, options: Logger.Options(level: .error))
    }
}

extension CapacitorUpdaterPlugin {
    /// Plugins built in tests have no bridge, so their default logger logs every info line. Keep it to errors.
    func useQuietTestLogger() {
        logger = Logger.quietForTests("✨  CapgoUpdater")
    }
}

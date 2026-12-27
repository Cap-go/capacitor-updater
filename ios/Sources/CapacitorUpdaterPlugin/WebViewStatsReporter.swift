import Capacitor
import Foundation

final class WebViewStatsReporter {
    func reportWebViewContentProcessTerminated(using plugin: CapacitorUpdaterPlugin) {
        plugin.engineOp(
            "reportWebViewStats",
            [
                "action": Self.statsAction(for: "web_content_process_terminated"),
                "metadata": Self.buildMetadata([
                    "type": "web_content_process_terminated",
                    "message": "WKWebView content process terminated",
                    "source": "ios_wknavigation_delegate"
                ])
            ]
        )
    }

    static func statsAction(for type: String) -> String {
        switch type {
        case "unhandled_rejection":
            return "webview_unhandled_rejection"
        case "resource_error":
            return "webview_resource_error"
        case "security_policy_violation":
            return "webview_security_policy_violation"
        case "webview_unclean_restart":
            return "webview_unclean_restart"
        case "render_process_gone":
            return "webview_render_process_gone"
        case "web_content_process_terminated":
            return "webview_content_process_terminated"
        case "webview_dom_content_loaded":
            return "webview_dom_content_loaded"
        case "webview_page_loaded":
            return "webview_page_loaded"
        case "javascript_error":
            return "webview_javascript_error"
        default:
            return "webview_javascript_error"
        }
    }

    static func buildMetadata(_ values: [String: String?]) -> [String: String] {
        var metadata: [String: String] = [:]
        put(&metadata, key: "error_type", value: payloadValue(values, "type") ?? "javascript_error", maxLength: 64)
        put(&metadata, key: "message", value: payloadValue(values, "message"), maxLength: 1_024)
        put(&metadata, key: "source", value: sanitizeUrl(payloadValue(values, "source")), maxLength: 512)
        put(&metadata, key: "line", value: payloadValue(values, "line"), maxLength: 32)
        put(&metadata, key: "column", value: payloadValue(values, "column"), maxLength: 32)
        put(&metadata, key: "stack", value: payloadValue(values, "stack"), maxLength: 2_048)
        put(&metadata, key: "tag_name", value: payloadValue(values, "tag_name"), maxLength: 64)
        put(&metadata, key: "href", value: sanitizeUrl(payloadValue(values, "href")), maxLength: 512)
        put(&metadata, key: "user_agent", value: payloadValue(values, "user_agent"), maxLength: 256)
        put(&metadata, key: "session_id", value: payloadValue(values, "session_id"), maxLength: 128)
        put(&metadata, key: "duration_ms", value: payloadValue(values, "duration_ms"), maxLength: 32)
        put(&metadata, key: "page_started_at", value: payloadValue(values, "page_started_at"), maxLength: 64)
        put(&metadata, key: "previous_session_id", value: payloadValue(values, "previous_session_id"), maxLength: 128)
        put(&metadata, key: "previous_href", value: sanitizeUrl(payloadValue(values, "previous_href")), maxLength: 512)
        put(&metadata, key: "previous_started_at", value: payloadValue(values, "previous_started_at"), maxLength: 64)
        put(&metadata, key: "previous_updated_at", value: payloadValue(values, "previous_updated_at"), maxLength: 64)
        return metadata
    }

    private static func payloadValue(_ values: [String: String?], _ key: String) -> String? {
        guard let value = values[key] else {
            return nil
        }
        return value
    }

    static func sanitizeUrl(_ value: String?) -> String? {
        guard let value = value, !value.isEmpty else {
            return value
        }

        if var components = URLComponents(string: value), components.scheme != nil, components.host != nil {
            components.user = nil
            components.password = nil
            components.query = nil
            components.fragment = nil
            components.path = sanitizeUrlPath(components.path)
            return components.string ?? stripUrlQueryAndFragment(value)
        }

        return stripUrlQueryAndFragment(value)
    }

    private static func sanitizeUrlPath(_ path: String) -> String {
        guard !path.isEmpty else {
            return path
        }

        return path
            .split(separator: "/", omittingEmptySubsequences: false)
            .map { isSensitiveUrlPathSegment(String($0)) ? "redacted" : String($0) }
            .joined(separator: "/")
    }

    private static func isSensitiveUrlPathSegment(_ segment: String) -> Bool {
        segment.range(of: #"^[0-9]{6,}$"#, options: .regularExpression) != nil ||
            segment.range(of: #"^[0-9a-fA-F]{16,}$"#, options: .regularExpression) != nil ||
            segment.range(
                of: #"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"#,
                options: .regularExpression
            ) != nil
    }

    private static func stripUrlQueryAndFragment(_ value: String) -> String {
        let queryIndex = value.firstIndex(of: "?")
        let fragmentIndex = value.firstIndex(of: "#")
        let endIndexes = [queryIndex, fragmentIndex].compactMap { $0 }
        guard let endIndex = endIndexes.min() else {
            return value
        }
        return String(value[..<endIndex])
    }

    private static func put(_ metadata: inout [String: String], key: String, value: String?, maxLength: Int) {
        guard let value = value, !value.isEmpty else {
            return
        }
        metadata[key] = String(value.prefix(maxLength))
    }
}

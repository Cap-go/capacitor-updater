//! Update policy decisions: auto-update modes, direct-update rules, launch
//! notifications and default-channel resets. Pure functions, no I/O.

pub const AUTO_UPDATE_OFF: &str = "off";
pub const AUTO_UPDATE_BACKGROUND: &str = "atBackground";
pub const AUTO_UPDATE_INSTALL: &str = "atInstall";
pub const AUTO_UPDATE_LAUNCH: &str = "onLaunch";
pub const AUTO_UPDATE_ALWAYS: &str = "always";
pub const AUTO_UPDATE_ONLY_DOWNLOAD: &str = "onlyDownload";

/// Direct update mode string used when no direct update applies.
pub const DIRECT_UPDATE_DISABLED: &str = "false";

pub const SHAKE_GESTURE_SHAKE: &str = "shake";
pub const SHAKE_GESTURE_THREE_FINGER_PINCH: &str = "threeFingerPinch";

/// Minimum periodic check delay, in seconds, when periodic checks are enabled.
pub const MIN_PERIOD_CHECK_DELAY_SECONDS: i64 = 600;

/// `0` (or negative) disables periodic checks; anything else is clamped to 10 minutes.
pub fn normalized_period_check_delay_seconds(seconds: i64) -> i64 {
    if seconds <= 0 {
        0
    } else {
        seconds.max(MIN_PERIOD_CHECK_DELAY_SECONDS)
    }
}

/// Normalizes the `autoUpdate` config value (legacy booleans included).
pub fn normalized_auto_update_mode(value: Option<&str>) -> &'static str {
    match value {
        Some("false") | Some(AUTO_UPDATE_OFF) => AUTO_UPDATE_OFF,
        Some(AUTO_UPDATE_INSTALL) => AUTO_UPDATE_INSTALL,
        Some(AUTO_UPDATE_LAUNCH) => AUTO_UPDATE_LAUNCH,
        Some(AUTO_UPDATE_ALWAYS) => AUTO_UPDATE_ALWAYS,
        Some(AUTO_UPDATE_ONLY_DOWNLOAD) => AUTO_UPDATE_ONLY_DOWNLOAD,
        _ => AUTO_UPDATE_BACKGROUND,
    }
}

pub fn is_auto_update_mode_enabled(mode: &str) -> bool {
    mode != AUTO_UPDATE_OFF
}

pub fn should_auto_update_mode_set_next_bundle(mode: &str) -> bool {
    is_auto_update_mode_enabled(mode) && mode != AUTO_UPDATE_ONLY_DOWNLOAD
}

pub fn direct_update_mode_for_auto_update_mode(mode: &str) -> &'static str {
    match mode {
        AUTO_UPDATE_INSTALL => AUTO_UPDATE_INSTALL,
        AUTO_UPDATE_LAUNCH => AUTO_UPDATE_LAUNCH,
        AUTO_UPDATE_ALWAYS => AUTO_UPDATE_ALWAYS,
        _ => DIRECT_UPDATE_DISABLED,
    }
}

/// Maps the legacy `directUpdate` config value to an `autoUpdate` mode.
pub fn auto_update_mode_for_legacy_direct_update_mode(direct_update_mode: &str) -> &'static str {
    match direct_update_mode {
        AUTO_UPDATE_INSTALL => AUTO_UPDATE_INSTALL,
        AUTO_UPDATE_LAUNCH => AUTO_UPDATE_LAUNCH,
        AUTO_UPDATE_ALWAYS => AUTO_UPDATE_ALWAYS,
        _ => AUTO_UPDATE_BACKGROUND,
    }
}

/// `onLaunch` direct updates are one-shot: consume the attempt once planned.
pub fn should_consume_on_launch_direct_update(direct_update_mode: &str, planned: bool) -> bool {
    planned && direct_update_mode == AUTO_UPDATE_LAUNCH
}

pub fn normalized_update_response_kind(kind: Option<&str>) -> &'static str {
    match kind {
        Some("up_to_date") => "up_to_date",
        Some("blocked") => "blocked",
        _ => "failed",
    }
}

pub fn normalized_shake_menu_gesture(value: Option<&str>) -> &'static str {
    match value.map(str::trim) {
        Some(SHAKE_GESTURE_THREE_FINGER_PINCH) => SHAKE_GESTURE_THREE_FINGER_PINCH,
        _ => SHAKE_GESTURE_SHAKE,
    }
}

pub fn stats_action_for_webview_error_type(error_type: &str) -> &'static str {
    match error_type {
        "unhandled_rejection" => "webview_unhandled_rejection",
        "resource_error" => "webview_resource_error",
        "security_policy_violation" => "webview_security_policy_violation",
        "webview_unclean_restart" => "webview_unclean_restart",
        "render_process_gone" => "webview_render_process_gone",
        "web_content_process_terminated" => "webview_content_process_terminated",
        "webview_dom_content_loaded" => "webview_dom_content_loaded",
        "webview_page_loaded" => "webview_page_loaded",
        _ => "webview_javascript_error",
    }
}

/// A bundle path configured by something other than the updater (and not the
/// builtin bundle) must be reset to builtin.
pub fn should_reset_for_foreign_bundle(
    bundle_path: Option<&str>,
    is_builtin: bool,
    has_stored_bundle_info: bool,
) -> bool {
    match bundle_path {
        Some(path) if !path.trim().is_empty() => !is_builtin && !has_stored_bundle_info,
        _ => false,
    }
}

pub fn should_clear_persisted_default_channel(
    persist_default_channel_on_reinstall: bool,
    reset_when_update: bool,
    native_build_version_changed: bool,
    restored_reinstall: bool,
) -> bool {
    !persist_default_channel_on_reinstall && (restored_reinstall || (reset_when_update && native_build_version_changed))
}

/// Bound HTTP + decode workers on small devices while overlapping network I/O.
/// Eight workers per CPU, between 8 and 32; each transfer buffer is 64 KiB.
pub fn manifest_max_concurrent_files(processor_count: i64) -> i64 {
    processor_count.max(1).saturating_mul(8).clamp(8, 32)
}

/// True when `url` starts with an `https://` scheme (case-insensitive, trimmed).
pub fn is_https_url(url: &str) -> bool {
    let trimmed = url.trim();
    trimmed.len() >= 8 && trimmed.as_bytes()[..8].eq_ignore_ascii_case(b"https://")
}

/// `httpsOnly` gate for update checks, bundle downloads, redirects, and previews.
pub fn is_url_allowed_by_https_only(url: &str, https_only: bool) -> bool {
    !https_only || is_https_url(url)
}

pub fn https_only_message(url: &str) -> String {
    format!("httpsOnly is enabled and {url} is not https")
}

fn strip_build_metadata(version: &str) -> &str {
    version.split_once('+').map_or(version, |(before, _)| before)
}

fn parse_core_version_components(version: &str) -> Option<[String; 3]> {
    // Strip build metadata, then drop all whitespace (matching iOS/Android v9: " 2.0.0" -> "2.0.0").
    let without_build = strip_build_metadata(version);
    let core: String = without_build.chars().filter(|ch| !ch.is_whitespace()).collect();
    if !core.as_bytes().first().is_some_and(u8::is_ascii_digit) {
        return None;
    }
    // Cut prerelease before splitting so "1.2-rc.7" reads as 1.2.0, not 1.2.7.
    let numeric = core.split_once('-').map_or(core.as_str(), |(before, _)| before);
    let tokens: Vec<&str> = numeric.split('.').collect();
    let mut parts = [String::from("0"), String::from("0"), String::from("0")];
    for (slot, token) in parts.iter_mut().zip(tokens.iter().take(3)) {
        let digits_len = token.bytes().take_while(u8::is_ascii_digit).count();
        if digits_len > 0 {
            let trimmed = token[..digits_len].trim_start_matches('0');
            *slot = if trimmed.is_empty() {
                "0".to_string()
            } else {
                trimmed.to_string()
            };
        }
    }
    Some(parts)
}

/// Compares major.minor.patch numerically without integer-width limits.
/// Returns `None` when either version core is not parseable (non-numeric start).
pub fn compare_core_version_strings(bundle_version: &str, native_version: &str) -> Option<std::cmp::Ordering> {
    let left = parse_core_version_components(bundle_version)?;
    let right = parse_core_version_components(native_version)?;
    for (a, b) in left.iter().zip(right.iter()) {
        let cmp = a.len().cmp(&b.len()).then_with(|| a.as_bytes().cmp(b.as_bytes()));
        if cmp != std::cmp::Ordering::Equal {
            return Some(cmp);
        }
    }
    Some(std::cmp::Ordering::Equal)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn period_delay() {
        assert_eq!(normalized_period_check_delay_seconds(-1), 0);
        assert_eq!(normalized_period_check_delay_seconds(1), 600);
        assert_eq!(normalized_period_check_delay_seconds(3600), 3600);
    }

    #[test]
    fn concurrency_never_overflows() {
        assert_eq!(manifest_max_concurrent_files(i64::MAX / 2), 32);
    }
}

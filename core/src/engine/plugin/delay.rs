//! Delay conditions (`setMultiDelay`): pending installs wait until every stored
//! condition is gone. Conditions are re-evaluated at launch (kill), background
//! and foreground.

use serde_json::{json, Value};

use super::keys;
use crate::engine::Engine;
use crate::host::HostLog;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DelaySource {
    Killed,
    Background,
    Foreground,
}

impl DelaySource {
    fn name(self) -> &'static str {
        match self {
            DelaySource::Killed => "KILLED",
            DelaySource::Background => "BACKGROUND",
            DelaySource::Foreground => "FOREGROUND",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DelayCondition {
    pub kind: String,
    pub value: Option<String>,
}

impl DelayCondition {
    fn to_json(&self) -> Value {
        match &self.value {
            Some(value) => json!({ "kind": self.kind, "value": value }),
            None => json!({ "kind": self.kind }),
        }
    }
}

const KINDS: [&str; 4] = ["background", "kill", "date", "nativeVersion"];

/// Parses stored conditions, dropping malformed entries and unknown kinds.
pub fn parse_delay_conditions(raw: &str, log: &mut dyn FnMut(String)) -> Vec<DelayCondition> {
    let parsed: Value = match serde_json::from_str(raw) {
        Ok(value) => value,
        Err(error) => {
            log(format!("Failed to parse delay conditions: {error}"));
            return Vec::new();
        }
    };
    let Some(items) = parsed.as_array() else {
        log("Failed to parse delay conditions: not an array".into());
        return Vec::new();
    };
    let mut conditions = Vec::new();
    for (index, item) in items.iter().enumerate() {
        let Some(object) = item.as_object() else {
            continue;
        };
        let Some(kind) = object.get("kind").and_then(Value::as_str) else {
            log(format!("Delay condition missing kind at index {index}"));
            continue;
        };
        if !KINDS.contains(&kind) {
            log(format!("Unknown delay condition kind '{kind}' at index {index}"));
            continue;
        }
        let value = match object.get("value") {
            Some(Value::String(value)) => Some(value.clone()),
            Some(Value::Number(number)) => Some(number.to_string()),
            _ => None,
        };
        conditions.push(DelayCondition {
            kind: kind.to_string(),
            value,
        });
    }
    conditions
}

/// `true` when `now_ms` is past the ISO 8601 `value` (offsets honoured, local
/// time when none). `None` when unparseable.
pub fn is_date_passed(value: &str, now_ms: i64) -> Option<bool> {
    parse_iso8601_ms(value).map(|deadline| now_ms > deadline)
}

fn digits(text: &str) -> Option<i64> {
    (!text.is_empty() && text.bytes().all(|byte| byte.is_ascii_digit()))
        .then(|| text.parse().ok())
        .flatten()
}

/// `yyyy-MM-ddTHH:mm:ss[.SSS][Z|±HH:mm|±HHmm|±HH]`.
pub fn parse_iso8601_ms(value: &str) -> Option<i64> {
    let value = value.trim();
    // Fixed byte offsets below: only ASCII can be sliced safely.
    if !value.is_ascii() || value.len() < 19 || value.as_bytes()[10] != b'T' {
        return None;
    }
    let (date, rest) = value.split_at(10);
    let rest = &rest[1..];
    let mut date_parts = date.split('-');
    let year = digits(date_parts.next()?)?;
    let month = digits(date_parts.next()?)?;
    let day = digits(date_parts.next()?)?;
    // Strict, like both previous plugins (non-lenient date formatters): no 2025-02-31.
    if date_parts.next().is_some() || !(1..=12).contains(&month) || !(1..=days_in_month(year, month)).contains(&day) {
        return None;
    }
    let time = &rest[..8];
    let mut time_parts = time.split(':');
    let hour = digits(time_parts.next()?)?;
    let minute = digits(time_parts.next()?)?;
    let second = digits(time_parts.next()?)?;
    if hour > 23 || minute > 59 || second > 60 {
        return None;
    }
    let mut tail = &rest[8..];
    let mut millis = 0;
    if let Some(fraction) = tail.strip_prefix('.') {
        let end = fraction
            .find(|character: char| !character.is_ascii_digit())
            .unwrap_or(fraction.len());
        if end == 0 {
            return None;
        }
        let padded = format!("{:0<3}", &fraction[..end.min(3)]);
        millis = padded.parse::<i64>().ok()?;
        tail = &fraction[end..];
    }
    let offset_minutes = match tail {
        "" => None,
        "Z" | "z" => Some(0),
        _ => {
            let sign = match tail.as_bytes()[0] {
                b'+' => 1,
                b'-' => -1,
                _ => return None,
            };
            let body = tail[1..].replace(':', "");
            let (hours, minutes) = match body.len() {
                2 => (digits(&body)?, 0),
                4 => (digits(&body[..2])?, digits(&body[2..])?),
                _ => return None,
            };
            Some(sign * (hours * 60 + minutes))
        }
    };
    let days = days_from_civil(year, month, day);
    let seconds = days * 86_400 + hour * 3600 + minute * 60 + second;
    let utc_seconds = match offset_minutes {
        Some(offset) => seconds - offset * 60,
        None => local_to_utc_seconds(seconds, local_offset_seconds),
    };
    Some(utc_seconds * 1000 + millis)
}

fn days_in_month(year: i64, month: i64) -> i64 {
    match month {
        2 if year % 4 == 0 && (year % 100 != 0 || year % 400 == 0) => 29,
        2 => 28,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// UTC seconds of a local wall-clock time (`local` counts the wall-clock fields as
/// if they were UTC). `offset_at(utc)` is the zone offset at an instant: the offset
/// is looked up again at the first estimate, so a DST change between the pseudo-UTC
/// instant and the real one (a transition day) is honoured.
fn local_to_utc_seconds(local: i64, offset_at: impl Fn(i64) -> i64) -> i64 {
    let estimate = local - offset_at(local);
    local - offset_at(estimate)
}

/// Days since 1970-01-01 (proleptic Gregorian).
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = if year >= 0 { year } else { year - 399 } / 400;
    let yoe = year - era * 400;
    let month_index = (month + 9) % 12;
    let doy = (153 * month_index + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Local UTC offset (seconds) at the instant `utc_seconds`.
fn local_offset_seconds(utc_seconds: i64) -> i64 {
    #[cfg(unix)]
    unsafe {
        let time = utc_seconds as libc::time_t;
        let mut tm: libc::tm = std::mem::zeroed();
        if libc::localtime_r(&time, &mut tm).is_null() {
            return 0;
        }
        tm.tm_gmtoff as i64
    }
    #[cfg(not(unix))]
    {
        let _ = utc_seconds;
        0
    }
}

/// Native version comparison (numeric components, then pre-release < release).
#[derive(Debug, Clone)]
pub struct NativeVersion {
    numbers: Vec<u64>,
    prerelease: Option<String>,
}

impl NativeVersion {
    pub fn parse(value: &str) -> Option<Self> {
        let value: String = value.chars().filter(|character| !character.is_whitespace()).collect();
        let value = value.strip_prefix('v').unwrap_or(&value);
        if !value.starts_with(|character: char| character.is_ascii_digit()) {
            return None;
        }
        let core = value.split('+').next().unwrap_or_default();
        let (numbers_part, prerelease) =
            match core.find(|character: char| !character.is_ascii_digit() && character != '.') {
                Some(index) => {
                    let suffix = core[index..].trim_start_matches(['-', '.']);
                    (
                        &core[..index],
                        (!suffix.is_empty()).then(|| suffix.to_ascii_lowercase()),
                    )
                }
                None => (core, None),
            };
        let mut numbers: Vec<u64> = numbers_part
            .split('.')
            .filter(|part| !part.is_empty())
            .map(|part| part.parse().unwrap_or(u64::MAX))
            .collect();
        while numbers.last() == Some(&0) {
            numbers.pop();
        }
        Some(Self { numbers, prerelease })
    }
}

// Equality follows the ordering (`beta.02` == `beta.2`).
impl PartialEq for NativeVersion {
    fn eq(&self, other: &Self) -> bool {
        self.cmp(other) == std::cmp::Ordering::Equal
    }
}

impl Eq for NativeVersion {}

impl PartialOrd for NativeVersion {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

impl Ord for NativeVersion {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        use std::cmp::Ordering;
        let length = self.numbers.len().max(other.numbers.len());
        for index in 0..length {
            let left = self.numbers.get(index).copied().unwrap_or(0);
            let right = other.numbers.get(index).copied().unwrap_or(0);
            match left.cmp(&right) {
                Ordering::Equal => {}
                ordering => return ordering,
            }
        }
        match (&self.prerelease, &other.prerelease) {
            (None, None) => Ordering::Equal,
            (None, Some(_)) => Ordering::Greater,
            (Some(_), None) => Ordering::Less,
            (Some(left), Some(right)) => compare_prerelease(left, right),
        }
    }
}

/// SemVer precedence: dot-separated identifiers compared in order, numeric ones
/// numerically (`beta.2` < `beta.10`) and below alphanumeric ones; a shorter
/// list of equal identifiers comes first.
fn compare_prerelease(left: &str, right: &str) -> std::cmp::Ordering {
    use std::cmp::Ordering;
    fn numeric(identifier: &str) -> Option<&str> {
        (!identifier.is_empty() && identifier.bytes().all(|byte| byte.is_ascii_digit()))
            .then(|| identifier.trim_start_matches('0'))
    }
    let mut left_parts = left.split('.');
    let mut right_parts = right.split('.');
    loop {
        let ordering = match (left_parts.next(), right_parts.next()) {
            (None, None) => return Ordering::Equal,
            (None, Some(_)) => return Ordering::Less,
            (Some(_), None) => return Ordering::Greater,
            (Some(a), Some(b)) => match (numeric(a), numeric(b)) {
                // Arbitrary length: compare digit strings without leading zeros.
                (Some(a), Some(b)) => a.len().cmp(&b.len()).then_with(|| a.cmp(b)),
                (Some(_), None) => Ordering::Less,
                (None, Some(_)) => Ordering::Greater,
                (None, None) => a.cmp(b),
            },
        };
        if ordering != Ordering::Equal {
            return ordering;
        }
    }
}

impl Engine {
    pub(crate) fn delay_conditions(&self) -> Vec<DelayCondition> {
        let raw = self.kv_text(keys::DELAY_CONDITIONS).unwrap_or_else(|| "[]".into());
        parse_delay_conditions(&raw, &mut |message| self.host.warn(message))
    }

    pub(crate) fn has_delay_conditions(&self) -> bool {
        !self.delay_conditions().is_empty()
    }

    /// Stores conditions; `background` without a value means "0 ms".
    pub(crate) fn set_multi_delay(&self, conditions: &[Value], condition_mode: Option<&str>) -> bool {
        let mode = match condition_mode {
            Some("or") => "or",
            Some("and") | None => "and",
            Some(other) => {
                self.host
                    .warn(format!("Invalid delay conditionMode '{other}', defaulting to 'and'"));
                "and"
            }
        };
        let normalized: Vec<Value> = conditions
            .iter()
            .map(|condition| {
                let mut condition = condition.clone();
                if let Some(object) = condition.as_object_mut() {
                    let is_background = object.get("kind").and_then(Value::as_str) == Some("background");
                    let empty = object
                        .get("value")
                        .is_none_or(|value| value.as_str().is_some_and(str::is_empty) || value.is_null());
                    if is_background && empty {
                        object.insert("value".into(), json!("0"));
                    }
                }
                condition
            })
            .collect();
        self.kv_write(keys::DELAY_CONDITIONS, Some(&Value::Array(normalized).to_string()));
        self.kv_write(keys::DELAY_CONDITION_MODE, Some(mode));
        self.host.info("Delay update saved");
        true
    }

    pub(crate) fn cancel_delay(&self, source: &str) -> bool {
        self.kv_write(keys::DELAY_CONDITIONS, None);
        self.kv_write(keys::DELAY_CONDITION_MODE, None);
        self.host.info(format!("All delays canceled from {source}"));
        true
    }

    fn is_or_condition_mode(&self) -> bool {
        self.kv_text(keys::DELAY_CONDITION_MODE).as_deref() == Some("or")
    }

    pub(crate) fn set_background_timestamp(&self, timestamp: i64) {
        self.kv_write(keys::BACKGROUND_TIMESTAMP, Some(&timestamp.to_string()));
    }

    pub(crate) fn unset_background_timestamp(&self) {
        self.kv_write(keys::BACKGROUND_TIMESTAMP, None);
    }

    fn background_timestamp(&self) -> i64 {
        self.kv_text(keys::BACKGROUND_TIMESTAMP)
            .and_then(|value| value.trim().parse().ok())
            .unwrap_or(0)
    }

    /// Evaluates delay conditions against `source` in AND or OR mode.
    pub(crate) fn check_cancel_delay(&self, source: DelaySource) {
        self.check_cancel_delay_at(source, super::now_ms());
    }

    pub(crate) fn check_cancel_delay_at(&self, source: DelaySource, now: i64) {
        let conditions = self.delay_conditions();
        if conditions.is_empty() {
            return;
        }
        let use_or_mode = self.is_or_condition_mode();
        let conditions_len = conditions.len();
        let native = NativeVersion::parse(&self.plugin_config().native_version);
        let mut kept = Vec::new();
        let mut any_met = false;
        for (index, condition) in conditions.into_iter().enumerate() {
            let value = condition.value.clone().unwrap_or_default();
            let (met, keep) = match condition.kind.as_str() {
                "background" => {
                    if source == DelaySource::Foreground {
                        let trimmed = value.trim();
                        let parsed = if trimmed.is_empty() {
                            Some(0)
                        } else {
                            trimmed.parse::<i64>().ok().filter(|&v| v >= 0)
                        };
                        match parsed {
                            None => {
                                self.host.warn(format!(
                                    "Background condition (value: {value}) had an invalid value at index {index}. We will likely remove it."
                                ));
                                (false, false)
                            }
                            Some(limit) => {
                                let backgrounded_at = self.background_timestamp();
                                if backgrounded_at <= 0 {
                                    (false, true)
                                } else {
                                    let delta = (now - backgrounded_at).max(0);
                                    let met = delta > limit;
                                    (met, !met)
                                }
                            }
                        }
                    } else {
                        (false, true)
                    }
                }
                "kill" => {
                    if source == DelaySource::Killed {
                        (true, false)
                    } else {
                        (false, true)
                    }
                }
                "date" => {
                    if value.is_empty() {
                        self.host.error(format!(
                            "Date delay (value: {value}) condition removed due to empty value at index {index}"
                        ));
                        (false, false)
                    } else {
                        match is_date_passed(&value, now) {
                            Some(passed) => (passed, !passed),
                            None => {
                                self.host.error(format!(
                                    "Date delay (value: {value}) condition removed due to parsing issue at index {index}"
                                ));
                                (false, false)
                            }
                        }
                    }
                }
                "nativeVersion" => {
                    if value.trim().is_empty() {
                        self.host.error(format!(
                            "Native version delay (value: {value}) condition removed due to empty value at index {index}"
                        ));
                        (false, false)
                    } else {
                        match (NativeVersion::parse(&value), &native) {
                            (Some(limit), Some(current)) => {
                                let met = current >= &limit;
                                (met, !met)
                            }
                            _ => {
                                self.host.error(format!(
                                    "Native version delay (value: {value}) condition removed due to parsing issue at index {index}"
                                ));
                                (false, false)
                            }
                        }
                    }
                }
                _ => {
                    self.host.error(format!(
                        "Unknown delay condition kind: {} at index {index}",
                        condition.kind
                    ));
                    (false, false)
                }
            };
            if !use_or_mode {
                self.host.info(format!(
                    "{} delay (value: {value}) {} at index {index} (source: {})",
                    condition.kind,
                    if keep { "kept" } else { "removed" },
                    source.name()
                ));
            }
            if met {
                any_met = true;
            }
            if keep {
                kept.push(condition);
            }
        }
        if use_or_mode {
            if any_met {
                self.host.info(format!(
                    "Delay condition met in OR mode (source: {}), canceling delay",
                    source.name()
                ));
                self.cancel_delay("checkCancelDelay");
            } else if kept.is_empty() {
                self.cancel_delay("checkCancelDelay");
            } else if kept.len() != conditions_len {
                let stored: Vec<Value> = kept.iter().map(DelayCondition::to_json).collect();
                self.kv_write(keys::DELAY_CONDITIONS, Some(&Value::Array(stored).to_string()));
            }
            return;
        }
        if kept.is_empty() {
            self.cancel_delay("checkCancelDelay");
        } else {
            let stored: Vec<Value> = kept.iter().map(DelayCondition::to_json).collect();
            self.kv_write(keys::DELAY_CONDITIONS, Some(&Value::Array(stored).to_string()));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn iso_dates() {
        assert_eq!(parse_iso8601_ms("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(parse_iso8601_ms("1970-01-01T00:00:01.5Z"), Some(1500));
        assert_eq!(parse_iso8601_ms("1970-01-01T01:00:00+01:00"), Some(0));
        assert_eq!(parse_iso8601_ms("1970-01-01T01:00:00+0100"), Some(0));
        assert_eq!(parse_iso8601_ms("1970-01-01T01:00:00+01"), Some(0));
        assert_eq!(parse_iso8601_ms("2024-02-29T12:00:00.000Z"), Some(1_709_208_000_000));
        assert_eq!(parse_iso8601_ms("not a date"), None);
        assert_eq!(parse_iso8601_ms("2024-13-01T00:00:00Z"), None);
        assert_eq!(parse_iso8601_ms("2024-01-01T00:00:0\u{e9}"), None);
        assert_eq!(parse_iso8601_ms("2024-01-01T00:00:00+1\u{e9}1"), None);
        assert_eq!(parse_iso8601_ms("2025-02-29T00:00:00Z"), None);
        assert_eq!(parse_iso8601_ms("2025-02-31T00:00:00Z"), None);
        assert_eq!(parse_iso8601_ms("2025-04-31T00:00:00Z"), None);
        assert_eq!(parse_iso8601_ms("1900-02-29T00:00:00Z"), None);
        assert!(parse_iso8601_ms("2000-02-29T00:00:00Z").is_some());
    }

    /// America/Los_Angeles on 2025-03-09: PDT (-07) from 10:00 UTC, PST (-08) before.
    #[test]
    fn zone_less_dates_use_the_offset_of_their_own_instant() {
        let dst_start = parse_iso8601_ms("2025-03-09T10:00:00Z").unwrap() / 1000;
        let los_angeles = |utc: i64| if utc >= dst_start { -7 * 3600 } else { -8 * 3600 };
        let local = parse_iso8601_ms("2025-03-09T03:30:00Z").unwrap() / 1000;
        assert_eq!(
            local_to_utc_seconds(local, los_angeles),
            parse_iso8601_ms("2025-03-09T03:30:00-07:00").unwrap() / 1000
        );
        let local = parse_iso8601_ms("2025-03-08T23:00:00Z").unwrap() / 1000;
        assert_eq!(
            local_to_utc_seconds(local, los_angeles),
            parse_iso8601_ms("2025-03-08T23:00:00-08:00").unwrap() / 1000
        );
    }

    #[test]
    fn native_versions() {
        let v = |value: &str| NativeVersion::parse(value).unwrap();
        assert!(v("1.2.3") < v("1.10.0"));
        assert!(v("2.0.0-beta.1") < v("2.0.0"));
        assert_eq!(v("1.2"), v("1.2.0"));
        assert!(v("1.0.0-beta.2") < v("1.0.0-beta.10"));
        assert!(v("1.0.0-alpha") < v("1.0.0-alpha.1"));
        assert!(v("1.0.0-alpha.1") < v("1.0.0-alpha.beta"));
        assert!(v("1.0.0-beta.11") < v("1.0.0-rc.1"));
        assert_eq!(v("1.0.0-beta.02"), v("1.0.0-beta.2"));
        assert!(NativeVersion::parse("abc").is_none());
    }

    #[test]
    fn parse_skips_invalid_entries() {
        let mut logs = Vec::new();
        let parsed = parse_delay_conditions(
            r#"[{"kind":"background","value":"10"},{"value":"x"},{"kind":"nope"},3,{"kind":"kill"}]"#,
            &mut |message| logs.push(message),
        );
        assert_eq!(parsed.len(), 2);
        assert_eq!(logs.len(), 2);
        assert!(parse_delay_conditions("{", &mut |_| {}).is_empty());
    }

    /// The `localtime_r` call (also run under Miri).
    #[test]
    fn local_offset_is_within_a_day() {
        for instant in [0, 1_700_000_000, -86_400] {
            assert!(local_offset_seconds(instant).abs() < 86_400);
        }
    }
}

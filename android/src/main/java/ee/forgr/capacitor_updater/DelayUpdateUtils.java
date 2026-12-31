package ee.forgr.capacitor_updater;

import android.content.SharedPreferences;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class DelayUpdateUtils {

    private final Logger logger;

    public static final String DELAY_CONDITION_PREFERENCES = "DELAY_CONDITION_PREFERENCES_CAPGO";
    public static final String DELAY_CONDITION_MODE_PREFERENCES = "DELAY_CONDITION_MODE_PREFERENCES_CAPGO";
    public static final String DELAY_CONDITION_MODE_AND = "and";
    public static final String DELAY_CONDITION_MODE_OR = "or";
    public static final String BACKGROUND_TIMESTAMP_KEY = "BACKGROUND_TIMESTAMP_KEY_CAPGO";

    private final SharedPreferences prefs;
    private final SharedPreferences.Editor editor;
    private final Version currentVersionNative;

    public DelayUpdateUtils(SharedPreferences prefs, SharedPreferences.Editor editor, Version currentVersionNative, Logger logger) {
        this.prefs = prefs;
        this.editor = editor;
        this.currentVersionNative = currentVersionNative;
        this.logger = logger;
    }

    public enum CancelDelaySource {
        KILLED,
        BACKGROUND,
        FOREGROUND
    }

    private SharedPreferences.Editor editPrefs() {
        if (this.prefs != null) {
            final SharedPreferences.Editor freshEditor = this.prefs.edit();
            if (freshEditor != null) {
                return freshEditor;
            }
        }
        return this.editor;
    }

    public void checkCancelDelay(CancelDelaySource source) {
        final boolean synchronous = source == CancelDelaySource.KILLED;
        String delayUpdatePreferences = prefs.getString(DELAY_CONDITION_PREFERENCES, "[]");
        ArrayList<DelayCondition> delayConditionList = parseDelayConditions(delayUpdatePreferences);
        if (delayConditionList.isEmpty()) {
            return;
        }

        final boolean useOrMode = isOrConditionMode();
        ArrayList<DelayCondition> delayConditionListToKeep = new ArrayList<>(delayConditionList.size());
        int index = 0;
        boolean anyConditionMet = false;

        for (DelayCondition condition : delayConditionList) {
            ConditionCheckResult result = evaluateCondition(condition, source, index);
            if (result.met) {
                anyConditionMet = true;
                if (!useOrMode) {
                    logger.info(result.logMessage);
                }
            } else if (!useOrMode) {
                if (result.keep) {
                    delayConditionListToKeep.add(condition);
                }
                if (result.logMessage != null) {
                    if (result.error) {
                        logger.error(result.logMessage);
                    } else {
                        logger.info(result.logMessage);
                    }
                }
            } else if (result.keep) {
                delayConditionListToKeep.add(condition);
            }
            index++;
        }

        if (useOrMode) {
            if (anyConditionMet || delayConditionListToKeep.isEmpty()) {
                logger.info("Delay condition met in OR mode (source: " + source + "), canceling delay");
                this.cancelDelay("checkCancelDelay", synchronous);
            } else if (delayConditionListToKeep.size() != delayConditionList.size()) {
                this.setMultiDelay(convertDelayConditionsToJson(delayConditionListToKeep), synchronous);
            }
            return;
        }

        if (delayConditionListToKeep.isEmpty()) {
            this.cancelDelay("checkCancelDelay", synchronous);
        } else if (delayConditionListToKeep.size() != delayConditionList.size()) {
            this.setMultiDelay(convertDelayConditionsToJson(delayConditionListToKeep), synchronous);
        }
    }

    private static final class ConditionCheckResult {

        final boolean met;
        final boolean keep;
        final boolean error;
        final String logMessage;

        ConditionCheckResult(boolean met, boolean keep, boolean error, String logMessage) {
            this.met = met;
            this.keep = keep;
            this.error = error;
            this.logMessage = logMessage;
        }
    }

    private ConditionCheckResult evaluateCondition(DelayCondition condition, CancelDelaySource source, int index) {
        DelayUntilNext kind = condition.getKind();
        String value = condition.getValue();
        switch (kind) {
            case background:
                if (source == CancelDelaySource.FOREGROUND) {
                    long longValue = 0L;
                    try {
                        longValue = Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        return new ConditionCheckResult(
                            false,
                            false,
                            true,
                            "Background condition (value: " +
                                value +
                                ") had an invalid value at index " +
                                index +
                                ". We will likely remove it."
                        );
                    }

                    long backgroundedAt = getBackgroundTimestamp();
                    if (backgroundedAt <= 0) {
                        return new ConditionCheckResult(
                            false,
                            true,
                            false,
                            "Background delay (value: " +
                                value +
                                ") condition kept at index " +
                                index +
                                " because no background timestamp was recorded (source: " +
                                source +
                                ")"
                        );
                    }
                    long now = System.currentTimeMillis();
                    long delta = Math.max(0, now - backgroundedAt);

                    if (delta > longValue) {
                        return new ConditionCheckResult(
                            true,
                            false,
                            false,
                            "Background condition (value: " +
                                value +
                                ") deleted at index " +
                                index +
                                ". Delta: " +
                                delta +
                                ", longValue: " +
                                longValue
                        );
                    }
                    return new ConditionCheckResult(
                        false,
                        true,
                        false,
                        "Background delay (value: " + value + ") condition kept at index " + index + " (source: " + source + ")"
                    );
                }
                return new ConditionCheckResult(
                    false,
                    true,
                    false,
                    "Background delay (value: " + value + ") condition kept at index " + index + " (source: " + source + ")"
                );
            case kill:
                if (source == CancelDelaySource.KILLED) {
                    return new ConditionCheckResult(
                        true,
                        false,
                        false,
                        "Kill delay (value: " + value + ") condition removed at index " + index + " after app kill"
                    );
                }
                return new ConditionCheckResult(
                    false,
                    true,
                    false,
                    "Kill delay (value: " + value + ") condition kept at index " + index + " (source: " + source + ")"
                );
            case date:
                if (!"".equals(value)) {
                    Date date = parseDateCondition(value);
                    if (date != null) {
                        if (new Date().compareTo(date) > 0) {
                            return new ConditionCheckResult(
                                true,
                                false,
                                false,
                                "Date delay (value: " + value + ") condition removed due to expired date at index " + index
                            );
                        }
                        return new ConditionCheckResult(
                            false,
                            true,
                            false,
                            "Date delay (value: " + value + ") condition kept at index " + index
                        );
                    }
                    return new ConditionCheckResult(
                        false,
                        false,
                        true,
                        "Date delay (value: " + value + ") condition removed due to parsing issue at index " + index
                    );
                }
                return new ConditionCheckResult(
                    false,
                    false,
                    false,
                    "Date delay (value: " + value + ") condition removed due to empty value at index " + index
                );
            case nativeVersion:
                if (!"".equals(value)) {
                    try {
                        final Version versionLimit = new Version(value);
                        if (versionLimit.hasOverflowingComponent()) {
                            throw new NumberFormatException("Version component overflows Long.MAX_VALUE");
                        }
                        if (this.currentVersionNative.isAtLeast(versionLimit)) {
                            return new ConditionCheckResult(
                                true,
                                false,
                                false,
                                "Native version delay (value: " + value + ") condition removed due to above limit at index " + index
                            );
                        }
                        return new ConditionCheckResult(
                            false,
                            true,
                            false,
                            "Native version delay (value: " + value + ") condition kept at index " + index
                        );
                    } catch (final Exception e) {
                        return new ConditionCheckResult(
                            false,
                            false,
                            true,
                            "Native version delay (value: " +
                                value +
                                ") condition removed due to parsing issue at index " +
                                index +
                                " " +
                                e.getMessage()
                        );
                    }
                }
                return new ConditionCheckResult(
                    false,
                    false,
                    false,
                    "Native version delay (value: " + value + ") condition removed due to empty value at index " + index
                );
            default:
                return new ConditionCheckResult(false, false, true, "Unknown delay condition kind at index " + index);
        }
    }

    public boolean isOrConditionMode() {
        return DELAY_CONDITION_MODE_OR.equals(getConditionMode());
    }

    public String getConditionMode() {
        String mode = prefs.getString(DELAY_CONDITION_MODE_PREFERENCES, DELAY_CONDITION_MODE_AND);
        if (DELAY_CONDITION_MODE_OR.equals(mode)) {
            return DELAY_CONDITION_MODE_OR;
        }
        return DELAY_CONDITION_MODE_AND;
    }

    public Boolean setConditionMode(String conditionMode) {
        try {
            String normalized = DELAY_CONDITION_MODE_OR.equals(conditionMode) ? DELAY_CONDITION_MODE_OR : DELAY_CONDITION_MODE_AND;
            if (!DELAY_CONDITION_MODE_AND.equals(conditionMode) && !DELAY_CONDITION_MODE_OR.equals(conditionMode)) {
                logger.warn("Unknown delay condition mode '" + conditionMode + "', defaulting to '" + DELAY_CONDITION_MODE_AND + "'");
            }
            SharedPreferences.Editor localEditor = this.editPrefs();
            localEditor.putString(DELAY_CONDITION_MODE_PREFERENCES, normalized);
            if (!localEditor.commit()) {
                logger.error("Failed to save delay condition mode: commit returned false");
                return false;
            }
            logger.info("Delay condition mode saved: " + normalized);
            return true;
        } catch (final Exception e) {
            logger.error("Failed to save delay condition mode: " + e.getMessage());
            return false;
        }
    }

    public ArrayList<DelayCondition> parseDelayConditions(String json) {
        ArrayList<DelayCondition> conditions = new ArrayList<>();
        if (json == null || json.isEmpty()) {
            return conditions;
        }
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String kindValue = item.optString("kind", "");
                String value = item.optString("value", "");
                if (kindValue.isEmpty()) {
                    logger.warn("Delay condition missing kind at index " + i);
                    continue;
                }
                try {
                    DelayUntilNext kind = DelayUntilNext.valueOf(kindValue);
                    conditions.add(new DelayCondition(kind, value));
                } catch (IllegalArgumentException e) {
                    logger.warn("Unknown delay condition kind '" + kindValue + "' at index " + i);
                }
            }
        } catch (JSONException e) {
            logger.error("Failed to parse delay conditions: " + e.getMessage());
        }
        return conditions;
    }

    private static final String[] LEGACY_DATE_PATTERNS = {
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXX",
        "yyyy-MM-dd'T'HH:mm:ssXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX",
        "yyyy-MM-dd'T'HH:mm:ssX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd'T'HH:mm:ss"
    };

    static Date parseDateCondition(String value) {
        if (value == null) {
            return null;
        }
        final int len = value.length();
        if (len < 10) {
            return null;
        }

        if (
            len >= 19 &&
            value.charAt(4) == '-' &&
            value.charAt(7) == '-' &&
            value.charAt(10) == 'T' &&
            value.charAt(13) == ':' &&
            value.charAt(16) == ':'
        ) {
            final int year = parse4Digits(value, 0);
            final int month = parse2Digits(value, 5);
            final int day = parse2Digits(value, 8);
            final int hour = parse2Digits(value, 11);
            final int minute = parse2Digits(value, 14);
            final int second = parse2Digits(value, 17);
            if (
                year >= 0 &&
                month >= 1 &&
                month <= 12 &&
                day >= 1 &&
                day <= daysInMonth(year, month) &&
                hour >= 0 &&
                hour <= 23 &&
                minute >= 0 &&
                minute <= 59 &&
                second >= 0 &&
                second <= 59
            ) {
                int idx = 19;
                int millis = 0;
                boolean validFraction = true;
                if (idx < len && value.charAt(idx) == '.') {
                    idx++;
                    final int fracStart = idx;
                    int digitIndex = 0;
                    while (idx < len) {
                        final char ch = value.charAt(idx);
                        if (ch < '0' || ch > '9') {
                            break;
                        }
                        final int digit = ch - '0';
                        if (digitIndex == 0) {
                            millis += digit * 100;
                        } else if (digitIndex == 1) {
                            millis += digit * 10;
                        } else if (digitIndex == 2) {
                            millis += digit;
                        }
                        digitIndex++;
                        idx++;
                    }
                    validFraction = idx > fracStart;
                }

                if (validFraction) {
                    final long utcMillis =
                        daysFromCivil(year, month, day) * 86_400_000L + (hour * 3_600L + minute * 60L + second) * 1_000L + millis;
                    if (idx == len) {
                        return dateFromLocalCivil(utcMillis);
                    }
                    final Long offsetMillis = parseTimezoneOffsetMillis(value, idx, len);
                    if (offsetMillis != null) {
                        return new Date(utcMillis - offsetMillis);
                    }
                }
            }
        }

        if (!isPlausibleLegacyDateString(value)) {
            return null;
        }
        return parseDateConditionLegacy(value);
    }

    private static Long parseTimezoneOffsetMillis(String value, int idx, int len) {
        final char tzMarker = value.charAt(idx);
        if (tzMarker == 'Z' || tzMarker == 'z') {
            return idx + 1 == len ? 0L : null;
        }
        if (tzMarker != '+' && tzMarker != '-') {
            return null;
        }

        final long sign = tzMarker == '+' ? 1L : -1L;
        final int remaining = len - (idx + 1);
        final int tzHour;
        final int tzMinute;
        if (remaining == 2) {
            tzHour = parse2Digits(value, idx + 1);
            tzMinute = 0;
        } else if (remaining == 4) {
            tzHour = parse2Digits(value, idx + 1);
            tzMinute = parse2Digits(value, idx + 3);
        } else if (remaining == 5 && value.charAt(idx + 3) == ':') {
            tzHour = parse2Digits(value, idx + 1);
            tzMinute = parse2Digits(value, idx + 4);
        } else {
            return null;
        }

        if (tzHour < 0 || tzHour > 23 || tzMinute < 0 || tzMinute > 59) {
            return null;
        }

        return sign * (tzHour * 3_600L + tzMinute * 60L) * 1_000L;
    }

    private static boolean isPlausibleLegacyDateString(String value) {
        final int len = value.length();
        int start = 0;
        while (start < len && Character.isWhitespace(value.charAt(start))) {
            start++;
        }
        if (start < len && (value.charAt(start) == '-' || value.charAt(start) == '+')) {
            start++;
        }
        if (len - start < 10) {
            return false;
        }
        final char first = value.charAt(start);
        if (first < '0' || first > '9') {
            return false;
        }
        return value.indexOf('-', start + 1) > 0 && value.indexOf('T', start + 1) > 0 && value.indexOf(':', start + 1) > 0;
    }

    private static Date parseDateConditionLegacy(String value) {
        for (String pattern : LEGACY_DATE_PATTERNS) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.US);
                sdf.setLenient(false);
                if (!pattern.contains("X")) {
                    sdf.setTimeZone(TimeZone.getDefault());
                }
                ParsePosition position = new ParsePosition(0);
                Date parsed = sdf.parse(value, position);
                if (parsed != null && position.getIndex() == value.length()) {
                    return parsed;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static int parse2Digits(String value, int idx) {
        final char c0 = value.charAt(idx);
        final char c1 = value.charAt(idx + 1);
        if (c0 < '0' || c0 > '9' || c1 < '0' || c1 > '9') {
            return -1;
        }
        return (c0 - '0') * 10 + (c1 - '0');
    }

    private static int parse4Digits(String value, int idx) {
        final int hi = parse2Digits(value, idx);
        final int lo = parse2Digits(value, idx + 2);
        if (hi < 0 || lo < 0) {
            return -1;
        }
        return hi * 100 + lo;
    }

    private static int daysInMonth(int year, int month) {
        switch (month) {
            case 1:
            case 3:
            case 5:
            case 7:
            case 8:
            case 10:
            case 12:
                return 31;
            case 4:
            case 6:
            case 9:
            case 11:
                return 30;
            case 2:
                final boolean isLeap = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0;
                return isLeap ? 29 : 28;
            default:
                return 0;
        }
    }

    /** Days since 1970-01-01 in the proleptic Gregorian calendar (Howard Hinnant's algorithm). */
    private static long daysFromCivil(int year, int month, int day) {
        final long adjustedYear = year - (month <= 2 ? 1 : 0);
        final long era = (adjustedYear >= 0 ? adjustedYear : adjustedYear - 399) / 400;
        final long yoe = adjustedYear - era * 400;
        final long doy = (153L * (month + (month > 2 ? -3 : 9)) + 2L) / 5L + day - 1L;
        final long doe = yoe * 365L + yoe / 4L - yoe / 100L + doy;
        return era * 146_097L + doe - 719_468L;
    }

    private static final long LATER_DST_PROBE_MILLIS = 3L * 3_600_000L;

    private static Date dateFromLocalCivil(long utcMillis) {
        final TimeZone tz = TimeZone.getDefault();
        final int offset1 = tz.getOffset(utcMillis);
        long candidate = utcMillis - offset1;
        final int resolvedOffset = tz.getOffset(candidate);
        if (resolvedOffset != offset1) {
            candidate = utcMillis - resolvedOffset;
            if (tz.getOffset(candidate) != resolvedOffset) {
                return null;
            }
        }
        final long probeDelta = Math.max(LATER_DST_PROBE_MILLIS, Math.abs((long) tz.getDSTSavings()));
        final int laterOffset = tz.getOffset(candidate + probeDelta);
        if (laterOffset < resolvedOffset) {
            final long laterCandidate = utcMillis - laterOffset;
            if (tz.getOffset(laterCandidate) == laterOffset) {
                candidate = laterCandidate;
            }
        }
        return new Date(candidate);
    }

    private String convertDelayConditionsToJson(ArrayList<DelayCondition> conditions) {
        JSONArray array = new JSONArray();
        for (DelayCondition condition : conditions) {
            try {
                JSONObject obj = new JSONObject();
                obj.put("kind", condition.getKind().name());
                obj.put("value", condition.getValue());
                array.put(obj);
            } catch (JSONException e) {
                logger.error("Failed to serialize delay condition: " + e.getMessage());
            }
        }
        return array.toString();
    }

    public Boolean setMultiDelay(String delayConditions) {
        return this.setMultiDelay(delayConditions, true);
    }

    private Boolean setMultiDelay(String delayConditions, boolean synchronous) {
        try {
            SharedPreferences.Editor localEditor = this.editPrefs();
            localEditor.putString(DELAY_CONDITION_PREFERENCES, delayConditions);
            if (synchronous) {
                if (!localEditor.commit()) {
                    logger.error("Failed to delay update: commit returned false");
                    return false;
                }
            } else {
                localEditor.apply();
            }
            logger.info("Delay update saved");
            return true;
        } catch (final Exception e) {
            logger.error("Failed to delay update, [Error calling '_setMultiDelay()'] " + e.getMessage());
            return false;
        }
    }

    public void setBackgroundTimestamp(long backgroundTimestamp) {
        try {
            SharedPreferences.Editor localEditor = this.editPrefs();
            localEditor.putLong(BACKGROUND_TIMESTAMP_KEY, backgroundTimestamp);
            localEditor.apply();
            logger.info("Background timestamp set");
        } catch (final Exception e) {
            logger.error("Failed to delay update, [Error calling '_setBackgroundTimestamp()'] " + e.getMessage());
        }
    }

    public void unsetBackgroundTimestamp() {
        try {
            if (this.prefs != null && !this.prefs.contains(BACKGROUND_TIMESTAMP_KEY)) {
                return;
            }
            SharedPreferences.Editor localEditor = this.editPrefs();
            localEditor.remove(BACKGROUND_TIMESTAMP_KEY);
            localEditor.apply();
            logger.info("Background timestamp unset");
        } catch (final Exception e) {
            logger.error("Failed to delay update, [Error calling '_unsetBackgroundTimestamp()'] " + e.getMessage());
        }
    }

    private long getBackgroundTimestamp() {
        try {
            return this.prefs.getLong(BACKGROUND_TIMESTAMP_KEY, 0);
        } catch (final Exception e) {
            logger.error("Failed to delay update, [Error calling '_getBackgroundTimestamp()'] " + e.getMessage());
            return 0;
        }
    }

    public boolean cancelDelay(String source) {
        return this.cancelDelay(source, true);
    }

    private boolean cancelDelay(String source, boolean synchronous) {
        try {
            SharedPreferences.Editor localEditor = this.editPrefs();
            localEditor.remove(DELAY_CONDITION_PREFERENCES);
            localEditor.remove(DELAY_CONDITION_MODE_PREFERENCES);
            if (synchronous) {
                localEditor.commit();
            } else {
                localEditor.apply();
            }
            logger.info("All delays canceled from " + source);
            return true;
        } catch (final Exception e) {
            logger.error("Failed to cancel update delay " + e.getMessage());
            return false;
        }
    }
}

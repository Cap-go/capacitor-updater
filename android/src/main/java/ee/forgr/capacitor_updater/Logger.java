package ee.forgr.capacitor_updater;

import android.util.ArrayMap;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.getcapacitor.*;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import org.jetbrains.annotations.Contract;
import org.json.JSONObject;

public class Logger {

    static final int MAX_WEBVIEW_LOG_PAYLOAD_CHARS = 4096;

    private volatile Bridge bridge;

    public enum LogLevel {
        silent,
        error,
        warn,
        info,
        debug
    }

    public static class Options {

        LogLevel level;
        Map<String, String> labels;
        boolean useSystemLog;

        Options() {
            level = LogLevel.info;
            labels = null;
            useSystemLog = true; // Default to true for backward compatibility
        }

        Options(@NonNull Options other) {
            level = other.level;
            labels = other.labels;
            useSystemLog = other.useSystemLog;
        }

        Options(LogLevel level) {
            this.level = level;
            this.labels = null;
            useSystemLog = true;
        }

        Options(Map<String, String> labels) {
            this.level = LogLevel.info;
            this.labels = labels;
            useSystemLog = true;
        }

        Options(LogLevel level, Map<String, String> labels) {
            this.level = level;
            this.labels = labels;
            useSystemLog = true;
        }

        Options(LogLevel level, Map<String, String> labels, boolean useSystemLog) {
            this.level = level;
            this.labels = labels;
            this.useSystemLog = useSystemLog;
        }

        Options(boolean useSystemLog) {
            this.level = LogLevel.info;
            this.labels = null;
            this.useSystemLog = useSystemLog;
        }
    }

    public LogLevel level;
    private final Map<LogLevel, String> labels = new ArrayMap<>();
    private String tag;
    private final ArrayMap<String, Long> timers = new ArrayMap<>();
    private final String kDefaultTimerLabel = "default";
    private boolean useSystemLog;

    public void setBridge(Bridge bridge) {
        this.bridge = bridge;
    }

    public Logger(String tag) {
        super();
        init(tag, new Options());
    }

    public Logger(String tag, Options options) {
        super();
        init(tag, options);
    }

    private void init(String tag, @NonNull Options options) {
        this.level = options.level;
        this.useSystemLog = options.useSystemLog;
        this.labels.putAll(
            Map.of(LogLevel.silent, "", LogLevel.error, "🔴", LogLevel.warn, "🟠", LogLevel.info, "🟢", LogLevel.debug, "\uD83D\uDD0E")
        );

        if (options.labels != null) {
            setLabels(options.labels);
        }

        this.tag = tag;
    }

    @Nullable
    public Object getLevelWithName(String name) {
        try {
            return LogLevel.valueOf(name);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public String getLevelName() {
        return level.name();
    }

    public void setLevelName(String name) {
        try {
            level = LogLevel.valueOf(name);
        } catch (IllegalArgumentException e) {
            // Ignore it
        }
    }

    public Map<String, String> getLabels() {
        ArrayMap<String, String> result = new ArrayMap<>();

        for (Map.Entry<LogLevel, String> entry : labels.entrySet()) {
            result.put(entry.getKey().name(), entry.getValue());
        }

        return result;
    }

    public void setLabels(@NonNull Map<String, String> labels) {
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            Object level = getLevelWithName(entry.getKey());

            if (level != null) {
                this.labels.put((LogLevel) level, entry.getValue());
            }
        }
    }

    public String getTag() {
        return tag;
    }

    public void setTag(@NonNull String tag) {
        if (!tag.isEmpty()) {
            this.tag = tag;
        }
    }

    public void error(String message) {
        logWithTagAtLevel(LogLevel.error, "", tag, message);
    }

    public void warn(String message) {
        logWithTagAtLevel(LogLevel.warn, "", tag, message);
    }

    public void info(String message) {
        logWithTagAtLevel(LogLevel.info, "", tag, message);
    }

    public void log(String message) {
        info(message);
    }

    public void debug(String message) {
        logWithTagAtLevel(LogLevel.debug, "", tag, message);
    }

    public void logAtLevel(LogLevel level, String message) {
        logWithTagAtLevel(level, "", tag, message);
    }

    public void logAtLevel(String level, String message) {
        logWithTagAtLevel(resolveLevelName(level), "", tag, message);
    }

    public void logWithTagAtLevel(LogLevel level, String tag, String message) {
        logWithTagAtLevel(level, "", tag, message);
    }

    public void logWithTagAtLevel(String level, String tag, String message) {
        logWithTagAtLevel(resolveLevelName(level), "", tag, message);
    }

    private LogLevel resolveLevelName(String name) {
        Object level = getLevelWithName(name);

        if (level != null) {
            return (LogLevel) level;
        }

        return LogLevel.info;
    }

    public void logWithTagAtLevel(LogLevel level, String label, String tag, String message) {
        if (this.level.compareTo(level) < 0) {
            return;
        }

        if (label == null || label.isEmpty()) {
            label = labels.get(level);
        }

        String formattedMessage = formatLogMessage(label, message);

        if (tag == null || tag.isEmpty()) {
            tag = this.tag;
        }

        // Log to Android system log if enabled
        if (useSystemLog) {
            switch (level) {
                case error:
                    Log.e(tag, formattedMessage);
                    break;
                case warn:
                    Log.w(tag, formattedMessage);
                    break;
                case info:
                    Log.i(tag, formattedMessage);
                    break;
                case debug:
                    Log.d(tag, formattedMessage);
                    break;
            }
        }

        // Send to JavaScript if webView is available
        final Bridge localBridge = this.bridge;
        if (localBridge != null && localBridge.getWebView() != null) {
            String script = buildWebViewConsoleScript(level, tag, formattedMessage);
            if (script != null) {
                try {
                    localBridge.eval(script, null);
                } catch (Exception ignored) {}
            }
        }
    }

    @NonNull
    static String formatLogMessage(@Nullable String label, @Nullable String message) {
        String safeMessage = message != null ? message : "null";
        if (label != null && !label.isEmpty()) {
            // If the label is ASCII, surround it with []
            if (label.charAt(0) <= 127) {
                return "[" + label + "]: " + safeMessage;
            }
            return label + " " + safeMessage;
        }
        return safeMessage;
    }

    @Nullable
    static String consoleMethodForLevel(@NonNull LogLevel level) {
        switch (level) {
            case error:
                return "error";
            case warn:
                return "warn";
            case info:
                return "info";
            case debug:
                return "debug";
            default:
                return null;
        }
    }

    @NonNull
    static String toJsStringLiteral(@NonNull String value) {
        return JSONObject.quote(value);
    }

    @NonNull
    static String capWebViewLogPayload(@NonNull String payload) {
        // UTF-8 needs at most three bytes per UTF-16 code unit (four per surrogate pair).
        if (payload.length() <= MAX_WEBVIEW_LOG_PAYLOAD_CHARS / 3) {
            return payload;
        }

        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
        ByteBuffer bytes = ByteBuffer.allocate(MAX_WEBVIEW_LOG_PAYLOAD_CHARS);
        CharBuffer chars = CharBuffer.wrap(payload);
        CoderResult result = encoder.encode(chars, bytes, true);
        if (result.isUnderflow()) {
            result = encoder.flush(bytes);
        }
        if (result.isUnderflow()) {
            return payload;
        }

        return new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8) + "...";
    }

    @Nullable
    static String buildWebViewConsoleScript(@NonNull LogLevel level, @NonNull String tag, @NonNull String formattedMessage) {
        String consoleMethod = consoleMethodForLevel(level);
        if (consoleMethod == null) {
            return null;
        }

        String payload = capWebViewLogPayload("[" + tag + "] " + formattedMessage);
        return "console." + consoleMethod + "(" + toJsStringLiteral(payload) + ")";
    }

    public void dir(Object value) {
        String message;

        if (value != null) {
            if (value.getClass().isArray()) {
                Object[] arr = (Object[]) value;
                message = Arrays.deepToString(arr);
            } else {
                try {
                    message = value.toString();
                } catch (Exception ex) {
                    message = String.format("<%s>", ex.getMessage());
                }
            }
        } else {
            message = "null";
        }

        info(message);
    }

    public void time() {
        time(kDefaultTimerLabel);
    }

    public void time(String label) {
        timers.put(label, new Date().getTime());
    }

    public void timeLog() {
        timeLog(kDefaultTimerLabel);
    }

    public void timeLog(String label) {
        label = resolveTimerLabel(label);

        if (timers.containsKey(label)) {
            Long start = timers.get(label);

            // This will always be true
            if (start != null) {
                long now = new Date().getTime();
                long diff = now - start;
                info(String.format(Locale.getDefault(), "%s: %s", label, formatMilliseconds(diff)));
            }
        } else {
            warn(String.format("timer '%s' does not exist", label));
        }
    }

    public void timeEnd() {
        timeEnd(kDefaultTimerLabel);
    }

    public void timeEnd(String label) {
        label = resolveTimerLabel(label);
        timeLog(label);
        timers.remove(label);
    }

    @Contract(pure = true)
    private String resolveTimerLabel(@NonNull String label) {
        return label.isEmpty() ? kDefaultTimerLabel : label;
    }

    @NonNull
    private String formatMilliseconds(long milliseconds) {
        long seconds = Math.floorDiv(milliseconds, 1000);
        long minutes = Math.floorDiv(seconds, 60);
        long hours = Math.floorDiv(minutes, 60);
        long millis = milliseconds % 1000;

        if (seconds < 1) {
            return String.format(Locale.getDefault(), "%dms", milliseconds);
        }

        if (minutes < 1) {
            return String.format(Locale.getDefault(), "%d.%ds", seconds, millis);
        }

        seconds = seconds % 60;

        if (hours < 1) {
            return String.format(Locale.getDefault(), "%d:%02d.%03d (min:sec.ms)", minutes, seconds, millis);
        }

        minutes = minutes % 60;
        return String.format(Locale.getDefault(), "%d:%02d:%02d (hr:min:sec)", hours, minutes, seconds);
    }

    public void trace() {
        StackTraceElement[] stackTrace = Thread.currentThread().getStackTrace();
        ArrayList<String> stack = new ArrayList<>();

        for (StackTraceElement element : stackTrace) {
            stack.add(element.toString());
        }

        info("trace\n" + String.join("\n", stack));
    }
}

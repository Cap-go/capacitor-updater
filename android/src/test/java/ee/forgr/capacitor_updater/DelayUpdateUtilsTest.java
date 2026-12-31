package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

public class DelayUpdateUtilsTest {

    @Mock
    private SharedPreferences prefs;

    @Mock
    private SharedPreferences.Editor editor;

    @Mock
    private Logger logger;

    private DelayUpdateUtils utils;

    @Before
    public void setUp() {
        MockitoAnnotations.openMocks(this);

        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn("[]");
        when(prefs.getLong(eq(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY), anyLong())).thenReturn(0L);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.remove(anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);

        utils = new DelayUpdateUtils(prefs, editor, new Version("1.0.0"), logger);
    }

    @Test
    public void parseDelayConditions_returnsPopulatedListForValidJson() throws Exception {
        JSONArray jsonArray = new JSONArray();
        jsonArray.put(new JSONObject().put("kind", "background").put("value", "5000"));
        jsonArray.put(new JSONObject().put("kind", "kill").put("value", ""));
        jsonArray.put(new JSONObject().put("kind", "nativeVersion").put("value", "2.0.0"));
        jsonArray.put(new JSONObject().put("kind", "date").put("value", "2023-01-01T00:00:00.000"));

        ArrayList<DelayCondition> result = utils.parseDelayConditions(jsonArray.toString());

        assertEquals(4, result.size());
        assertEquals(DelayUntilNext.background, result.get(0).getKind());
        assertEquals("5000", result.get(0).getValue());
        assertEquals(DelayUntilNext.kill, result.get(1).getKind());
        assertEquals(DelayUntilNext.nativeVersion, result.get(2).getKind());
        assertEquals(DelayUntilNext.date, result.get(3).getKind());
    }

    @Test
    public void parseDelayConditions_skipsInvalidEntries() throws Exception {
        JSONArray jsonArray = new JSONArray();
        jsonArray.put(new JSONObject().put("kind", "unknown").put("value", "123"));
        jsonArray.put(new JSONObject().put("value", "missingKind"));
        jsonArray.put(new JSONObject().put("kind", "kill").put("value", ""));

        ArrayList<DelayCondition> result = utils.parseDelayConditions(jsonArray.toString());

        assertEquals(1, result.size());
        assertEquals(DelayUntilNext.kill, result.get(0).getKind());
    }

    @Test
    public void parseDelayConditions_handlesInvalidJsonSafely() {
        ArrayList<DelayCondition> result = utils.parseDelayConditions("not-json");

        assertTrue(result.isEmpty());
        verify(logger).error(contains("Failed to parse delay conditions"));
    }

    @Test
    public void checkCancelDelay_foregroundKeepsUnexpiredBackgroundCondition() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "background").put("value", "60000"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());
        when(prefs.getLong(eq(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY), anyLong())).thenReturn(System.currentTimeMillis() - 1000L);

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        verify(editor, never()).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString());
        verify(editor, never()).apply();
        verify(editor, never()).commit();
        verify(editor, never()).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
    }

    @Test
    public void checkCancelDelay_foregroundRemovesExpiredBackgroundCondition() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "background").put("value", "1"));
        stored.put(new JSONObject().put("kind", "kill").put("value", ""));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());
        when(prefs.getLong(eq(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY), anyLong())).thenReturn(System.currentTimeMillis() - 5000L);

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(editor).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), captor.capture());
        verify(editor).apply();
        verify(editor, never()).commit();

        JSONArray updated = new JSONArray(captor.getValue());
        assertEquals(1, updated.length());
        JSONObject remaining = updated.getJSONObject(0);
        assertEquals("kill", remaining.getString("kind"));
    }

    @Test
    public void checkCancelDelay_killedClearsDelaysWithoutInstalling() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "kill").put("value", ""));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.KILLED);

        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
        verify(editor).commit();
        verify(editor, never()).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString());
    }

    @Test
    public void checkCancelDelay_killedKeepsOtherConditions() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "kill").put("value", ""));
        stored.put(new JSONObject().put("kind", "background").put("value", "5000"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.KILLED);

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(editor).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), captor.capture());
        verify(editor).commit();
        verify(editor, never()).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));

        JSONArray updated = new JSONArray(captor.getValue());
        assertEquals(1, updated.length());
        JSONObject remaining = updated.getJSONObject(0);
        assertEquals("background", remaining.getString("kind"));
        assertEquals("5000", remaining.getString("value"));
    }

    @Test
    public void checkCancelDelay_orMode_killedCancelsWhenAnyConditionMet() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "kill").put("value", ""));
        stored.put(new JSONObject().put("kind", "background").put("value", "5000"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES), anyString())).thenReturn(
            DelayUpdateUtils.DELAY_CONDITION_MODE_OR
        );

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.KILLED);

        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES));
        verify(editor).commit();
        verify(editor, never()).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString());
    }

    @Test
    public void checkCancelDelay_orMode_foregroundClearsWhenAllConditionsInvalid() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "background").put("value", "not-a-number"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES), anyString())).thenReturn(
            DelayUpdateUtils.DELAY_CONDITION_MODE_OR
        );

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES));
        verify(editor).apply();
        verify(editor, never()).commit();
    }

    @Test
    public void setConditionMode_persistsNormalizedValue() {
        assertTrue(utils.setConditionMode(DelayUpdateUtils.DELAY_CONDITION_MODE_OR));
        verify(editor).putString(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES), eq(DelayUpdateUtils.DELAY_CONDITION_MODE_OR));
        verify(editor).commit();
    }

    @Test
    public void cancelDelay_clearsConditionMode() {
        assertTrue(utils.cancelDelay("test"));
        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
        verify(editor).remove(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES));
        verify(editor).commit();
    }

    @Test
    public void checkCancelDelay_foregroundKeepsIsoDateWithoutMilliseconds() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "date").put("value", "2099-12-31T23:59:59Z"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        verify(editor, never()).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString());
        verify(editor, never()).apply();
        verify(editor, never()).commit();
        verify(editor, never()).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
    }

    @Test
    public void checkCancelDelay_foregroundKeepsIsoDateWithCompactOffset() throws Exception {
        JSONArray stored = new JSONArray();
        stored.put(new JSONObject().put("kind", "date").put("value", "2099-12-31T23:59:59+0000"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());

        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        verify(editor, never()).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString());
        verify(editor, never()).apply();
        verify(editor, never()).commit();
        verify(editor, never()).remove(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES));
    }

    @Test
    public void unsetBackgroundTimestamp_skipsWriteWhenAbsentAndUsesApplyWhenPresent() {
        when(prefs.contains(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY)).thenReturn(false);
        utils.unsetBackgroundTimestamp();
        verify(editor, never()).remove(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY);
        verify(editor, never()).apply();
        verify(editor, never()).commit();

        when(prefs.contains(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY)).thenReturn(true);
        utils.unsetBackgroundTimestamp();
        verify(editor).remove(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY);
        verify(editor).apply();
        verify(editor, never()).commit();
    }

    @Test
    public void parseDateCondition_matchesIso8601OffsetsFractionalSecondsLeapYearsAndLocalTime() {
        assertEquals(1777638896000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56Z").getTime());
        assertEquals(1777638896000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56z").getTime());
        assertEquals(1777638896789L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.789Z").getTime());
        assertEquals(1777638896700L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.7Z").getTime());
        assertEquals(1777638896780L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.78Z").getTime());
        assertEquals(1777638896123L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.123456Z").getTime());
        assertEquals(1777631696000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+02:00").getTime());
        assertEquals(1777658696000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-05:30").getTime());
        assertEquals(1777631696123L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.123+02:00").getTime());
        assertEquals(1777638896000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+0000").getTime());
        assertEquals(1777658696000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-0530").getTime());
        assertEquals(1777631696000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56+02").getTime());
        assertEquals(1777631696123L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.123+02").getTime());
        assertEquals(1777638896000L, DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56-00:00").getTime());
        // Leap years
        assertEquals(1709251199000L, DelayUpdateUtils.parseDateCondition("2024-02-29T23:59:59Z").getTime());
        assertEquals(951782400000L, DelayUpdateUtils.parseDateCondition("2000-02-29T00:00:00Z").getTime());

        // Legacy timezone-less local time matches GregorianCalendar in default timezone
        TimeZone originalTz = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            GregorianCalendar expectedLocal = new GregorianCalendar(TimeZone.getTimeZone("America/New_York"));
            expectedLocal.setLenient(false);
            expectedLocal.set(2026, Calendar.MAY, 1, 12, 34, 56);
            expectedLocal.set(Calendar.MILLISECOND, 321);
            assertEquals(expectedLocal.getTimeInMillis(), DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56.321").getTime());

            expectedLocal.set(Calendar.MILLISECOND, 0);
            assertEquals(expectedLocal.getTimeInMillis(), DelayUpdateUtils.parseDateCondition("2026-05-01T12:34:56").getTime());

            // Non-existent DST spring-forward gap in America/New_York (2026-03-08 02:30 does not exist)
            assertNull(DelayUpdateUtils.parseDateCondition("2026-03-08T02:30:00"));
            // Valid time immediately after spring-forward
            Date afterGap = DelayUpdateUtils.parseDateCondition("2026-03-08T03:30:00");
            assertNotNull(afterGap);
            assertEquals(DelayUpdateUtils.parseDateCondition("2026-03-08T03:30:00-04:00").getTime(), afterGap.getTime());

            // Fall-back overlap in America/New_York resolves repeated local times to standard time (later UTC instant)
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-11-07T04:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-11-07T00:30:00").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-11-07T06:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-11-07T01:30:00").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-11-07T06:30:00.456Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-11-07T01:30:00.456").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-11-07T07:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-11-07T02:30:00").getTime()
            );

            // Fall-back overlap and spring-forward gap in Europe/Berlin
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"));
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-10-30T23:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-10-31T01:30:00").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-10-31T01:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-10-31T02:30:00").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-10-31T02:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-10-31T03:30:00").getTime()
            );
            assertNull(DelayUpdateUtils.parseDateCondition("2027-03-28T02:30:00"));
            Date berlinAfterGap = DelayUpdateUtils.parseDateCondition("2027-03-28T03:30:00");
            assertNotNull(berlinAfterGap);
            assertEquals(DelayUpdateUtils.parseDateCondition("2027-03-28T01:30:00Z").getTime(), berlinAfterGap.getTime());

            // Non-canonical unpadded dates fall back to legacy SimpleDateFormat parity while keeping DST-gap rejection
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3Z").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03.456Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3.456Z").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2026-05-01T01:02:03").getTime(),
                DelayUpdateUtils.parseDateCondition("2026-5-1T1:2:3").getTime()
            );
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2027-11-07T06:30:00Z").getTime(),
                DelayUpdateUtils.parseDateCondition("2027-11-7T1:30:00").getTime()
            );
            assertNull(DelayUpdateUtils.parseDateCondition("2026-3-8T2:30:00"));

            // Leading whitespace routes to legacy fallback and matches the unspaced control
            Date unspacedFuture = DelayUpdateUtils.parseDateCondition("2099-05-01T12:34:56Z");
            Date spacePrefixedFuture = DelayUpdateUtils.parseDateCondition(" 2099-05-01T12:34:56Z");
            assertNotNull(unspacedFuture);
            assertNotNull(spacePrefixedFuture);
            assertEquals(unspacedFuture.getTime(), spacePrefixedFuture.getTime());
            assertEquals(
                DelayUpdateUtils.parseDateCondition("2099-05-01T12:34:56").getTime(),
                DelayUpdateUtils.parseDateCondition(" 2099-05-01T12:34:56").getTime()
            );
            assertNull(DelayUpdateUtils.parseDateCondition(" 2026-03-08T02:30:00"));
        } finally {
            TimeZone.setDefault(originalTz);
        }
    }

    @Test
    public void parseDateCondition_rejectsInvalidDatesAndMalformedInputs() {
        String[] invalid = {
            null,
            "",
            "not-a-date",
            "2023-02-29T23:59:59Z",
            "1900-02-29T00:00:00Z",
            "2026-13-01T00:00:00Z",
            "2026-00-01T00:00:00Z",
            "2026-05-32T00:00:00Z",
            "2026-05-01T24:00:00Z",
            "2026-05-01T12:34:60Z",
            "2026-05-01 12:34:56Z",
            "2026-05-01T12:34:56.Z",
            "2026-05-01T12:34:56+25:00",
            "2026-05-01T12:34:56+02:60",
            "2026-05-01T12:34:56Zextra",
            "2026-05-01T12:34:56+02:0",
            "2026-05-01t12:34:56Z"
        };
        for (String input : invalid) {
            assertNull("Expected null for invalid date: " + input, DelayUpdateUtils.parseDateCondition(input));
        }
    }
}

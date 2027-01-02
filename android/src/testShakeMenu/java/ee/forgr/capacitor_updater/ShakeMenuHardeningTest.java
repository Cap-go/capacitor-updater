package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.Activity;
import android.app.Dialog;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.os.SystemClock;
import com.getcapacitor.BridgeActivity;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.mockito.MockedStatic;

public class ShakeMenuHardeningTest {

    @Test
    public void channelNamesPreserveParserOrderDuplicatesAndEmptyNames() throws Exception {
        String data = """
        [{"id":1,"name":"beta"},{"id":2},{"id":3,"name":"beta"},{"id":4,"name":""},
         {"id":5,"name":" five "},{"id":6,"name":"six"},{"id":7,"name":"last"}]
        """;
        Object rows = CapgoUpdater.parseListChannelsResponse(data).get("channels");
        assertEquals(List.of("beta", "", "beta", "", " five ", "six", "last"), ShakeMenu.channelNames(rows));
    }

    @Test
    public void channelNamesDistinguishMissingRowsFromAnEmptyPicker() {
        assertNull(ShakeMenu.channelNames(null));
        assertNull(ShakeMenu.channelNames("invalid"));
        assertNull(ShakeMenu.channelNames(List.of()));
        assertNull(ShakeMenu.channelNames(Arrays.asList(null, 42, Map.of(), Map.of(1, "name"))));
        assertEquals(List.of(), ShakeMenu.channelNames(List.of(Map.of("id", 1))));
        assertEquals(List.of(), ShakeMenu.channelNames(List.of(Map.of("name", 42))));
        assertEquals(List.of("ok"), ShakeMenu.channelNames(List.of(Map.of("id", 1), Map.of("name", "ok"), Map.of("name", false))));
    }

    @Test
    public void shakeMenu_activityValiditySafeDismissAndTruncationHint() {
        final BridgeActivity activity = mock(BridgeActivity.class);
        when(activity.getSystemService(Activity.SENSOR_SERVICE)).thenReturn(null);
        final CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        final Logger logger = mock(Logger.class);

        final ShakeMenu menu = new ShakeMenu(plugin, activity, logger, CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_SHAKE);

        when(activity.isFinishing()).thenReturn(false);
        when(activity.isDestroyed()).thenReturn(false);
        assertTrue(menu.isActivityValid());

        when(activity.isFinishing()).thenReturn(true);
        assertFalse(menu.isActivityValid());

        when(activity.isFinishing()).thenReturn(false);
        when(activity.isDestroyed()).thenReturn(true);
        assertFalse(menu.isActivityValid());

        // safeDismiss guards null, non-showing, and throwing dialogs
        menu.safeDismiss(null);
        final Dialog hiddenDialog = mock(Dialog.class);
        when(hiddenDialog.isShowing()).thenReturn(false);
        menu.safeDismiss(hiddenDialog);
        verify(hiddenDialog, never()).dismiss();

        final Dialog throwingDialog = mock(Dialog.class);
        when(throwingDialog.isShowing()).thenReturn(true);
        doThrow(new IllegalArgumentException("not attached")).when(throwingDialog).dismiss();
        menu.safeDismiss(throwingDialog);
        verify(throwingDialog).dismiss();

        assertNull(ShakeMenu.formatTruncationHint(5, 5));
        assertEquals("Showing 5 of 12 — type to filter", ShakeMenu.formatTruncationHint(5, 12));
    }

    @Test
    public void shakeDetector_usesMonotonicElapsedRealtimeForDebounce() throws Exception {
        try (MockedStatic<SystemClock> clock = mockStatic(SystemClock.class)) {
            final AtomicInteger shakes = new AtomicInteger();
            final ShakeDetector detector = new ShakeDetector(shakes::incrementAndGet);

            final Sensor sensor = mock(Sensor.class);
            when(sensor.getType()).thenReturn(Sensor.TYPE_ACCELEROMETER);

            final SensorEvent event = mock(SensorEvent.class);
            final Field sensorField = SensorEvent.class.getField("sensor");
            sensorField.setAccessible(true);
            sensorField.set(event, sensor);
            final Field valuesField = SensorEvent.class.getField("values");
            valuesField.setAccessible(true);
            valuesField.set(event, new float[] { 40.0f, 0.0f, 0.0f });

            clock.when(SystemClock::elapsedRealtime).thenReturn(100L);
            detector.onSensorChanged(event);
            assertEquals(1, shakes.get());

            // Within 1000ms debounce window -> ignored
            clock.when(SystemClock::elapsedRealtime).thenReturn(900L);
            detector.onSensorChanged(event);
            assertEquals(1, shakes.get());

            // Past 1000ms debounce window -> fires again
            clock.when(SystemClock::elapsedRealtime).thenReturn(1200L);
            detector.onSensorChanged(event);
            assertEquals(2, shakes.get());
        }
    }
}

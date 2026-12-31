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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.mockito.MockedStatic;

public class ShakeMenuHardeningTest {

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

    @Test
    public void shakeMenu_pausesAndResumesAccelerometerSensorIdempotently() {
        final BridgeActivity activity = mock(BridgeActivity.class);
        final android.hardware.SensorManager sensorManager = mock(android.hardware.SensorManager.class);
        final Sensor accelerometer = mock(Sensor.class);
        when(activity.getSystemService(Activity.SENSOR_SERVICE)).thenReturn(sensorManager);
        when(sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)).thenReturn(accelerometer);
        when(
            sensorManager.registerListener(any(ShakeDetector.class), eq(accelerometer), eq(android.hardware.SensorManager.SENSOR_DELAY_UI))
        ).thenReturn(true);

        final CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        final Logger logger = mock(Logger.class);

        final ShakeMenu menu = new ShakeMenu(plugin, activity, logger, CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_SHAKE);

        // Constructor registers once
        verify(sensorManager, times(1)).registerListener(
            any(ShakeDetector.class),
            eq(accelerometer),
            eq(android.hardware.SensorManager.SENSOR_DELAY_UI)
        );

        // Redundant resume while already active is a no-op
        menu.resume();
        verify(sensorManager, times(1)).registerListener(
            any(ShakeDetector.class),
            eq(accelerometer),
            eq(android.hardware.SensorManager.SENSOR_DELAY_UI)
        );

        // Pause unregisters sensor once; repeated pause (e.g. onPause + appMovedToBackground) does not double-unregister
        menu.pause();
        menu.pause();
        verify(sensorManager, times(1)).unregisterListener(any(ShakeDetector.class));

        // Resume re-registers sensor once; repeated resume (e.g. foreground + onStart + onResume) does not double-register
        menu.resume();
        menu.resume();
        verify(sensorManager, times(2)).registerListener(
            any(ShakeDetector.class),
            eq(accelerometer),
            eq(android.hardware.SensorManager.SENSOR_DELAY_UI)
        );

        // Stop unregisters cleanly
        menu.stop();
        verify(sensorManager, times(2)).unregisterListener(any(ShakeDetector.class));
    }

    @Test
    public void shakeDetector_tracksRegisterListenerFailureAndRetriesOnResume() {
        final android.hardware.SensorManager sensorManager = mock(android.hardware.SensorManager.class);
        final Sensor accelerometer = mock(Sensor.class);
        when(sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)).thenReturn(accelerometer);
        when(
            sensorManager.registerListener(any(ShakeDetector.class), eq(accelerometer), eq(android.hardware.SensorManager.SENSOR_DELAY_UI))
        )
            .thenReturn(false)
            .thenReturn(true);

        final ShakeDetector detector = new ShakeDetector(() -> {});

        // Failed initial registration must leave isListening == false
        detector.start(sensorManager);
        assertFalse(detector.isListeningForTesting());

        // Stopping when not listening must not call unregisterListener
        detector.stop();
        verify(sensorManager, never()).unregisterListener(detector);

        // Subsequent resume retries registration and marks listening true on success
        detector.resume();
        assertTrue(detector.isListeningForTesting());
        verify(sensorManager, times(2)).registerListener(
            eq(detector),
            eq(accelerometer),
            eq(android.hardware.SensorManager.SENSOR_DELAY_UI)
        );

        // Now stop unregisters once
        detector.stop();
        assertFalse(detector.isListeningForTesting());
        verify(sensorManager, times(1)).unregisterListener(detector);
    }
}

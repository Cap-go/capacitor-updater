/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

public class ShakeDetector implements SensorEventListener {

    public interface Listener {
        void onShakeDetected();
    }

    private static final float SHAKE_THRESHOLD = 16.0f; // Acceleration threshold for shake detection
    private static final int SHAKE_TIMEOUT = 1000; // Minimum time between shake events (ms)

    private Listener listener;
    private SensorManager sensorManager;
    private Sensor accelerometer;
    private boolean isListening;
    private long lastShakeTime = Long.MIN_VALUE;

    public ShakeDetector(Listener listener) {
        this.listener = listener;
    }

    public void start(SensorManager sensorManager) {
        if (sensorManager == null) {
            return;
        }
        if (this.isListening && this.sensorManager == sensorManager) {
            return;
        }
        if (this.isListening) {
            stop();
        }
        this.sensorManager = sensorManager;
        this.accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);

        if (this.accelerometer != null) {
            this.isListening = sensorManager.registerListener(this, this.accelerometer, SensorManager.SENSOR_DELAY_UI);
        } else {
            this.isListening = false;
        }
    }

    public void resume() {
        if (this.isListening || this.sensorManager == null) {
            return;
        }
        if (this.accelerometer == null) {
            this.accelerometer = this.sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        if (this.accelerometer != null) {
            this.isListening = this.sensorManager.registerListener(this, this.accelerometer, SensorManager.SENSOR_DELAY_UI);
        }
    }

    public void stop() {
        if (this.isListening && this.sensorManager != null) {
            this.sensorManager.unregisterListener(this);
        }
        this.isListening = false;
    }

    boolean isListeningForTesting() {
        return this.isListening;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            float x = event.values[0];
            float y = event.values[1];
            float z = event.values[2];

            // Calculate the acceleration magnitude (excluding gravity)
            float acceleration = (float) Math.sqrt(x * x + y * y + z * z) - SensorManager.GRAVITY_EARTH;

            // Check if acceleration exceeds threshold and enough time has passed
            long currentTime = SystemClock.elapsedRealtime();
            if (
                Math.abs(acceleration) > SHAKE_THRESHOLD && (lastShakeTime == Long.MIN_VALUE || currentTime - lastShakeTime > SHAKE_TIMEOUT)
            ) {
                lastShakeTime = currentTime;
                if (listener != null) {
                    listener.onShakeDetected();
                }
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // Not needed for shake detection
    }
}

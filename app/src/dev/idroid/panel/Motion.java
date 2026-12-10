// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.File;

/**
 * The phone's motion sensors are this device's: its accelerometer and gyroscope go to iOS over
 * the panel link (kernel/hostlink.h 'IDAC', 'IDGY'), about fifty samples a second each while
 * the app is showing. iOS works out which way up it is held from them, and rotates its
 * interface; the app's own window stays portrait, as the phone's panel does.
 *
 * Off with the word "motion" in files/guest-off, or a line "--no-motion" in files/ikernel.args
 * (either also takes the sensors away from iOS); "rotation" in guest-off, or "--no-rotation" in
 * ikernel.args, keeps the sensors and leaves iOS portrait.
 */
final class Motion implements SensorEventListener {
    private static final String TAG = "iDroid";
    private static final int PERIOD_US = 20000;
    private static final float G = SensorManager.STANDARD_GRAVITY;

    private final SensorManager sensors;
    private PanelLink link;
    private HandlerThread thread;

    Motion(Context c) {
        sensors = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
    }

    /** Whether ikernel.args turns the motion sensors off. */
    static boolean disabled(Context c) {
        File home = Kernel.home(c);
        return Kernel.lines(new File(home, "ikernel.args")).contains("--no-motion")
                || GuestFiles.isOff(new File(home, "root"), "motion");
    }

    void start(Context c, PanelLink link) {
        stop();
        if (sensors == null || disabled(c)) return;
        this.link = link;
        thread = new HandlerThread("motion");
        thread.start();
        Handler h = new Handler(thread.getLooper());
        Sensor accel = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (accel != null) sensors.registerListener(this, accel, PERIOD_US, h);
        if (gyro != null) sensors.registerListener(this, gyro, PERIOD_US, h);
        android.util.Log.i(TAG, "motion: accelerometer " + (accel != null) + ", gyroscope " + (gyro != null));
    }

    void stop() {
        if (sensors != null) sensors.unregisterListener(this);
        if (thread != null) thread.quitSafely();
        thread = null;
        link = null;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        PanelLink l = link;
        if (l == null) return;
        float[] v = e.values;
        if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            // Android reports the force that holds the device up (+9.8 m/s^2 on the axis that
            // points up); iOS reports gravity in g (-1 on that axis). The axes are the same:
            // x to the right of the portrait screen, y to its top, z out of the glass.
            l.accelerometer(-v[0] / G, -v[1] / G, -v[2] / G);
        } else if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            l.gyro(v[0], v[1], v[2]);  // radians a second, counterclockwise positive on both
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}

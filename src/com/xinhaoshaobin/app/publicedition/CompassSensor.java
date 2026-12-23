package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

/**
 * Lightweight magnetic-heading helper for the watermark camera.
 *
 * <p>Sensor priority: TYPE_ROTATION_VECTOR, then
 * TYPE_GEOMAGNETIC_ROTATION_VECTOR, then TYPE_ACCELEROMETER +
 * TYPE_MAGNETIC_FIELD.  Everything is registered at SENSOR_DELAY_UI and
 * delivered on the main thread; the Activity is never retained, only the
 * transient {@link Listener} passed to {@link #start(Listener)}.  No UI, no
 * Toast, no wakelock.
 */
final class CompassSensor implements SensorEventListener {
    private static final String TAG = "SignalScope.Compass";
    private static final int MODE_NONE = 0;
    private static final int MODE_ROTATION_VECTOR = 1;
    private static final int MODE_GEOMAGNETIC_ROTATION_VECTOR = 2;
    private static final int MODE_ACCEL_MAG = 3;
    /** Weight of each new reading in the circular low-pass; 0.25 keeps the readout calm. */
    private static final float SMOOTH = 0.25f;
    /** Low-pass weight for gravity in the accelerometer + magnetometer fallback. */
    private static final float GRAVITY_ALPHA = 0.8f;

    interface Listener {
        /** @param degrees 0..360 clockwise from magnetic north; @param reliable calibration is usable */
        void onHeading(float degrees, boolean reliable);
    }

    private final Context app;
    private final SensorManager sm;
    private final Handler mainHandler;

    private Listener listener;
    private Sensor rotationSensor;
    private Sensor geomagneticSensor;
    private Sensor accelSensor;
    private Sensor magneticSensor;
    private int mode = MODE_NONE;
    private boolean started;
    private int displayRotation = Surface.ROTATION_0;

    private final float[] rotationMatrix = new float[16];
    private final float[] remappedMatrix = new float[16];
    private final float[] orientation = new float[3];
    private final float[] gravity = new float[3];
    private final float[] geomagnetic = new float[3];
    private boolean haveAccel;
    private boolean haveMag;

    /** Calibration accuracy of the most recent useful reading; MEDIUM until told otherwise. */
    private int accuracy = SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM;
    private float rawAzimuth;
    private volatile float heading = Float.NaN;
    private volatile boolean haveData;
    private float smoothed = Float.NaN;

    CompassSensor(Context context) {
        Context ac = context.getApplicationContext();
        app = ac != null ? ac : context;
        sm = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        mainHandler = new Handler(Looper.getMainLooper());
    }

    /**
     * Starts listening.  Idempotent: an already running start just swaps the
     * listener.  Returns false (and keeps the listener null) when no usable
     * heading sensor exists.
     */
    synchronized boolean start(Listener l) {
        if (l == null) return false;
        if (started) {
            listener = l;
            return true;
        }
        if (sm == null) return false;
        displayRotation = readDisplayRotation();
        resetState();
        listener = null;

        Sensor rv = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rv != null && register(rv)) {
            rotationSensor = rv;
            mode = MODE_ROTATION_VECTOR;
            listener = l;
            started = true;
            return true;
        }
        Sensor grv = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
        if (grv != null && register(grv)) {
            geomagneticSensor = grv;
            mode = MODE_GEOMAGNETIC_ROTATION_VECTOR;
            listener = l;
            started = true;
            return true;
        }
        Sensor accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (accel != null && mag != null) {
            boolean a = register(accel);
            boolean m = a && register(mag);
            if (m) {
                accelSensor = accel;
                magneticSensor = mag;
                mode = MODE_ACCEL_MAG;
                listener = l;
                started = true;
                return true;
            }
            if (a) unregisterSafe(accel);
        }
        mode = MODE_NONE;
        listener = null;
        started = false;
        return false;
    }

    /** Stops listening and forgets the heading.  Idempotent; start() may be called again. */
    synchronized void stop() {
        if (sm != null) {
            try {
                sm.unregisterListener(this);
            } catch (Throwable t) {
                Log.w(TAG, "unregisterListener failed", t);
            }
        }
        rotationSensor = null;
        geomagneticSensor = null;
        accelSensor = null;
        magneticSensor = null;
        listener = null;
        started = false;
        mode = MODE_NONE;
        resetState();
    }

    /** Last heading in 0..360 clockwise from magnetic north, or NaN when no reading exists. */
    float heading() {
        return heading;
    }

    boolean hasHeading() {
        return haveData;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        Listener l;
        float out;
        boolean reliable;
        synchronized (this) {
            if (!started || listener == null || event == null || event.values == null) return;
            l = listener;
            int acc = accuracy;
            boolean computed = false;
            if (mode == MODE_ROTATION_VECTOR || mode == MODE_GEOMAGNETIC_ROTATION_VECTOR) {
                if (event.values.length < 3 || event.values.length > 5) return;
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values);
                acc = event.accuracy;
                computed = true;
            } else if (mode == MODE_ACCEL_MAG) {
                if (event.sensor == null) return;
                int type = event.sensor.getType();
                if (type == Sensor.TYPE_ACCELEROMETER) {
                    if (event.values.length < 3) return;
                    if (!haveAccel) {
                        gravity[0] = event.values[0];
                        gravity[1] = event.values[1];
                        gravity[2] = event.values[2];
                        haveAccel = true;
                    } else {
                        for (int i = 0; i < 3; i++) {
                            gravity[i] = GRAVITY_ALPHA * gravity[i]
                                    + (1f - GRAVITY_ALPHA) * event.values[i];
                        }
                    }
                } else if (type == Sensor.TYPE_MAGNETIC_FIELD) {
                    if (event.values.length < 3) return;
                    geomagnetic[0] = event.values[0];
                    geomagnetic[1] = event.values[1];
                    geomagnetic[2] = event.values[2];
                    haveMag = true;
                    accuracy = event.accuracy;
                    acc = event.accuracy;
                } else {
                    return;
                }
                if (!haveAccel || !haveMag) return;
                if (!SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) return;
                computed = true;
            }
            if (!computed) return;
            if (!computeAzimuth()) return;
            accuracy = acc;
            reliable = acc == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
                    || acc == SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM;
            float raw = rawAzimuth;
            if (Float.isNaN(smoothed)) {
                smoothed = raw;
            } else {
                float delta = raw - smoothed;
                while (delta > 180f) delta -= 360f;
                while (delta < -180f) delta += 360f;
                smoothed = normalize360(smoothed + delta * SMOOTH);
            }
            heading = smoothed;
            haveData = true;
            out = smoothed;
        }
        try {
            l.onHeading(out, reliable);
        } catch (Throwable t) {
            Log.w(TAG, "heading listener failed", t);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // Accuracy changes for rotation-vector sensors arrive here; for the
        // accelerometer + magnetometer path the magnetic-field event carries
        // the relevant accuracy and is handled in onSensorChanged.
        if (sensor == null) return;
        synchronized (this) {
            if (!started) return;
            if (mode == MODE_ROTATION_VECTOR || mode == MODE_GEOMAGNETIC_ROTATION_VECTOR
                    || sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                this.accuracy = accuracy;
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private boolean register(Sensor sensor) {
        try {
            return sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI, mainHandler);
        } catch (Throwable t) {
            Log.w(TAG, "registerListener failed for type " + sensor.getType(), t);
            return false;
        }
    }

    private void unregisterSafe(Sensor sensor) {
        try {
            sm.unregisterListener(this, sensor);
        } catch (Throwable t) {
            Log.w(TAG, "unregisterListener(sensor) failed", t);
        }
    }

    private void resetState() {
        haveAccel = false;
        haveMag = false;
        accuracy = SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM;
        rawAzimuth = 0f;
        smoothed = Float.NaN;
        heading = Float.NaN;
        haveData = false;
        for (int i = 0; i < 3; i++) {
            gravity[i] = 0f;
            geomagnetic[i] = 0f;
            orientation[i] = 0f;
        }
        for (int i = 0; i < 16; i++) {
            rotationMatrix[i] = 0f;
            remappedMatrix[i] = 0f;
        }
    }

    /** Converts the current rotation matrix into rawAzimuth, respecting display rotation. */
    private boolean computeAzimuth() {
        int rot = displayRotation;
        if (rot == Surface.ROTATION_90) {
            if (!SensorManager.remapCoordinateSystem(rotationMatrix,
                    SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedMatrix)) {
                return false;
            }
            SensorManager.getOrientation(remappedMatrix, orientation);
        } else if (rot == Surface.ROTATION_180) {
            if (!SensorManager.remapCoordinateSystem(rotationMatrix,
                    SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remappedMatrix)) {
                return false;
            }
            SensorManager.getOrientation(remappedMatrix, orientation);
        } else if (rot == Surface.ROTATION_270) {
            if (!SensorManager.remapCoordinateSystem(rotationMatrix,
                    SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedMatrix)) {
                return false;
            }
            SensorManager.getOrientation(remappedMatrix, orientation);
        } else {
            // Portrait (ROTATION_0): the rotation matrix is already in display coordinates.
            SensorManager.getOrientation(rotationMatrix, orientation);
        }
        float deg = (float) Math.toDegrees(orientation[0]);
        if (Float.isNaN(deg) || Float.isInfinite(deg)) return false;
        rawAzimuth = normalize360(deg);
        return true;
    }

    private int readDisplayRotation() {
        try {
            WindowManager wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                Display display = wm.getDefaultDisplay();
                if (display != null) return display.getRotation();
            }
        } catch (Throwable t) {
            Log.w(TAG, "display rotation unavailable", t);
        }
        return Surface.ROTATION_0;
    }

    private static float normalize360(float deg) {
        float d = deg % 360f;
        if (d < 0f) d += 360f;
        if (d >= 360f) d -= 360f;
        return d;
    }
}

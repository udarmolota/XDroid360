package com.udarmolota.xdroid360;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

/**
 * Gyroscope aiming (after Zomdroid's GyroAim, for the 360 games' right stick): while the aim
 * button is held (the left trigger by default, the games' aim in Mass Effect and State of Decay;
 * the right trigger or either one by the game's setting), turning the phone moves the
 * camera as the right stick would. The phone's turn rate becomes right-stick deflection, added
 * to the on-screen pad's right stick and sent as the on-screen pad (VirtualPad.nativeSetState),
 * which the games' input merges with a physical pad's: so it works with the on-screen pad and
 * with a gamepad holding the phone. Nothing in the games' code changes.
 *
 * The triggers count from the on-screen pad (padState) and from a physical pad's axes
 * (physicalTriggers). The sensor is listened to only while aiming.
 */
final class GyroAim implements SensorEventListener {
    /**
     * The trigger pressed this far counts as aiming: a light press already zooms in Mass Effect
     * (the game reads LT from about 30/255; its precision aim, BioCameraZoom, lasts while held).
     */
    private static final float TRIGGER_ON = 0.15f;
    /** Turn rate (rad/s) below which the phone counts as held still (hand tremor). */
    private static final float RATE_DEAD = 0.03f;
    /** The turn rate (rad/s) that gives full deflection at sensitivity 1. */
    private static final float FULL_RATE = 4f;
    /** A small turn still moves the aim past the games' own stick dead zone (about a quarter on State of Decay). */
    private static final float ANTI_DEADZONE = 0.22f;
    static final float SENSITIVITY_MIN = 0.5f, SENSITIVITY_MAX = 5f, SENSITIVITY_DEFAULT = 1.5f;
    /** The button that turns the gyroscope on while held. */
    static final int BUTTON_LT = 0, BUTTON_RT = 1, BUTTON_EITHER = 2;

    private static final GyroAim INSTANCE = new GyroAim();

    static GyroAim get() { return INSTANCE; }

    private boolean enabled, invertX, invertY;
    private int button = BUTTON_LT;
    private float sensitivity = SENSITIVITY_DEFAULT;

    // The on-screen pad's state as it last sent it (all zero without one).
    private int buttons;
    private float leftX, leftY, rightX, rightY, leftTrigger, rightTrigger;
    /** A physical pad's triggers. */
    private float physicalLeft, physicalRight;
    private boolean aiming;
    /** The deflection the phone's turn adds now. */
    private float gyroX, gyroY;

    private SensorManager sensors;
    private Sensor gyro;
    private Display display;
    private boolean listening;
    private long lastEventNs;

    private GyroAim() {}

    /** The game is on screen: the instance's settings. From the UI thread. */
    synchronized void start(Context context, boolean enabled, int button, float sensitivity, boolean invertX,
            boolean invertY) {
        this.enabled = enabled;
        this.button = button;
        this.sensitivity = Math.max(SENSITIVITY_MIN, Math.min(SENSITIVITY_MAX, sensitivity));
        this.invertX = invertX;
        this.invertY = invertY;
        if (enabled && sensors == null && context != null) {
            Context app = context.getApplicationContext();
            sensors = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
            gyro = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            display = wm == null ? null : wm.getDefaultDisplay();
        }
        update();
    }

    /** The game left the screen: no sensor, no added turn. */
    synchronized void stop() {
        enabled = false;
        physicalLeft = physicalRight = 0;
        update();
    }

    /** Whether the phone has a gyroscope at all (the settings offer the option only then). */
    static boolean available(Context context) {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        return sm != null && sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
    }

    /** The on-screen pad's state on its way to the game (VirtualPadView.send). */
    synchronized void padState(int buttons, float leftX, float leftY, float rightX, float rightY,
            float leftTrigger, float rightTrigger) {
        this.buttons = buttons;
        this.leftX = leftX;
        this.leftY = leftY;
        this.rightX = rightX;
        this.rightY = rightY;
        this.leftTrigger = leftTrigger;
        this.rightTrigger = rightTrigger;
        update();
        send();
    }

    /** A physical pad's triggers (GameActivity, from its motion events). */
    synchronized void physicalTriggers(float left, float right) {
        if (Math.abs(left - physicalLeft) < 0.01f && Math.abs(right - physicalRight) < 0.01f) return;
        physicalLeft = left;
        physicalRight = right;
        update();
    }

    /** Aiming or not, the sensor on or off; the added turn goes when aiming stops. */
    private void update() {
        boolean left = Math.max(leftTrigger, physicalLeft) >= TRIGGER_ON;
        boolean right = Math.max(rightTrigger, physicalRight) >= TRIGGER_ON;
        boolean now = enabled && (button == BUTTON_RT ? right : button == BUTTON_EITHER ? left || right : left);
        if (now != aiming) {
            aiming = now;
            if (!aiming && (gyroX != 0 || gyroY != 0)) {
                gyroX = gyroY = 0;
                send();
            }
        }
        boolean want = aiming && gyro != null;
        if (want == listening) return;
        listening = want;
        lastEventNs = 0;
        if (want) sensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        else if (sensors != null) sensors.unregisterListener(this);
    }

    private void send() {
        float rx = Math.max(-1f, Math.min(1f, rightX + gyroX));
        float ry = Math.max(-1f, Math.min(1f, rightY + gyroY));
        VirtualPad.nativeSetState(buttons, leftX, leftY, rx, ry, leftTrigger, rightTrigger);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_GYROSCOPE) return;
        synchronized (this) {
            if (!aiming) return;
            long last = lastEventNs;
            lastEventNs = event.timestamp;
            if (last == 0) return;
            float dt = (event.timestamp - last) * 1e-9f;
            if (dt <= 0 || dt > 0.1f) return; // a gap: not a turn
            int rotation = display == null ? Surface.ROTATION_90 : display.getRotation();
            gyroX = deflection(yawRate(event.values, rotation), invertX);
            gyroY = deflection(pitchRate(event.values, rotation), invertY);
            send();
        }
    }

    /** A turn rate as stick deflection: nothing below the tremor, then past the games' dead zone. */
    private float deflection(float rate, boolean invert) {
        if (Math.abs(rate) < RATE_DEAD) return 0;
        float d = Math.min(1f, Math.abs(rate) / FULL_RATE * sensitivity);
        d = ANTI_DEADZONE + (1f - ANTI_DEADZONE) * d;
        float sign = Math.signum(rate) * (invert ? -1 : 1);
        return Math.min(1f, d) * sign;
    }

    /**
     * Turning left-right (Zomdroid's turnRate): like a steering wheel (around the axis out of the
     * screen) and around the screen's vertical axis, which in landscape is the device's x axis.
     * Positive to the right, as the right stick's x.
     */
    static float yawRate(float[] v, int rotation) {
        float up = rotation == Surface.ROTATION_270 ? -v[0]
                : rotation == Surface.ROTATION_90 ? v[0]
                : rotation == Surface.ROTATION_180 ? -v[1] : v[1];
        return -(v[2] + up);
    }

    /**
     * Tilting the top edge towards or away from the player: around the screen's horizontal axis,
     * which in landscape is the device's y axis. Positive when the top edge comes towards the
     * player, which looks up: the right stick's y is up-positive.
     */
    static float pitchRate(float[] v, int rotation) {
        return rotation == Surface.ROTATION_270 ? v[1]
                : rotation == Surface.ROTATION_90 ? -v[1]
                : rotation == Surface.ROTATION_180 ? -v[0] : v[0];
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}

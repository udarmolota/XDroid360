package com.udarmolota.xdroid360;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The game's activity: SDL's, with the game library (libgame.so, the runtime and the
 * translated game code) as the main one. It runs one instance (Instance, chosen in the
 * launcher; without one, the development build's game in {@code files/dao/}), with that
 * instance's files ({@code game/}, {@code userdata/}, {@code driver/}) and settings. What's
 * missing is logged to logcat (tag XDroid360) and the instance's userdata/dao.log.
 */
public class GameActivity extends SDLActivity {
    private static final String TAG = "XDroid360";
    /** The built-in Turnip (Mesa, MIT): Turnip Gen8 V38 for the Adreno 8xx, in the APK's libraries. */
    static final String BUILTIN_DRIVER = "libvulkan_turnip_gen8.so";

    /** The instance being played; set from the intent before SDL starts. */
    private static Instance current;

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL3", "game" };
    }

    // The game library (libgame.so: the runtime, Xenia and the translated game code). A
    // game package built on the PC puts it at dao/libgame.so; it is copied into the app's
    // internal files (code can't be mapped from the shared storage) and loaded from there.
    // Without one, the copy built into this APK is used (the development build); a launcher
    // build has none and asks for a package.
    //
    // The version of the interface between this Java side and the library (JNI methods, SDL,
    // command-line options). Keep in step with DAO_ABI_VERSION in cpp/dao_abi.h.
    static final int DAO_ABI = 2;
    private String gameLibrary;

    private static native int nativeAbiVersion();

    /** Reconnect Xenia's Vulkan presenter after Android replaces SDL's SurfaceView. */
    private static native boolean nativeRequestSurfaceRecovery();

    private static final int MAX_SURFACE_RECOVERY_ATTEMPTS = 24;
    private final Handler surfaceRecoveryHandler = new Handler(Looper.getMainLooper());
    private boolean surfaceRecoveryPending;
    private boolean pausedSinceLastResume;
    private int surfaceRecoveryAttempts;

    private final Runnable surfaceRecoveryTask = new Runnable() {
        @Override public void run() {
            if (!surfaceRecoveryPending || isFinishing() || isDestroyed()) return;
            // The Java overlay can appear before Android has supplied SDL with a
            // replacement ANativeWindow. Never reconnect Vulkan against that gap.
            android.view.Surface surface = mSurface != null ? mSurface.getHolder().getSurface() : null;
            if (hasWindowFocus() && mSDLThread != null && surface != null && surface.isValid()
                    && mSurface.getWidth() > 0 && mSurface.getHeight() > 0
                    && nativeRequestSurfaceRecovery()) {
                surfaceRecoveryPending = false;
                Log.i(TAG, "Surface recovery: Vulkan reconnect requested");
                return;
            }
            if (++surfaceRecoveryAttempts < MAX_SURFACE_RECOVERY_ATTEMPTS) {
                surfaceRecoveryHandler.postDelayed(this, 150);
            } else {
                // Do not spin forever if the activity never regains a surface.
                surfaceRecoveryPending = false;
                Log.w(TAG, "Surface recovery: SDL window not ready after resume");
            }
        }
    };

    private void scheduleSurfaceRecovery() {
        if (!surfaceRecoveryPending) return;
        surfaceRecoveryHandler.removeCallbacks(surfaceRecoveryTask);
        // SDL's Java surfaceChanged() callback updates the native window before
        // the Vulkan presenter is allowed to reconnect.
        surfaceRecoveryHandler.postDelayed(surfaceRecoveryTask, 300);
    }


    @Override
    public void loadLibraries() {
        System.loadLibrary("SDL3");
        // Tiny launcher-side recovery bridge, independent of libgame.so (which is
        // generated on the phone and cannot be replaced by a launcher-only APK).
        System.loadLibrary("xdroid_surface_recovery");
        File packaged = new File(installRoot(this), "libgame.so");
        if (current != null && current.library != null) {
            if (!current.library.isFile()) {
                throw new UnsatisfiedLinkError("This game's library is missing: add the game package again");
            }
            System.load(current.library.getAbsolutePath());
            gameLibrary = current.library.getAbsolutePath();
            Log.i(TAG, "Game library: instance " + current.id);
        } else if (packaged.isFile()) {
            File internal = copyToInternal(packaged, "game");
            if (internal == null) {
                throw new UnsatisfiedLinkError("Couldn't copy the game library " + packaged);
            }
            System.load(internal.getAbsolutePath());
            gameLibrary = internal.getAbsolutePath();
            Log.i(TAG, "Game library: from the game package (" + packaged + ")");
        } else {
            try {
                System.loadLibrary("game");
            } catch (UnsatisfiedLinkError e) {
                throw new UnsatisfiedLinkError("No game package: put the one you built on your PC into "
                        + installRoot(this) + " (see the README)");
            }
            gameLibrary = getApplicationInfo().nativeLibraryDir + "/libgame.so";
            Log.i(TAG, "Game library: the one built into the APK");
        }
        int abi = nativeAbiVersion();
        if (abi != DAO_ABI) {
            throw new UnsatisfiedLinkError("The game package was built for launcher version " + abi
                    + ", this launcher is version " + DAO_ABI + ": build the package again with the matching tools");
        }
    }

    @Override
    protected String getMainSharedObject() {
        return gameLibrary != null ? gameLibrary : super.getMainSharedObject();
    }

    @Override
    protected String[] getArguments() {
        List<String> args = new ArrayList<>();
        File install = installRoot(this);
        applyInstanceSettings();
        applyEnvFile(new File(new File(install, "userdata"), "env.txt")); // env.txt wins
        args.add(install.getAbsolutePath());
        File driver = chosenDriver(install);
        if (driver != null) {
            args.add("--vulkan-driver=" + driver.getAbsolutePath());
            args.add("--native-lib-dir=" + getApplicationInfo().nativeLibraryDir);
            Log.i(TAG, "Vulkan driver: " + driver.getAbsolutePath());
        } else {
            Log.i(TAG, "Vulkan driver: the phone's own (no .so in " + new File(install, "driver") + ")");
        }
        return args.toArray(new String[0]);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        String id = getIntent() != null ? getIntent().getStringExtra(InstanceActivity.EXTRA_ID) : null;
        current = id != null ? Instance.open(this, id)
                : (Instance.apkHasGameLibrary(this) ? Instance.open(this, Instance.DEV_ID) : null);
        File install = installRoot(this);
        File game = new File(install, "game");
        if (!new File(game, "default.xex").isFile()) {
            Log.e(TAG, "No game at " + game + ": copy DAORecomp's install/game there (see docs/PHASE5_runbook.md)");
        }
        applyFullScreenWindow();
        super.onCreate(savedInstanceState);
        hideSystemBars();
        // The on-screen gamepad over SDL's surface (mLayout holds the surface).
        if (mLayout != null) {
            pad = new VirtualPadView(this, current != null ? current.id : null);
            pad.setVibrateOnTouch(current != null && current.vibrateOnTouch);
            pad.setControlMode(current != null && Instance.CONTROLS_TOUCH.equals(current.controlMode));
            pad.setMenuListener(this::showGameMenu);
            mLayout.addView(pad, new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            setUpPerfOverlay();
            watchGamepads();
        }
    }

    // A physical gamepad (Bluetooth, USB, or a handheld's own controls): while one is connected
    // and used, the on-screen pad and its V switch step aside (VirtualPadView.setGamepadInUse);
    // a touch on the screen brings them back, and the gamepad's next press hides them again.
    private VirtualPadView pad;
    private android.hardware.input.InputManager.InputDeviceListener gamepadListener;

    private static boolean fromGamepad(int source) {
        return (source & android.view.InputDevice.SOURCE_GAMEPAD) == android.view.InputDevice.SOURCE_GAMEPAD
                || (source & android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK;
    }

    private static boolean isGamepad(android.view.InputDevice device) {
        return device != null && !device.isVirtual() && fromGamepad(device.getSources());
    }

    private static boolean anyGamepad() {
        for (int id : android.view.InputDevice.getDeviceIds()) {
            if (isGamepad(android.view.InputDevice.getDevice(id))) return true;
        }
        return false;
    }

    private void watchGamepads() {
        android.hardware.input.InputManager input = getSystemService(android.hardware.input.InputManager.class);
        if (input == null) return;
        gamepadListener = new android.hardware.input.InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int id) {
                if (isGamepad(android.view.InputDevice.getDevice(id))) pad.setGamepadInUse(true);
            }
            @Override public void onInputDeviceRemoved(int id) {
                if (!anyGamepad()) pad.setGamepadInUse(false);
            }
            @Override public void onInputDeviceChanged(int id) { }
        };
        input.registerInputDeviceListener(gamepadListener, new Handler(Looper.getMainLooper()));
        if (anyGamepad()) pad.setGamepadInUse(true);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (pad != null && fromGamepad(event.getSource())) pad.setGamepadInUse(true);
        // A gamepad's Guide (Xbox / Home) button opens the game menu; Xbox 360 games never see it.
        if (event.getKeyCode() == android.view.KeyEvent.KEYCODE_BUTTON_MODE) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP && !event.isCanceled()) showGameMenu();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    // The game menu: the on-screen pad's MENU element (three dots) and a gamepad's Guide button open it.
    // (Not the system Back: SDL's surface takes it as a keyboard key before the activity sees it.)
    private android.app.Dialog gameMenuDialog;

    /** Continue, or Exit game: the game ends for good and the launcher opens again. */
    void showGameMenu() {
        runOnUiThread(() -> {
            if (gameMenuDialog != null || cheatsDialog != null || achievementsDialog != null
                    || isFinishing() || isDestroyed()) {
                return;
            }
            final android.content.Context ui = GamePanel.themed(this);
            final float dp = getResources().getDisplayMetrics().density;
            final int pad = Math.round(16 * dp);
            final android.widget.LinearLayout column = new android.widget.LinearLayout(ui);
            column.setOrientation(android.widget.LinearLayout.VERTICAL);
            column.setPadding(pad, Math.round(4 * dp), pad, Math.round(12 * dp));

            android.widget.TextView resume = GamePanel.button(ui, getString(R.string.game_menu_continue), false);
            resume.setOnClickListener(v -> {
                if (gameMenuDialog != null) gameMenuDialog.dismiss();
            });
            android.widget.TextView exit = GamePanel.button(ui, getString(R.string.game_menu_exit), false);
            exit.setOnClickListener(v -> exitGame());
            android.widget.LinearLayout.LayoutParams first = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            first.topMargin = Math.round(12 * dp);
            column.addView(resume, first);
            android.widget.LinearLayout.LayoutParams second = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            second.topMargin = Math.round(12 * dp);
            column.addView(exit, second);
            column.addView(GamePanel.note(ui, getString(R.string.game_menu_exit_note)));

            gameMenuDialog = GamePanel.create(this, R.string.game_menu_title, column, () -> {
                gameMenuDialog = null;
                hideSystemBars();
            });
            gameMenuDialog.show();
        });
    }

    /**
     * Ends the game. A recompiled game can't be unloaded and started again in the same process, so the
     * process goes: the launcher is asked for first, and Android starts it again in a new process.
     */
    private void exitGame() {
        Log.i(TAG, "Exit game from the game menu");
        android.content.Intent launcher = new android.content.Intent(this, LauncherActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(launcher);
        finishAndRemoveTask();
        Runtime.getRuntime().exit(0);
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent event) {
        if (pad != null && fromGamepad(event.getSource())) pad.setGamepadInUse(true);
        // A physical pad's triggers, for the gyroscope aim (the game reads the pad itself).
        if ((event.getSource() & android.view.InputDevice.SOURCE_JOYSTICK) == android.view.InputDevice.SOURCE_JOYSTICK
                && event.getActionMasked() == android.view.MotionEvent.ACTION_MOVE) {
            float left = Math.max(event.getAxisValue(android.view.MotionEvent.AXIS_LTRIGGER),
                    event.getAxisValue(android.view.MotionEvent.AXIS_BRAKE));
            float right = Math.max(event.getAxisValue(android.view.MotionEvent.AXIS_RTRIGGER),
                    event.getAxisValue(android.view.MotionEvent.AXIS_GAS));
            GyroAim.get().physicalTriggers(left, right);
        }
        return super.dispatchGenericMotionEvent(event);
    }

    // Full screen, set by the activity itself before the window is laid out (as in ValDroid).
    // SDL only switches to full screen later, when the game creates its window, and with the
    // deprecated system-UI flags; it also writes the cutout mode into getAttributes() without
    // setAttributes(). Some firmware (TECNO's HiOS, seen on a Mali-G57 phone) then keeps the
    // navigation bar's strip for itself: a black band on the right over the on-screen gamepad.
    private void applyFullScreenWindow() {
        android.view.Window window = getWindow();
        android.view.WindowManager.LayoutParams lp = window.getAttributes();
        lp.layoutInDisplayCutoutMode = android.os.Build.VERSION.SDK_INT >= 30
                ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        window.setAttributes(lp);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        }
    }

    // Hides both the status bar and the navigation bar; a swipe shows them for a moment.
    // Android 10 keeps SDL's own system-UI flags.
    private void hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT < 30) return;
        android.view.WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(android.view.WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onPause() {
        // SDL normally posts background/foreground events, but Vulkan can miss
        // its disconnect/reconnect when the SurfaceView's window is recreated.
        pausedSinceLastResume = true;
        surfaceRecoveryHandler.removeCallbacks(surfaceRecoveryTask);
        GyroAim.get().stop();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (current != null) {
            GyroAim.get().start(this, current.gyroAimToUse(), current.gyroButton, current.gyroSensitivity,
                    current.gyroInvertX, current.gyroInvertY);
        }
        if (pausedSinceLastResume) {
            pausedSinceLastResume = false;
            surfaceRecoveryPending = true;
            surfaceRecoveryAttempts = 0;
            scheduleSurfaceRecovery();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars(); // again after dialogs and coming back to the game
            scheduleSurfaceRecovery();
        } else {
            surfaceRecoveryHandler.removeCallbacks(surfaceRecoveryTask);
        }
    }

    // The game's keyboard (XamShowKeyboardUI, e.g. the character's name): an Android dialog
    // with a text field. Called from the game's thread (keyboard_android.cpp), which waits
    // until nativeKeyboardDone gives the text, or null when the player cancels.
    private static native void nativeKeyboardDone(String text);

    @SuppressWarnings("unused") // from native code
    public void showKeyboard(final String title, final String description, final String text, final int maxLength) {
        runOnUiThread(() -> {
            final android.widget.EditText field = new android.widget.EditText(this);
            field.setSingleLine(true);
            field.setText(text);
            field.setSelectAllOnFocus(true);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            if (maxLength > 0) {
                field.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(maxLength) });
            }
            float dp = getResources().getDisplayMetrics().density;
            android.widget.FrameLayout box = new android.widget.FrameLayout(this);
            int pad = Math.round(20 * dp);
            box.setPadding(pad, Math.round(8 * dp), pad, 0);
            box.addView(field);

            final boolean[] answered = { false };
            final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this,
                    android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(title == null || title.isEmpty() ? "Dragon Age" : title)
                    .setMessage(description == null || description.isEmpty() ? null : description)
                    .setView(box)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        answered[0] = true;
                        nativeKeyboardDone(field.getText().toString());
                    })
                    .setNegativeButton(android.R.string.cancel, (d, w) -> {
                        answered[0] = true;
                        nativeKeyboardDone(null);
                    })
                    .create();
            dialog.setOnDismissListener(d -> {
                if (!answered[0]) {
                    answered[0] = true;
                    nativeKeyboardDone(null);
                }
            });
            field.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE && !answered[0]) {
                    answered[0] = true;
                    nativeKeyboardDone(field.getText().toString());
                    dialog.dismiss();
                    return true;
                }
                return false;
            });
            if (dialog.getWindow() != null) {
                dialog.getWindow().setSoftInputMode(
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            }
            dialog.show();
            field.requestFocus();
        });
    }

    // The cheats menu (ui/cheats.h, cheats_android.cpp): the game is paused behind this dialog
    // while it's open. The rows are cheats_android.cpp's Row; the scripts run on the game's
    // thread, between frames. (From PR #12 by PittePat; texts in strings.xml; the look is GamePanel's, the game's menus'.)
    private static native String nativeCheatsUse(int row, int amount);
    private static native int nativeCheatsState();
    private static native void nativeCheatsClosed();

    private android.app.Dialog cheatsDialog;

    private static final int[] CHEAT_NAMES = { R.string.cheat_immortal, R.string.cheat_skills, R.string.cheat_kill,
            R.string.cheat_gold, R.string.cheat_xp, R.string.cheat_strengthen };
    private static final int[] CHEAT_NOTES = { R.string.cheat_immortal_note, R.string.cheat_skills_note,
            R.string.cheat_kill_note, R.string.cheat_gold_note, R.string.cheat_xp_note, R.string.cheat_strengthen_note };
    private static final String[] GOLD_LABELS = { "1", "10", "100", "1,000" };
    private static final String[] XP_LABELS = { "1,000", "5,000", "20,000", "100,000" };

    /** The message for what cheats_android.cpp did (its key), in the launcher's language. */
    private String cheatMessage(String key, int amount) {
        switch (key) {
            case "immortal_on": return getString(R.string.cheat_done_immortal_on);
            case "immortal_off": return getString(R.string.cheat_done_immortal_off);
            case "skills_on": return getString(R.string.cheat_done_skills_on);
            case "skills_off": return getString(R.string.cheat_done_skills_off);
            case "killed": return getString(R.string.cheat_done_killed);
            case "gold": return getString(R.string.cheat_done_gold, GOLD_LABELS[amount]);
            case "xp": return getString(R.string.cheat_done_xp, XP_LABELS[amount]);
            case "strengthened": return getString(R.string.cheat_done_strengthened);
            case "ability": return getString(R.string.cheat_done_ability, amount);
            default: return key;
        }
    }

    @SuppressWarnings("unused") // from native code (cheats_android.cpp)
    public void showCheats() {
        runOnUiThread(() -> {
            if (cheatsDialog != null || isFinishing() || isDestroyed()) {
                return;
            }
            // The panel is the achievements list's (GamePanel): the game's menus' look.
            final android.content.Context ui = GamePanel.themed(this);
            final float dp = getResources().getDisplayMetrics().density;
            final int pad = Math.round(16 * dp);
            final int gap = Math.round(8 * dp);
            final android.widget.LinearLayout column = new android.widget.LinearLayout(ui);
            column.setOrientation(android.widget.LinearLayout.VERTICAL);
            column.setPadding(pad, Math.round(4 * dp), pad, Math.round(12 * dp));

            final android.widget.TextView[] switches = new android.widget.TextView[2];
            final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
            final Runnable refresh = () -> {
                int state = nativeCheatsState();
                for (int i = 0; i < 2; i++) {
                    boolean on = (state & (1 << i)) != 0;
                    switches[i].setText(getString(R.string.cheat_switch, getString(CHEAT_NAMES[i]),
                            getString(on ? R.string.cheat_on : R.string.cheat_off)));
                    GamePanel.setActive(switches[i], on);
                }
            };
            // The game applies a cheat on its next frame: the switches are read a moment after.
            final java.util.function.BiConsumer<Integer, Integer> use = (row, amount) -> {
                String done = nativeCheatsUse(row, amount);
                if (done != null) {
                    android.widget.Toast.makeText(this, cheatMessage(done, amount), android.widget.Toast.LENGTH_SHORT).show();
                }
                handler.postDelayed(refresh, 400);
            };

            for (int row = 0; row < CHEAT_NAMES.length; row++) {
                final int r = row;
                android.widget.TextView note = GamePanel.note(ui, getString(CHEAT_NOTES[row]));
                if (row == 3 || row == 4) {
                    column.addView(GamePanel.heading(ui, getString(CHEAT_NAMES[row])));
                    column.addView(note);
                    android.widget.LinearLayout line = new android.widget.LinearLayout(ui);
                    line.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                    String[] labels = row == 3 ? GOLD_LABELS : XP_LABELS;
                    for (int i = 0; i < labels.length; i++) {
                        final int a = i;
                        android.widget.TextView b = GamePanel.button(ui, "+" + labels[i], true);
                        b.setOnClickListener(v -> use.accept(r, a));
                        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(0,
                                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        if (i < labels.length - 1) {
                            lp.setMarginEnd(Math.round(6 * dp));
                        }
                        line.addView(b, lp);
                    }
                    android.widget.LinearLayout.LayoutParams lineParams = new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                    lineParams.topMargin = gap;
                    column.addView(line, lineParams);
                } else {
                    android.widget.TextView b = GamePanel.button(ui, getString(CHEAT_NAMES[row]), false);
                    b.setOnClickListener(v -> use.accept(r, 0));
                    if (row < 2) {
                        switches[row] = b;
                    }
                    android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.topMargin = Math.round(12 * dp);
                    column.addView(b, lp);
                    column.addView(note);
                }
            }

            // Add Ability: a talent, spell or skill by its id (abi_base), for the character you control.
            column.addView(GamePanel.heading(ui, getString(R.string.cheat_ability)));
            column.addView(GamePanel.note(ui, getString(R.string.cheat_ability_note)));
            android.widget.LinearLayout abilityLine = new android.widget.LinearLayout(ui);
            abilityLine.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            abilityLine.setGravity(android.view.Gravity.CENTER_VERTICAL);
            final android.widget.EditText abilityId = GamePanel.numberField(ui, R.string.cheat_ability_hint);
            abilityId.setText("4020");
            abilityLine.addView(abilityId, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            android.widget.TextView abilityAdd = GamePanel.button(ui, getString(R.string.cheat_ability_add), true);
            abilityAdd.setOnClickListener(v -> {
                try {
                    use.accept(6, Integer.parseInt(abilityId.getText().toString().trim()));
                } catch (NumberFormatException e) {
                    android.widget.Toast.makeText(this, R.string.cheat_ability_hint, android.widget.Toast.LENGTH_SHORT).show();
                }
            });
            android.widget.LinearLayout.LayoutParams addParams = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            addParams.setMarginStart(Math.round(8 * dp));
            abilityLine.addView(abilityAdd, addParams);
            android.widget.LinearLayout.LayoutParams abilityParams = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            abilityParams.topMargin = gap;
            column.addView(abilityLine, abilityParams);

            android.widget.ScrollView scroll = new android.widget.ScrollView(ui);
            scroll.setFillViewport(false);
            scroll.addView(column);
            cheatsDialog = GamePanel.create(this, R.string.cheats_title, scroll, () -> {
                handler.removeCallbacksAndMessages(null);
                cheatsDialog = null;
                nativeCheatsClosed();
            });
            cheatsDialog.show();
            refresh.run();
        });
    }

    @SuppressWarnings("unused") // from native code (cheats_android.cpp)
    public void hideCheats() {
        runOnUiThread(() -> {
            if (cheatsDialog != null) {
                cheatsDialog.dismiss();
            }
        });
    }

    // The achievements list over the paused game: the START menu's Achievements row (the runtime's
    // ui/cheats.cpp pauses the world behind it as for the cheats; achievements_android.cpp). The
    // same list as the launcher's (AchievementsView), in the game's menus' look.
    private static native void nativeAchievementsClosed();

    private android.app.Dialog achievementsDialog;

    @SuppressWarnings("unused") // from native code (achievements_android.cpp)
    public void showAchievements() {
        runOnUiThread(() -> {
            final Instance instance = current;
            if (achievementsDialog != null || instance == null || isFinishing() || isDestroyed()) {
                return;
            }
            final AchievementsView list = new AchievementsView(GamePanel.themed(this), instance, true);
            list.reload();
            achievementsDialog = GamePanel.create(this, R.string.achievements_title, list, () -> {
                achievementsDialog = null;
                nativeAchievementsClosed();
            });
            achievementsDialog.show();
        });
    }

    @SuppressWarnings("unused") // from native code (achievements_android.cpp)
    public void hideAchievements() {
        runOnUiThread(() -> {
            if (achievementsDialog != null) {
                achievementsDialog.dismiss();
            }
        });
    }

    // Achievements (Dragon Age: Origins): the game wrote one (achievements_android.cpp, from the
    // game's thread). It is recorded for the Achievements list in the settings and announced with a
    // banner over the game; one that was unlocked before (a new profile, a second playthrough)
    // is not announced again. The list comes from the game's own default.xex.
    @SuppressWarnings("unused") // from native code (achievements_android.cpp)
    public void onAchievementUnlocked(final int id) {
        final Instance instance = current;
        if (instance == null || !instance.hasAchievements()) return;
        new Thread(() -> {
            try {
                XdbfAchievements.Entry entry = Achievements.find(Achievements.list(instance), id);
                if (entry == null) {
                    Log.w(TAG, "Achievement " + id + " is not in the game's list");
                    return;
                }
                if (!Achievements.markUnlocked(instance, id)) return;
                Log.i(TAG, "Achievement unlocked: " + id + " (" + Achievements.text(entry.name, "en") + ")");
                final String language = Achievements.languageCode(instance);
                runOnUiThread(() -> AchievementToast.show(this, entry, language));
            } catch (java.io.IOException e) {
                Log.w(TAG, "Achievement " + id + ": " + e);
            }
        }, "achievement").start();
    }

    // The in-game display (Instance.hudMode, as in Zomdroid): the "FPS: XX" counter, or the
    // performance bar (fps, CPU, GPU, RAM, thermal) from the launchers. Both count the frames the
    // game presented. userdata/env.txt DAO_PERF_OVERLAY=0 hides either.
    private static native long nativeGetPresentedFrames();

    private android.widget.TextView fpsText;
    private long fpsLastCount = -1, fpsLastTimeMs;
    private PerfOverlayView perfView;
    private PerfSampler perfSampler;
    private HandlerThread perfThread;
    private Handler perfHandler;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable fpsTick = new Runnable() {
        @Override public void run() {
            if (fpsText == null || perfHandler == null) return;
            long frames = nativeGetPresentedFrames(), now = android.os.SystemClock.elapsedRealtime();
            if (fpsLastCount >= 0 && now > fpsLastTimeMs) {
                final long fps = Math.round((frames - fpsLastCount) * 1000.0 / (now - fpsLastTimeMs));
                uiHandler.post(() -> { if (fpsText != null) fpsText.setText("FPS: " + fps); });
            }
            fpsLastCount = frames;
            fpsLastTimeMs = now;
            perfHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable perfTick = new Runnable() {
        @Override public void run() {
            if (perfView == null || perfSampler == null || perfHandler == null) return;
            final PerfSampler.Stats stats = perfSampler.sample(nativeGetPresentedFrames());
            uiHandler.post(() -> { if (perfView != null) perfView.setStats(stats); });
            perfHandler.postDelayed(this, 1000);
        }
    };

    private void setUpPerfOverlay() {
        // getArguments (the game's env) runs later, on SDL's thread: read env.txt here too.
        applyEnvFile(new File(new File(installRoot(this), "userdata"), "env.txt"));
        int mode = current != null ? current.hudMode : Instance.HUD_FULL;
        if ("0".equals(envOverrides.get("DAO_PERF_OVERLAY")) || mode == Instance.HUD_OFF) {
            return;
        }
        float dp = getResources().getDisplayMetrics().density;
        perfThread = new HandlerThread("PerfOverlay");
        perfThread.start();
        perfHandler = new Handler(perfThread.getLooper());
        if (mode == Instance.HUD_FPS) {
            fpsText = new android.widget.TextView(this);
            fpsText.setTextColor(0xFFFFFFFF);
            fpsText.setTextSize(14);
            fpsText.setShadowLayer(3 * dp, 0, 0, 0xFF000000);
            android.widget.RelativeLayout.LayoutParams fl = new android.widget.RelativeLayout.LayoutParams(
                    android.widget.RelativeLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.RelativeLayout.LayoutParams.WRAP_CONTENT);
            fl.addRule(android.widget.RelativeLayout.ALIGN_PARENT_TOP);
            fl.addRule(android.widget.RelativeLayout.ALIGN_PARENT_LEFT);
            fl.setMargins(Math.round(8 * dp), Math.round(4 * dp), 0, 0);
            mLayout.addView(fpsText, fl); // not clickable: touches reach the pad underneath
            perfHandler.postDelayed(fpsTick, 1000);
            return;
        }
        perfView = new PerfOverlayView(this, "VK");
        // SDL's root layout is a RelativeLayout: centre by its rule, not by gravity.
        android.widget.RelativeLayout.LayoutParams lp = new android.widget.RelativeLayout.LayoutParams(
                android.widget.RelativeLayout.LayoutParams.WRAP_CONTENT,
                android.widget.RelativeLayout.LayoutParams.WRAP_CONTENT);
        lp.addRule(android.widget.RelativeLayout.ALIGN_PARENT_TOP);
        lp.addRule(android.widget.RelativeLayout.CENTER_HORIZONTAL);
        lp.setMargins(0, Math.round(4 * dp), 0, 0);
        mLayout.addView(perfView, lp);   // not clickable: touches reach the pad underneath
        perfSampler = new PerfSampler(this);
        perfHandler.postDelayed(perfTick, 1000);
    }

    @Override
    protected void onDestroy() {
        if (gamepadListener != null) {
            android.hardware.input.InputManager input = getSystemService(android.hardware.input.InputManager.class);
            if (input != null) input.unregisterInputDeviceListener(gamepadListener);
            gamepadListener = null;
        }
        surfaceRecoveryPending = false;
        surfaceRecoveryHandler.removeCallbacks(surfaceRecoveryTask);
        super.onDestroy();
        if (perfThread != null) {
            perfThread.quitSafely();
            perfThread = null;
            perfHandler = null;
        }
    }

    /**
     * userdata/env.txt: KEY=VALUE lines set in the game's environment before it starts (the
     * DAO_* switches the headless build takes: DAO_CAPTURE_EVERY, DAO_DUMP_AFTER, DAO_GPU, ...).
     */
    private static final java.util.Map<String, String> envOverrides = new java.util.HashMap<>();

    private static void applyEnvFile(File file) {
        envOverrides.clear();
        if (!file.isFile()) {
            return;
        }
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (line.isEmpty() || line.startsWith("#") || eq <= 0) {
                    continue;
                }
                nativeSetenv(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                envOverrides.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                Log.i(TAG, "env: " + line);
            }
        } catch (java.io.IOException e) {
            Log.w(TAG, "env.txt: " + e);
        }
    }

    /** The instance's folder (game/, userdata/, driver/), or {@code files/dao} without one. */
    static File installRoot(Context context) {
        File root = current != null ? current.root : Instance.daoRoot(context);
        //noinspection ResultOfMethodCallIgnored
        new File(root, "userdata").mkdirs();
        return root;
    }

    /** The instance's settings into the game's environment and its config.toml. */
    private void applyInstanceSettings() {
        if (current == null) return;
        switch (current.sysmem) {
            case Instance.SYSMEM_ON: nativeSetenv("TU_DEBUG", "sysmem"); break;
            case Instance.SYSMEM_OFF: nativeSetenv("TU_DEBUG", ""); break; // set: the library's Adreno 8xx default stays off
            default: break; // the library decides from the GPU
        }
        // Diagnostics for a bug report: the GPU's measurements in the game's log.
        if (current.diagnostics) {
            nativeSetenv("DAO_GPU_STATS", "1");
            nativeSetenv("DAO_GPU_TIMING", "1");
        }
        File config = new File(current.userdata(), "config.toml");
        try {
            XeniaConfig.set(config, "dao_texture_lod_bias", String.valueOf(current.textureLodToUse()));
            // The game's text language, read at its start (both games' runtimes: [game] language).
            XeniaConfig.set(config, "game", "language", "\"" + current.languageToUse() + "\"");
            // Always: it saves GPU work, and the plain scaling it uses looks the same on a phone.
            XeniaConfig.set(config, "dao_present_prerotate", "true");
            // The renderer the settings chose, for the games that have the native one.
            if (current.hasNativeRenderer()) {
                XeniaConfig.set(config, "dao_gpu_renderer", "\"" + current.rendererToUse() + "\"");
            }
            // Mass Effect takes a missing intro movie for a failed disc read and quits at once
            // (XamShowDirtyDiscErrorUI), so the runtime's skip_intro_logos patch, on by default on
            // Android, must stay off for it.
            if (Instance.ME1_TITLE_ID.equals(current.titleId())) {
                XeniaConfig.set(config, "patches", "skip_intro_logos", "false");
            }
            // Dragon Age's character preview (the inventory, the party picker) clears with D3D's
            // Clear rectangles, whose clear values are in their vertices: without them every
            // party member's preview stayed on top of the others (PittePat's PR #23). Only for
            // Dragon Age: State of Decay's and Mass Effect's renderer keeps the shared default.
            if (Instance.DAO_TITLE_ID.equals(current.titleId())) {
                XeniaConfig.set(config, "xdroid360_borrado_d3d_vertices", "1");
            }
            org.json.JSONObject frameRate = current.option("frame_rate");
            String[] key = frameRate != null ? frameRate.optString("config").split("\\.", 2) : new String[0];
            if (key.length == 2 && current.frameRateToUse() > 0) {
                XeniaConfig.set(config, key[0], key[1], String.valueOf(current.frameRateToUse()));
            }
            applyWeakGpuDefaults(config);
        } catch (java.io.IOException e) {
            Log.w(TAG, "config.toml: " + e);
        }
        try {
            InstanceActions.applyPreset(current);
        } catch (java.io.IOException e) {
            Log.w(TAG, "preset: " + e);
        }
        Log.i(TAG, "Instance " + current.id + ": driver " + current.driver + ", sysmem " + current.sysmem
                + ", texture LOD " + current.textureLodToUse() + ", display " + current.hudMode
                + ", language " + current.languageToUse()
                + (current.option("frame_rate") != null ? ", frame rate " + current.frameRateToUse() : "")
                + (current.option("preset") != null ? ", preset " + (current.preset.isEmpty() ? "game's own" : current.preset) : ""));
    }

    /**
     * On a GPU short of an Adreno 8xx (Mali, an older Adreno), a game's first start runs at 30 fps
     * with its heavier effects off: half the GPU's work, so less heat, which on a phone soon costs
     * more speed than anything else. Only before the game first writes its own frame rate into
     * config.toml, so a game already played, and what the player then picks in the game's own
     * Graphics tab, stay as they are. Dragon Age: Origins' keys; its shadows and post-processing
     * are already off on Android.
     */
    private void applyWeakGpuDefaults(File config) throws java.io.IOException {
        if (!Instance.DAO_TITLE_ID.equals(current.titleId())) return;
        String gpu = gpuModel();
        if (gpu.startsWith("Adreno8")) return;
        String text = config.isFile()
                ? new String(java.nio.file.Files.readAllBytes(config.toPath()), java.nio.charset.StandardCharsets.UTF_8) : "";
        if (java.util.regex.Pattern.compile("(?m)^\\s*frame_rate\\s*=").matcher(text).find()) return;
        XeniaConfig.set(config, "video", "frame_rate", "30");
        XeniaConfig.set(config, "video", "depth_of_field", "false");
        Log.i(TAG, "GPU '" + gpu + "' isn't an Adreno 8xx: first start at 30 fps, depth of field off");
    }

    /**
     * The Vulkan driver the instance chose, copied into the app's internal files when it comes
     * from the shared storage (code can't be mapped from there), or null for the phone's own.
     */
    File chosenDriver(File install) {
        return chosenDriver(this, current, install);
    }

    /** The Adreno model from the kernel's GPU driver ("Adreno830v2"), or "" on other GPUs. */
    static String gpuModel() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/sys/class/kgsl/kgsl-3d0/gpu_model"))) {
            String s = r.readLine();
            return s != null ? s.trim() : "";
        } catch (java.io.IOException | SecurityException e) {
            return "";
        }
    }

    /** As above, for an instance (null: the dev entry). */
    static File chosenDriver(Context context, Instance current, File install) {
        String choice = current != null ? current.driver : Instance.DRIVER_CUSTOM;
        if (Instance.DRIVER_AUTO.equals(choice)) {
            // The built-in Turnip on an Adreno 8xx (what it is made for) and 7xx (it draws there too:
            // Adreno 730, Xiaomi 12; the phone's own Adreno driver leaves the native renderer a
            // white screen). Any other GPU (Mali, Xclipse, an older Adreno) gets the phone's own
            // driver unless the player installs one.
            String gpu = gpuModel();
            choice = gpu.startsWith("Adreno8") || gpu.startsWith("Adreno7") ? Instance.DRIVER_BUILTIN : Instance.DRIVER_SYSTEM;
            Log.i(TAG, "Driver auto: GPU '" + gpu + "' -> " + choice);
        }
        if (Instance.DRIVER_SYSTEM.equals(choice)) {
            return null;
        }
        if (Instance.DRIVER_BUILTIN.equals(choice)) {
            File builtin = new File(context.getApplicationInfo().nativeLibraryDir, BUILTIN_DRIVER);
            if (builtin.isFile()) return builtin;
            Log.w(TAG, "No built-in driver in this APK; using the phone's own");
            return null;
        }
        File[] files = new File(install, "driver").listFiles();
        if (files == null) {
            return null;
        }
        for (File file : files) {
            if (file.isFile() && file.getName().endsWith(".so")) {
                return copyToInternal(context, file, current != null && !current.isDev() ? "driver/" + current.id : "driver");
            }
        }
        return null;
    }

    /** A copy of file in the app's internal files/dir (refreshed when the original changes). */
    File copyToInternal(File file, String dir) {
        return copyToInternal(this, file, dir);
    }

    static File copyToInternal(Context context, File file, String dir) {
        File internal = new File(new File(context.getFilesDir(), dir), file.getName());
        if (!internal.isFile() || internal.length() != file.length() || internal.lastModified() < file.lastModified()) {
            try {
                //noinspection ResultOfMethodCallIgnored
                internal.getParentFile().mkdirs();
                java.nio.file.Files.copy(file.toPath(), internal.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.IOException e) {
                Log.e(TAG, "Copying " + file + " failed", e);
                return null;
            }
        }
        return internal;
    }
}

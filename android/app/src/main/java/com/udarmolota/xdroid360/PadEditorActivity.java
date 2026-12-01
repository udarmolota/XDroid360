package com.udarmolota.xdroid360;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ToggleButton;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * The on-screen gamepad's layout editor, outside the game, after DwarfDroid's controls editor
 * (its toolbar and element card, in this launcher's colours). Every element (the buttons, the
 * D-pad, the sticks and the V switch) is dragged into place; a tap on one slides in its card
 * (size, transparency, the same transparency for all) from the side away from it, a tap on empty
 * space slides it out. The toolbar, moved by its grip, resets the layout, sets or clears a
 * background picture (a screenshot to place the buttons against; editor-only), turns grid lines
 * on and off and closes the editor. The layout is the one the game uses (VirtualPadView's
 * preferences).
 */
public class PadEditorActivity extends AppCompatActivity {
    private static final String EDITOR_PREFS = "pad_editor";
    private static final int PICK_BACKGROUND = 1;

    private VirtualPadView pad;
    private View root;
    private ImageView background;
    private View toolbar;
    private MaterialCardView card;
    private TextView cardTitle, sizePercent, transparencyPercent;
    private SeekBar sizeBar, transparencyBar;
    private String cardKey;
    private boolean cardFromLeft;
    private SharedPreferences editorPrefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_pad_editor);
        editorPrefs = getSharedPreferences(EDITOR_PREFS, MODE_PRIVATE);
        root = findViewById(R.id.pad_editor_root);
        background = findViewById(R.id.pad_editor_bg_iv);
        toolbar = findViewById(R.id.pad_editor_toolbar_ll);
        card = findViewById(R.id.pad_editor_card_cv);
        cardTitle = findViewById(R.id.pad_editor_card_title_tv);
        sizePercent = findViewById(R.id.pad_editor_size_percent_tv);
        transparencyPercent = findViewById(R.id.pad_editor_transparency_percent_tv);
        sizeBar = findViewById(R.id.pad_editor_size_sb);
        transparencyBar = findViewById(R.id.pad_editor_transparency_sb);

        pad = new VirtualPadView(this, getIntent().getStringExtra(InstanceActivity.EXTRA_ID));
        pad.sendsToGame = false;
        pad.inLauncherEditor = true;
        pad.setEditorListener(this::onSelected);
        ((FrameLayout) findViewById(R.id.pad_editor_pad_fl)).addView(pad, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        loadBackground();

        // The toolbar.
        setUpToolbarDragging();
        findViewById(R.id.pad_editor_reset_btn).setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                .setMessage(R.string.pad_reset_confirm)
                .setPositiveButton(R.string.pad_reset, (d, w) -> pad.resetLayout())
                .setNegativeButton(android.R.string.cancel, null)
                .show());
        findViewById(R.id.pad_editor_bg_set_btn).setOnClickListener(v -> {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
            try {
                startActivityForResult(pick, PICK_BACKGROUND);
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(this, R.string.pad_background_failed, Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.pad_editor_bg_clear_btn).setOnClickListener(v -> {
            //noinspection ResultOfMethodCallIgnored
            backgroundFile().delete();
            background.setImageDrawable(null);
        });
        // Grid lines: remembered across editor sessions, editor-only; nothing snaps to them.
        ToggleButton grid = findViewById(R.id.pad_editor_grid_tb);
        grid.setChecked(editorPrefs.getBoolean("grid", false));
        pad.setGridVisible(grid.isChecked());
        grid.setOnCheckedChangeListener((b, on) -> {
            pad.setGridVisible(on);
            editorPrefs.edit().putBoolean("grid", on).apply();
        });
        findViewById(R.id.pad_editor_done_btn).setOnClickListener(v -> {
            pad.finishEditing();
            finish();
        });

        // The element's card.
        sizeBar.setMin(Math.round(VirtualPadView.MIN_SCALE * 100));
        sizeBar.setMax(Math.round(VirtualPadView.MAX_SCALE * 100));
        sizeBar.setOnSeekBarChangeListener(new Bar() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user) {
                sizePercent.setText(getString(R.string.pad_percent, progress));
                if (user && cardKey != null) pad.setScale(cardKey, progress / 100f);
            }
        });
        transparencyBar.setOnSeekBarChangeListener(new Bar() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user) {
                transparencyPercent.setText(getString(R.string.pad_percent, progress));
                if (user && cardKey != null) pad.setTransparency(cardKey, progress / 100f);
            }
        });
        Button all = findViewById(R.id.pad_editor_transparency_all_btn);
        all.setOnClickListener(v -> {
            pad.setTransparencyAll(transparencyBar.getProgress() / 100f);
            Toast.makeText(this, R.string.pad_transparency_all_done, Toast.LENGTH_SHORT).show();
        });
        card.setVisibility(View.INVISIBLE);

        hideSystemBars();
        pad.post(pad::startEditing);

        // How-to, on the first visit only.
        if (!editorPrefs.getBoolean("instructions_shown", false)) {
            editorPrefs.edit().putBoolean("instructions_shown", true).apply();
            new MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.pad_editor_help)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        }
    }

    // ---------------------------------------------------------------- the toolbar

    private void setUpToolbarDragging() {
        root.post(() -> {
            float x = editorPrefs.getFloat("toolbar_x", -1), y = editorPrefs.getFloat("toolbar_y", -1);
            if (x < 0 || y < 0) { // first time: top centre, below the V switch
                toolbar.setX((root.getWidth() - toolbar.getWidth()) / 2f);
                toolbar.setY(root.getHeight() * 0.2f);
            } else {
                toolbar.setX(x * root.getWidth());
                toolbar.setY(y * root.getHeight());
            }
            clampToolbar();
        });
        final float[] grab = new float[2];
        findViewById(R.id.pad_editor_grip_tv).setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    grab[0] = e.getRawX() - toolbar.getX();
                    grab[1] = e.getRawY() - toolbar.getY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    toolbar.setX(e.getRawX() - grab[0]);
                    toolbar.setY(e.getRawY() - grab[1]);
                    clampToolbar();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (root.getWidth() > 0 && root.getHeight() > 0) {
                        editorPrefs.edit().putFloat("toolbar_x", toolbar.getX() / root.getWidth())
                                .putFloat("toolbar_y", toolbar.getY() / root.getHeight()).apply();
                    }
                    return true;
                default:
                    return false;
            }
        });
    }

    private void clampToolbar() {
        float maxX = Math.max(0, root.getWidth() - toolbar.getWidth());
        float maxY = Math.max(0, root.getHeight() - toolbar.getHeight());
        toolbar.setX(Math.max(0, Math.min(maxX, toolbar.getX())));
        toolbar.setY(Math.max(0, Math.min(maxY, toolbar.getY())));
    }

    // ---------------------------------------------------------------- an element's card

    /** A tap on an element (null: on empty space): its card slides in from the side away from it. */
    private void onSelected(String key, float cx, float cy) {
        if (key == null) {
            closeCard();
            return;
        }
        boolean fromLeft = cx > root.getWidth() / 2f;
        boolean wasOpen = card.getVisibility() == View.VISIBLE && cardKey != null;
        cardKey = key;
        cardTitle.setText(nameOf(key));
        int scale = Math.round(pad.scaleOf(key) * 100);
        sizeBar.setProgress(scale);
        sizePercent.setText(getString(R.string.pad_percent, scale));
        int transparency = Math.round(pad.transparencyOf(key) * 100);
        transparencyBar.setProgress(transparency);
        transparencyPercent.setText(getString(R.string.pad_percent, transparency));
        if (wasOpen && fromLeft == cardFromLeft) return; // already open on this side
        cardFromLeft = fromLeft;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        lp.gravity = (fromLeft ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL;
        lp.width = Math.round(root.getWidth() * 0.4f);
        card.setLayoutParams(lp);
        card.animate().cancel();
        card.setTranslationX(fromLeft ? -lp.width : lp.width);
        card.animate()
                .withStartAction(() -> card.setVisibility(View.VISIBLE))
                .translationX(0)
                .setDuration(300)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private void closeCard() {
        if (cardKey == null) return;
        cardKey = null;
        pad.clearSelection();
        float endX = cardFromLeft ? -card.getWidth() : card.getWidth();
        card.animate().cancel();
        card.animate()
                .withEndAction(() -> card.setVisibility(View.INVISIBLE))
                .translationX(endX)
                .setDuration(300)
                .setInterpolator(new AccelerateInterpolator())
                .start();
    }

    private String nameOf(String key) {
        if (VirtualPadView.DPAD_KEY.equals(key)) return getString(R.string.pad_dpad);
        if (VirtualPadView.LEFT_KEY.equals(key)) return getString(R.string.pad_left_stick);
        if (VirtualPadView.RIGHT_KEY.equals(key)) return getString(R.string.pad_right_stick);
        if (VirtualPadView.TOGGLE_KEY.equals(key)) return getString(R.string.pad_switch);
        String label = pad.buttonLabel(key);
        return label != null ? getString(R.string.pad_button, label) : key;
    }

    private abstract static class Bar implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar s) {}
        @Override public void onStopTrackingTouch(SeekBar s) {}
    }

    // ---------------------------------------------------------------- the background picture

    private File backgroundFile() {
        return new File(getFilesDir(), "pad_editor_background.jpg");
    }

    private void loadBackground() {
        File f = backgroundFile();
        if (f.isFile()) background.setImageBitmap(BitmapFactory.decodeFile(f.getPath()));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_BACKGROUND || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        if (!saveBackground(data.getData())) {
            Toast.makeText(this, R.string.pad_background_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        loadBackground();
    }

    /** The picked picture, scaled down to about the screen's size, as the editor's background. */
    private boolean saveBackground(Uri uri) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false;
            int longest = Math.max(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels);
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= longest) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bitmap;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                bitmap = BitmapFactory.decodeStream(in, null, opts);
            }
            if (bitmap == null) return false;
            try (FileOutputStream out = new FileOutputStream(backgroundFile())) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
            }
            bitmap.recycle();
            return true;
        } catch (java.io.IOException | SecurityException e) {
            android.util.Log.w("XDroid360", "pad editor background: " + e);
            return false;
        }
    }

    // ---------------------------------------------------------------- the window

    @SuppressWarnings("deprecation") // Android 10 has no WindowInsetsController
    private void hideSystemBars() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            return;
        }
        getWindow().setDecorFitsSystemWindows(false);
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    public void onBackPressed() {
        if (cardKey != null) {
            closeCard();
            return;
        }
        pad.finishEditing();
        super.onBackPressed();
    }
}

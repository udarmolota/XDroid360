package com.udarmolota.xdroid360;

import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.navigation.NavigationView;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The launcher: the installed games (instances) as cards (the game's own splash from the
 * player's disc, Play, settings, more), "Add game" (the player's disc image or game folder,
 * built into a game on the phone: BuildActivity), the builds that haven't finished, and the
 * side menu (driver, saves, the pad's layout, the log, help).
 */
public class LauncherActivity extends AppCompatActivity {
    private final List<Instance> instances = new ArrayList<>();
    private final List<BuildJob> builds = new ArrayList<>();
    private final Map<String, Bitmap> banners = new HashMap<>();
    private RecyclerView.Adapter<Holder> adapter;
    private View empty;
    private DrawerLayout drawer;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // The document pickers, with the game and what to do with the pick (set just before
    // launching). Kept as ids and names in the saved state: Android may restart the launcher
    // while a picker is open (big files, little memory), and the pick comes back to the new one.
    private String pickForId, pickKind, exportForId, dlcForId;
    private static final String PICK_SAVES = "saves", PICK_PAD = "pad", PICK_DRIVER = "driver";
    // "Add game": a disc image, or a folder of packages (by the games' recipes, source.pick).
    private final ActivityResultLauncher<String[]> pickImage =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) build(uri, "file");
            });
    private final ActivityResultLauncher<Uri> pickTree =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri != null) build(uri, "tree");
            });
    private final ActivityResultLauncher<String> exportSaves =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/zip"), uri -> {
                Instance i = instanceById(exportForId);
                if (uri != null && i != null) InstanceActions.exportSaves(this, i, uri);
            });
    private final ActivityResultLauncher<String> exportPad =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"), uri -> {
                Instance i = instanceById(exportForId);
                if (uri != null && i != null) exportPadTo(i, uri);
            });
    private final ActivityResultLauncher<String[]> pickFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                Instance i = instanceById(pickForId);
                Install install = installFor(pickKind);
                if (uri != null && i != null && install != null) {
                    install.run(this, i, uri);
                    refresh();
                }
            });

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("pick_for", pickForId);
        out.putString("pick_kind", pickKind);
        out.putString("export_for", exportForId);
        out.putString("dlc_for", dlcForId);
    }

    /** The game with this id, read again from disk (the list may not be loaded yet), or null. */
    private Instance instanceById(String id) {
        if (id == null) return null;
        for (Instance i : Instance.list(this)) if (i.id.equals(id)) return i;
        return null;
    }

    private static Install installFor(String kind) {
        if (PICK_SAVES.equals(kind)) return InstanceActions::installSaves;
        if (PICK_PAD.equals(kind)) return LauncherActivity::importPadFrom;
        if (PICK_DRIVER.equals(kind)) return InstanceActions::installDriver;
        return null;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) { // a picker's target, if Android restarted the launcher meanwhile
            pickForId = savedInstanceState.getString("pick_for");
            pickKind = savedInstanceState.getString("pick_kind");
            exportForId = savedInstanceState.getString("export_for");
            dlcForId = savedInstanceState.getString("dlc_for");
        }
        setContentView(R.layout.activity_launcher);
        drawer = findViewById(R.id.drawer);
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.inflateMenu(R.menu.menu_launcher);
        toolbar.setNavigationOnClickListener(v -> drawer.openDrawer(GravityCompat.START));
        toolbar.setOnMenuItemClickListener(this::onMenu);

        NavigationView nav = findViewById(R.id.nav);
        nav.setNavigationItemSelectedListener(item -> {
            drawer.closeDrawer(GravityCompat.START);
            return onMenu(item);
        });
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            ((TextView) nav.getHeaderView(0).findViewById(R.id.nav_version)).setText(version);
        } catch (Exception ignored) {
        }
        wireDrawerLinks();
        maybeDailyUpdateCheck();
        if (savedInstanceState == null) maybeShowReleaseNotes();

        empty = findViewById(R.id.empty);
        findViewById(R.id.empty_add).setOnClickListener(v -> addGame());
        findViewById(R.id.empty_help).setOnClickListener(v -> showHow());

        RecyclerView list = findViewById(R.id.instances);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new RecyclerView.Adapter<Holder>() {
            @NonNull
            @Override
            public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_instance, parent, false));
            }

            @Override
            public void onBindViewHolder(@NonNull Holder h, int position) {
                // The builds that haven't finished first, then the games.
                if (position < builds.size()) bind(h, builds.get(position));
                else bind(h, instances.get(position - builds.size()));
            }

            @Override
            public int getItemCount() { return builds.size() + instances.size(); }
        };
        list.setAdapter(adapter);

        bottomNav = findViewById(R.id.bottom_nav);
        bottomNav.setOnItemSelectedListener(this::onBottomNav);
        // The root (fitsSystemWindows) already pads for the system bars; Material's bottom bar
        // would add the navigation bar's height a second time (a gap under it with 3-button
        // navigation).
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(bottomNav, (v, insets) -> insets);
        getOnBackPressedDispatcher().addCallback(this, new androidx.activity.OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                // Back from another tab goes home first; from home it leaves as usual.
                if (bottomNav.getSelectedItemId() != R.id.tab_home) {
                    bottomNav.setSelectedItemId(R.id.tab_home);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });
        if (savedInstanceState == null) launchFromIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        launchFromIntent(intent);
    }

    /**
     * A shortcut's or a frontend's "start this game" (InstanceShortcuts.ACTION_LAUNCH): Play for
     * it, with the usual offer to update first. Handled once: the intent is cleared after.
     */
    private void launchFromIntent(Intent intent) {
        if (intent == null || !InstanceShortcuts.ACTION_LAUNCH.equals(intent.getAction())) return;
        String game = intent.getStringExtra(InstanceShortcuts.EXTRA_GAME);
        setIntent(new Intent(this, LauncherActivity.class));
        Instance i = InstanceShortcuts.find(this, game);
        EventLog.add(this, "launch request for '" + game + "': " + (i != null ? i.id : "no such game"));
        if (i == null) {
            android.widget.Toast.makeText(this, getString(R.string.instance_shortcut_missing, String.valueOf(game)),
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        play(i);
    }

    // -------------------- the bottom bar --------------------

    private com.google.android.material.bottomnavigation.BottomNavigationView bottomNav;
    private boolean projectsFilled;
    /** The Import/Export tab's mode and game. */
    private boolean transferExport;
    private Instance transferFor;

    private boolean onBottomNav(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.tab_controls) {
            // An action, not a tab: the editor opens and the current tab stays selected.
            InstanceActions.choose(this, R.string.nav_pad_editor, instances,
                    i -> startActivity(new Intent(this, PadEditorActivity.class).putExtra(InstanceActivity.EXTRA_ID, i.id)));
            return false;
        }
        View home = findViewById(R.id.home_pane), transfer = findViewById(R.id.transfer_pane),
                projects = findViewById(R.id.projects_pane);
        home.setVisibility(id == R.id.tab_home ? View.VISIBLE : View.GONE);
        transfer.setVisibility(id == R.id.tab_import || id == R.id.tab_export ? View.VISIBLE : View.GONE);
        projects.setVisibility(id == R.id.tab_projects ? View.VISIBLE : View.GONE);
        if (id == R.id.tab_import || id == R.id.tab_export) {
            transferExport = id == R.id.tab_export;
            bindTransfer();
        } else if (id == R.id.tab_projects && !projectsFilled) {
            ProjectsPane.fill(this, findViewById(R.id.projects_reddit), findViewById(R.id.projects_list));
            projectsFilled = true;
        }
        return true;
    }

    /** Import or Export: the game (one radio button each), then its saves and its pad layout. */
    private void bindTransfer() {
        boolean none = instances.isEmpty();
        findViewById(R.id.transfer_none).setVisibility(none ? View.VISIBLE : View.GONE);
        for (int card : new int[] { R.id.transfer_game_card, R.id.transfer_saves_card, R.id.transfer_pad_card }) {
            findViewById(card).setVisibility(none ? View.GONE : View.VISIBLE);
        }
        if (none) {
            findViewById(R.id.transfer_dlc_card).setVisibility(View.GONE);
            return;
        }
        // Which game: a drop-down list. With one game it is chosen; with several none is until the
        // player picks one (a first "Choose a game" row), so nothing goes to a game by default. The
        // game picked before stays picked (refresh() makes new Instance objects: matched by id).
        Instance again = instances.size() == 1 ? instances.get(0) : null;
        for (Instance i : instances) if (transferFor != null && i.id.equals(transferFor.id)) again = i;
        transferFor = again;
        boolean placeholder = instances.size() > 1;
        java.util.List<String> names = new java.util.ArrayList<>();
        if (placeholder) names.add(getString(R.string.transfer_game_pick));
        for (Instance i : instances) names.add(i.name);
        android.widget.Spinner spinner = findViewById(R.id.transfer_game);
        android.widget.ArrayAdapter<String> adapter =
                new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setOnItemSelectedListener(null);
        spinner.setAdapter(adapter);
        int at = transferFor != null ? instances.indexOf(transferFor) + (placeholder ? 1 : 0) : 0;
        spinner.setSelection(at, false);
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                int index = position - (placeholder ? 1 : 0);
                transferFor = index >= 0 && index < instances.size() ? instances.get(index) : null;
                showTransferTargets();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
                transferFor = null;
                showTransferTargets();
            }
        });
        showTransferTargets();
        findViewById(R.id.transfer_dlc).setOnClickListener(v -> {
            if (transferFor == null) return; // no game picked yet
            dlcForId = transferFor.id;
            pickDlc.launch(new String[] { "*/*" });
        });

        ((TextView) findViewById(R.id.transfer_saves_hint)).setText(
                transferExport ? R.string.transfer_saves_export_hint : R.string.transfer_saves_import_hint);
        ((TextView) findViewById(R.id.transfer_pad_hint)).setText(
                transferExport ? R.string.transfer_pad_export_hint : R.string.transfer_pad_import_hint);
        int button = transferExport ? R.string.transfer_export_button : R.string.transfer_import_button;
        ((TextView) findViewById(R.id.transfer_saves)).setText(button);
        ((TextView) findViewById(R.id.transfer_pad)).setText(button);
        findViewById(R.id.transfer_saves).setOnClickListener(v -> {
            if (transferFor == null) return; // no game picked yet
            if (transferExport) exportSavesOf(transferFor);
            else pick(transferFor, PICK_SAVES);
        });
        findViewById(R.id.transfer_pad).setOnClickListener(v -> {
            if (transferFor == null) return; // no game picked yet
            if (transferExport) {
                exportForId = transferFor.id;
                exportPad.launch(padFileName(transferFor));
            } else {
                pick(transferFor, PICK_PAD);
            }
        });
    }

    // -------------------- Dragon Age's downloadable content (Import tab) --------------------

    private final ActivityResultLauncher<String[]> pickDlc =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                Instance i = instanceById(dlcForId);
                if (i == null) i = onlyDao(); // no id kept: the one Dragon Age, if there's one
                if (uris != null && !uris.isEmpty() && i != null) installDlc(i, uris);
            });

    private Instance onlyDao() {
        Instance found = null;
        for (Instance i : Instance.list(this)) {
            if (!Instance.DAO_TITLE_ID.equals(i.titleId())) continue;
            if (found != null) return null;
            found = i;
        }
        return found;
    }

    /** What depends on the game picked: the buttons work only once one is, and the DLC card. */
    private void showTransferTargets() {
        boolean picked = transferFor != null;
        for (int button : new int[] { R.id.transfer_saves, R.id.transfer_pad }) {
            findViewById(button).setEnabled(picked);
        }
        showDlcCard();
    }

    /** The DLC card: on Import, for the games with DLC to add (Dragon Age: Origins, Mass Effect). */
    private void showDlcCard() {
        boolean dlc = DlcInstaller.supports(transferFor);
        findViewById(R.id.transfer_dlc_card).setVisibility(!transferExport && dlc ? View.VISIBLE : View.GONE);
        if (dlc) {
            boolean me1 = Instance.ME1_TITLE_ID.equals(transferFor.titleId());
            ((TextView) findViewById(R.id.transfer_dlc_hint)).setText(me1 ? R.string.transfer_dlc_hint_me1 : R.string.transfer_dlc_hint);
        }
    }

    /** Installs the picked packages in the background, with a progress dialog, then says what happened. */
    private void installDlc(Instance instance, java.util.List<Uri> uris) {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        LinearProgressIndicator bar = new LinearProgressIndicator(this);
        bar.setIndeterminate(true);
        TextView what = new TextView(this);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(what);
        box.addView(bar);
        androidx.appcompat.app.AlertDialog dialog = new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dlc_working)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (d, w) -> cancelled.set(true))
                .show();
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        new Thread(() -> {
            DlcInstaller.Result r = DlcInstaller.install(getApplicationContext(), instance, uris, (name, fraction) ->
                    ui.post(() -> {
                        what.setText(name);
                        if (fraction < 0) {
                            bar.setIndeterminate(true);
                        } else {
                            bar.setIndeterminate(false);
                            bar.setProgressCompat((int) (fraction * 1000), false);
                        }
                    }), cancelled);
            ui.post(() -> {
                // Android may have recreated this activity while the files were copied (low memory):
                // its window, and the progress dialog's, are gone, and dismissing it would crash.
                // The install itself has finished; the new activity shows the game as it now is.
                if (isFinishing() || isDestroyed()) return;
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                dialog.dismiss();
                if (cancelled.get()) return;
                com.google.android.material.dialog.MaterialAlertDialogBuilder done =
                        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                                .setTitle(R.string.dlc_done)
                                .setMessage(dlcSummary(r));
                if (r.updateInstalled > 0) {
                    // The game is built with the title update's code: "Update game" now, or later.
                    done.setPositiveButton(R.string.instance_update, (d, w) -> InstanceActions.update(this, instance))
                            .setNegativeButton(R.string.dlc_later, null);
                } else {
                    done.setPositiveButton(android.R.string.ok, null);
                }
                done.show();
            });
        }, "dlc-install").start();
    }

    private String dlcSummary(DlcInstaller.Result r) {
        if (r.nothingFound()) return getString(R.string.dlc_nothing);
        StringBuilder s = new StringBuilder();
        if (r.updateInstalled > 0) line(s, getString(R.string.dlc_update_installed, r.updateInstalled));
        else if (r.updateAlready) line(s, getString(R.string.dlc_update_already));
        else if (r.updateUnknown) line(s, getString(R.string.dlc_update_unknown));
        else if (r.updateOtherEdition) line(s, getString(R.string.dlc_update_other));
        else if (r.updateNotNeeded) line(s, getString(R.string.dlc_update_not_needed));
        if (!r.installed.isEmpty()) line(s, getString(R.string.dlc_installed, String.join(", ", r.installed)));
        if (!r.already.isEmpty()) line(s, getString(R.string.dlc_already, String.join(", ", r.already)));
        if (!r.needUpdate.isEmpty()) line(s, getString(R.string.dlc_need_update, String.join(", ", r.needUpdate)));
        if (!r.failed.isEmpty()) line(s, getString(R.string.dlc_failed, String.join("; ", r.failed)));
        return s.toString();
    }

    private static void line(StringBuilder s, String text) {
        if (s.length() > 0) s.append("\n\n");
        s.append(text);
    }

    private static String padFileName(Instance i) {
        String game = Instance.DAO_TITLE_ID.equals(i.titleId()) ? "DAO"
                : Instance.SOD_TITLE_ID.equals(i.titleId()) ? "SoD" : i.titleId();
        return game + "-gamepad.json";
    }

    private void exportPadTo(Instance i, Uri uri) {
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new java.io.IOException("can't write " + uri);
            out.write(VirtualPadView.exportLayout(this, i.id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            android.widget.Toast.makeText(this, R.string.pad_exported, android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            android.widget.Toast.makeText(this, e.toString(), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static void importPadFrom(LauncherActivity a, Instance i, Uri uri) {
        String json;
        try (java.io.InputStream in = a.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("can't read " + uri);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0 && out.size() < (1 << 20)) out.write(b, 0, n);
            json = out.toString("UTF-8");
        } catch (java.io.IOException e) {
            android.widget.Toast.makeText(a, e.toString(), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        boolean ok = VirtualPadView.importLayout(a, i.id, json);
        android.widget.Toast.makeText(a, ok ? R.string.pad_imported : R.string.pad_import_bad,
                android.widget.Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        instances.clear();
        instances.addAll(Instance.list(this));
        builds.clear();
        builds.addAll(BuildJob.unfinished(this));
        adapter.notifyDataSetChanged();
        empty.setVisibility(instances.isEmpty() && builds.isEmpty() ? View.VISIBLE : View.GONE);
        InstanceShortcuts.publish(this, instances, banners);
        if (findViewById(R.id.transfer_pane).getVisibility() == View.VISIBLE) bindTransfer();
    }

    /** A game being built (or whose build stopped): its build screen, or delete. */
    private void bind(Holder h, BuildJob job) {
        h.name.setText(job.name);
        h.details.setText(BuildService.isRunning(job.id) ? R.string.build_running : R.string.build_unfinished);
        h.banner.setImageBitmap(null);
        h.settings.setVisibility(View.GONE);
        h.play.setVisibility(View.GONE);
        h.updateBadge.setVisibility(View.GONE);
        h.achievements.setVisibility(View.GONE);
        View.OnClickListener open = v -> startActivity(new Intent(this, BuildActivity.class)
                .putExtra(BuildActivity.EXTRA_JOB, job.id));
        h.banner.setOnClickListener(open);
        h.itemView.setOnClickListener(open);
        h.more.setOnClickListener(open);
    }

    private void bind(Holder h, Instance i) {
        h.settings.setVisibility(View.VISIBLE);
        // Dragon Age: Origins: the achievements list, under Play and Settings (PittePat's PR #23).
        boolean hasAchievements = Achievements.supported(i);
        h.achievements.setVisibility(hasAchievements ? View.VISIBLE : View.GONE);
        h.achievements.setOnClickListener(hasAchievements ? v -> startActivity(
                new Intent(this, AchievementsActivity.class).putExtra(InstanceActivity.EXTRA_ID, i.id)) : null);
        h.play.setVisibility(View.VISIBLE);
        h.itemView.setOnClickListener(null);
        h.name.setText(i.name);
        h.details.setText(i.cardLabel(this));
        Recipe newer = i.newerProfile(this);
        h.updateBadge.setVisibility(newer != null ? View.VISIBLE : View.GONE);
        if (newer != null) {
            h.updateBadge.setText(getString(R.string.instance_update_available, newer.version()));
            h.updateBadge.setOnClickListener(v -> InstanceActions.update(this, i));
        }
        Bitmap b = banners.get(i.id);
        h.banner.setImageBitmap(b);
        if (b == null) {
            new Thread(() -> {
                Bitmap made = Banner.load(this, i);
                if (made != null) ui.post(() -> {
                    banners.put(i.id, made);
                    int at = instances.indexOf(i);
                    if (at >= 0) adapter.notifyItemChanged(at);
                });
            }).start();
        }
        h.play.setOnClickListener(v -> play(i));
        h.banner.setOnClickListener(v -> play(i));
        h.settings.setOnClickListener(v -> startActivity(
                new Intent(this, InstanceActivity.class).putExtra(InstanceActivity.EXTRA_ID, i.id)));
        h.more.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, v);
            menu.inflate(R.menu.menu_instance);
            menu.setOnMenuItemClickListener(item -> {
                int id = item.getItemId();
                if (id == R.id.instance_update) InstanceActions.update(this, i);
                else if (id == R.id.instance_storage) StorageProvider.open(this, i.root);
                else if (id == R.id.instance_shortcut) InstanceShortcuts.pin(this, i, banners.get(i.id));
                else if (id == R.id.instance_delete) InstanceActions.confirmDelete(this, i, this::refresh);
                return true;
            });
            menu.show();
        });
    }

    /**
     * Starts the game; first, when the APK carries a newer profile than the game was built from,
     * offers Update game (players miss the card's line and keep playing the old one). Asked once
     * per new profile: after "Play anyway" only the card's badge stays.
     */
    private void play(Instance i) {
        Recipe newer = i.newerProfile(this);
        String stamp = newer != null ? newer.stamp().toString() : "";
        if (newer == null || stamp.equals(i.updateSkipped)) {
            startGame(i);
            return;
        }
        String from = i.profileVersion(), to = newer.version();
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.instance_update_offer_title)
                .setMessage(getString(R.string.instance_update_offer_text,
                        from.isEmpty() || from.equals(to) ? to : from + " → " + to))
                .setNegativeButton(R.string.instance_play_anyway, (d, w) -> {
                    i.updateSkipped = stamp;
                    try {
                        i.save();
                    } catch (java.io.IOException e) {
                        android.util.Log.w("XDroid360", "instance.json: " + e);
                    }
                    startGame(i);
                })
                .setPositiveButton(R.string.instance_update_go, (d, w) -> InstanceActions.updateNow(this, i))
                .show();
    }

    private void startGame(Instance i) {
        startActivity(new Intent(this, GameActivity.class).putExtra(InstanceActivity.EXTRA_ID, i.id));
    }

    private boolean onMenu(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_add || id == R.id.nav_add) addGame();
        else if (id == R.id.action_help || id == R.id.nav_how) showHow();
        else if (id == R.id.nav_driver) InstanceActions.choose(this, R.string.nav_install_driver, instances,
                i -> pick(i, PICK_DRIVER));
        else if (id == R.id.nav_bug) bugReport(instances.isEmpty() ? null : instances.get(0));
        else if (id == R.id.nav_about) showAbout();
        else return false;
        return true;
    }

    private interface Install { void run(LauncherActivity a, Instance i, Uri uri); }

    private void pick(Instance i, String kind) {
        pickForId = i.id;
        pickKind = kind;
        pickFile.launch(new String[] { "*/*" });
    }

    private void exportSavesOf(Instance i) {
        exportForId = i.id;
        exportSaves.launch(InstanceActions.savesFileName(i));
    }

    private void bugReport(Instance i) {
        Intent intent = new Intent(this, BugReportActivity.class);
        if (i != null) intent.putExtra(InstanceActivity.EXTRA_ID, i.id);
        startActivity(intent);
    }

    /** "Add game": the game's name, then its file. */
    private void addGame() {
        List<Recipe> games = Toolchain.profiles(this);
        if (games.isEmpty() || !Toolchain.present(this)) {
            new MaterialAlertDialogBuilder(this).setTitle(R.string.launcher_add).setMessage(R.string.build_no_toolchain)
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        // Only the games' names: every game comes as a file (a disc image, or a .zip), and the
        // card after the pick says which game it is. (A folder pick, pickTree, is kept in code.)
        if (games.size() == 1) {
            pickImage.launch(new String[] { "*/*" });
            return;
        }
        String[] names = new String[games.size()];
        for (int i = 0; i < names.length; i++) names[i] = games.get(i).title();
        new MaterialAlertDialogBuilder(this).setTitle(R.string.launcher_add)
                .setItems(names, (d, which) -> pickImage.launch(new String[] { "*/*" }))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void build(Uri uri, String pick) {
        startActivity(new Intent(this, BuildActivity.class).putExtra(BuildActivity.EXTRA_URI, uri)
                .putExtra(BuildActivity.EXTRA_PICK, pick));
    }

    // ---------------------------------------------------------------- the drawer's link row

    private static final String LINK_PREFS = "launcher_links";
    private static final String RELEASES_API = "https://api.github.com/repos/udarmolota/XDroid360/releases/latest";

    /** Wiki, GitHub (the version check), Reddit and Support at the drawer's bottom. */
    private void wireDrawerLinks() {
        findViewById(R.id.link_wiki).setOnClickListener(v -> {
            drawer.closeDrawer(GravityCompat.START);
            startActivity(new Intent(this, WikiActivity.class));
        });
        findViewById(R.id.link_github).setOnClickListener(v -> {
            drawer.closeDrawer(GravityCompat.START);
            checkForUpdates();
        });
        findViewById(R.id.link_reddit).setOnClickListener(v -> {
            drawer.closeDrawer(GravityCompat.START);
            openUrl(getString(R.string.url_reddit));
        });
        findViewById(R.id.link_donate).setOnClickListener(v -> {
            drawer.closeDrawer(GravityCompat.START);
            showLinkDialog(R.string.donate_title, getString(R.string.donate_message));
        });
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            android.widget.Toast.makeText(this, url, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** A dialog whose web addresses are links (the Support text). */
    private void showLinkDialog(int title, String message) {
        android.text.SpannableString s = new android.text.SpannableString(message);
        android.text.util.Linkify.addLinks(s, android.text.util.Linkify.WEB_URLS);
        AlertDialog dialog = new MaterialAlertDialogBuilder(this).setTitle(title).setMessage(s)
                .setPositiveButton(android.R.string.ok, null).create();
        dialog.show();
        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) messageView.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
    }

    /**
     * "What's new", once per installed version: after an update and after a fresh install too
     * (a clean install is a common way to update), as in RimDroid. The text ships in strings.xml,
     * so it needs no network.
     */
    private void maybeShowReleaseNotes() {
        String current = installedVersion();
        android.content.SharedPreferences prefs = getSharedPreferences(LINK_PREFS, MODE_PRIVATE);
        if (current.equals(prefs.getString("release_notes_shown_for", ""))) return;
        prefs.edit().putString("release_notes_shown_for", current).apply();
        // getText, not getString: the text carries <b>/<i> markup.
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.release_notes_title, current))
                .setMessage(getText(R.string.release_notes_body))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private String installedVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** The latest release's tag on GitHub, or null with the reason in error[0]. */
    private static String fetchLatestTag(String[] error) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(RELEASES_API).openConnection();
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            int code = c.getResponseCode();
            if (code != 200) {
                error[0] = code == 404 ? "no release yet" : "GitHub " + code;
                return null;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            String tag = new JSONObject(out.toString("UTF-8")).optString("tag_name", "");
            if (tag.isEmpty()) {
                error[0] = "no tag";
                return null;
            }
            return tag;
        } catch (Exception e) {
            error[0] = e.getClass().getSimpleName();
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** GitHub's tap: ask GitHub now and say how the installed version compares. */
    private void checkForUpdates() {
        android.widget.Toast.makeText(this, R.string.update_checking, android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String[] error = new String[1];
            String latest = fetchLatestTag(error);
            if (latest != null) getSharedPreferences(LINK_PREFS, MODE_PRIVATE).edit().putString("latest_tag", latest).apply();
            ui.post(() -> {
                refreshUpdateBadge();
                showUpdateDialog(latest, error[0]);
            });
        }, "xdroid360-update-check").start();
    }

    private void showUpdateDialog(String latest, String error) {
        if (isFinishing() || isDestroyed()) return;
        String installed = installedVersion();
        StringBuilder msg = new StringBuilder(getString(R.string.update_installed, installed));
        if (latest == null) {
            msg.append("\n\n").append(getString(R.string.update_failed, error));
        } else {
            msg.append('\n').append(getString(R.string.update_latest, latest)).append("\n\n")
                    .append(getString(compareVersions(latest, installed) > 0 ? R.string.update_available : R.string.update_up_to_date));
        }
        new MaterialAlertDialogBuilder(this).setTitle(R.string.update_title).setMessage(msg)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.update_open, (d, w) -> openUrl(getString(R.string.url_github_releases)))
                .show();
    }

    /** Numeric compare of dotted versions ("0.1.10" > "0.1.3", a leading v ignored): >0 if a is newer. */
    static int compareVersions(String a, String b) {
        String[] pa = a.replaceFirst("^[vV]", "").split("[.\\-+ _]");
        String[] pb = b.replaceFirst("^[vV]", "").split("[.\\-+ _]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int x = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int y = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** The red dot on GitHub's icon: the last tag seen is newer than this launcher. */
    private void refreshUpdateBadge() {
        View dot = findViewById(R.id.update_dot);
        if (dot == null) return;
        String tag = getSharedPreferences(LINK_PREFS, MODE_PRIVATE).getString("latest_tag", "");
        dot.setVisibility(!tag.isEmpty() && compareVersions(tag, installedVersion()) > 0 ? View.VISIBLE : View.GONE);
    }

    /**
     * Once a day at start, ask GitHub for the latest release, for the dot. The day is recorded
     * before asking, so a phone offline still tries at most once a day; the tag is compared with
     * the installed version each time, so the dot goes once the launcher is updated.
     */
    private void maybeDailyUpdateCheck() {
        refreshUpdateBadge();
        android.content.SharedPreferences prefs = getSharedPreferences(LINK_PREFS, MODE_PRIVATE);
        String today = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(new java.util.Date());
        if (today.equals(prefs.getString("check_day", ""))) return;
        prefs.edit().putString("check_day", today).apply();
        new Thread(() -> {
            String latest = fetchLatestTag(new String[1]);
            if (latest == null) return;
            getSharedPreferences(LINK_PREFS, MODE_PRIVATE).edit().putString("latest_tag", latest).apply();
            ui.post(this::refreshUpdateBadge);
        }, "xdroid360-daily-update-check").start();
    }

    private void showHow() {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.launcher_how).setMessage(R.string.launcher_how_text)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    private void showAbout() {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.app_name).setMessage(R.string.about_text)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(R.string.about_licenses, (d, w) -> showLicenses())
                .setNeutralButton("GitHub", (d, w) -> startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/udarmolota/XDroid360"))))
                .show();
    }

    /** The third-party components and their licences (NOTICE.md; the full texts are in the
     *  licenses/ folders of the kit and the game profiles the APK carries). */
    private void showLicenses() {
        new MaterialAlertDialogBuilder(this).setTitle(R.string.about_licenses)
                .setMessage(R.string.about_licenses_text)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final TextView name, details, updateBadge;
        final ImageView banner;
        final View play, settings, more, achievements;

        Holder(View v) {
            super(v);
            name = v.findViewById(R.id.name);
            details = v.findViewById(R.id.details);
            updateBadge = v.findViewById(R.id.update_badge);
            banner = v.findViewById(R.id.banner);
            play = v.findViewById(R.id.play);
            settings = v.findViewById(R.id.settings);
            more = v.findViewById(R.id.more);
            achievements = v.findViewById(R.id.achievements);
        }
    }
}

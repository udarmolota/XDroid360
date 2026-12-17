package com.udarmolota.xdroid360;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** What the launcher does to an instance from its card, its settings and the side menu. */
final class InstanceActions {
    private InstanceActions() {}

    /** Asks which instance when there are several; runs at once with one. */
    static void choose(Activity a, int title, List<Instance> instances, java.util.function.Consumer<Instance> then) {
        if (instances.isEmpty()) {
            Toast.makeText(a, R.string.launcher_empty_title, Toast.LENGTH_LONG).show();
            return;
        }
        if (instances.size() == 1) {
            then.accept(instances.get(0));
            return;
        }
        String[] names = new String[instances.size()];
        for (int i = 0; i < names.length; i++) names[i] = instances.get(i).name;
        new MaterialAlertDialogBuilder(a).setTitle(title)
                .setItems(names, (d, which) -> then.accept(instances.get(which)))
                .show();
    }

    /** A driver .so, or the first .so in a .zip (Adreno Tools packages), as the instance's custom driver. */
    static void installDriver(Activity a, Instance instance, Uri uri) {
        File dir = instance.driverDir();
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String name = displayName(a, uri);
            File target = null;
            if (name != null && name.toLowerCase().endsWith(".zip")) {
                try (InputStream in = a.getContentResolver().openInputStream(uri); ZipInputStream zip = new ZipInputStream(in)) {
                    ZipEntry e;
                    while ((e = zip.getNextEntry()) != null) {
                        if (!e.isDirectory() && e.getName().endsWith(".so")) {
                            clearDrivers(dir);
                            target = new File(dir, new File(e.getName()).getName());
                            copy(zip, target);
                            break;
                        }
                    }
                }
            } else {
                clearDrivers(dir);
                target = new File(dir, name != null && name.endsWith(".so") ? name : "libvulkan_custom.so");
                try (InputStream in = a.getContentResolver().openInputStream(uri)) {
                    copy(in, target);
                }
            }
            if (target == null) {
                Toast.makeText(a, R.string.driver_not_found, Toast.LENGTH_LONG).show();
                return;
            }
            instance.driver = Instance.DRIVER_CUSTOM;
            instance.save();
            Toast.makeText(a, a.getString(R.string.driver_installed, target.getName()), Toast.LENGTH_LONG).show();
        } catch (IOException e) {
            Toast.makeText(a, e.toString(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Saves from a .zip: the folders of userdata/content/<title ID>/00000001 (from DAORecomp on a
     * PC, or another instance), with or without that path in the zip.
     */
    static void installSaves(Activity a, Instance instance, Uri uri) {
        File saves = savesDir(instance);
        int files = 0;
        try (InputStream in = a.getContentResolver().openInputStream(uri); ZipInputStream zip = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                int at = name.indexOf("00000001/");
                String rel = at >= 0 ? name.substring(at + "00000001/".length()) : name;
                if (rel.isEmpty() || rel.contains("..")) continue;
                File target = new File(saves, rel);
                //noinspection ResultOfMethodCallIgnored
                target.getParentFile().mkdirs();
                copy(zip, target);
                files++;
            }
            Toast.makeText(a, a.getString(R.string.saves_installed, files), Toast.LENGTH_LONG).show();
        } catch (IOException e) {
            Toast.makeText(a, e.toString(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Xenia's shader and pipeline storage (userdata/shader_cache/shaders/shareable: the guest
     * shaders and the pipeline descriptions, not driver-specific) from another instance of the
     * same game (same title ID), so a new one starts warm: no stutter and no skipped one-time
     * draws (the HUD portraits) while the first sessions fill its own. Returns the files copied.
     */
    static int copyShaderCache(Instance from, Instance to) throws IOException {
        File src = new File(from.userdata(), "shader_cache/shaders/shareable");
        File dst = new File(to.userdata(), "shader_cache/shaders/shareable");
        File[] files = src.listFiles();
        if (files == null) return 0;
        //noinspection ResultOfMethodCallIgnored
        dst.mkdirs();
        int n = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            File target = new File(dst, f.getName());
            if (target.isFile() && target.length() >= f.length()) continue; // keep the bigger one
            try (InputStream in = new FileInputStream(f)) {
                copy(in, target);
            }
            n++;
        }
        return n;
    }

    /** The other instance of the same game with the biggest shader cache, or null. */
    static Instance warmestOther(List<Instance> all, Instance self) {
        Instance best = null;
        long bestSize = 0;
        for (Instance i : all) {
            if (i.id.equals(self.id) || !i.titleId().equals(self.titleId())) continue;
            long size = 0;
            File[] files = new File(i.userdata(), "shader_cache/shaders/shareable").listFiles();
            if (files != null) for (File f : files) size += f.length();
            if (size > bestSize) {
                best = i;
                bestSize = size;
            }
        }
        return best;
    }

    /** Asks which game to take the shader cache from, then copies it. */
    /**
     * Puts the picked graphics preset in place before the game starts: presets/<id>.cfg copied
     * to options.preset.target (a file under game/ the game reads at boot). The game's own
     * settings ("") mean no such file: one the launcher wrote is removed, and a file the game
     * itself shipped there is kept aside (.orig) while a preset is in use, then put back.
     */
    static void applyPreset(Instance instance) throws IOException {
        org.json.JSONObject o = instance.option("preset");
        if (o == null) return;
        String path = o.optString("target");
        if (!path.startsWith("game/") || path.contains("..")) return;
        File target = new File(instance.root, path);
        File orig = new File(target.getPath() + ".orig");
        File preset = instance.preset.isEmpty() ? null : new File(instance.presetsDir(), instance.preset + ".cfg");
        if (preset != null && preset.isFile()) {
            if (!instance.presetWritten && target.isFile() && !orig.exists() && !target.renameTo(orig)) {
                throw new IOException("can't keep " + target + " aside");
            }
            try (InputStream in = new FileInputStream(preset)) {
                copy(in, target);
            }
            if (!instance.presetWritten) {
                instance.presetWritten = true;
                instance.save();
            }
        } else if (instance.presetWritten) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            if (orig.isFile() && !orig.renameTo(target)) throw new IOException("can't restore " + target);
            instance.presetWritten = false;
            instance.save();
        }
    }

    /** The instance's saves folder (the game's save content, user 1). */
    static File savesDir(Instance instance) {
        return new File(instance.userdata(), "content/" + instance.titleId() + "/00000001");
    }

    /** The saves as a .zip into the document the player picked (CreateDocument). */
    static void exportSaves(Activity a, Instance instance, Uri uri) {
        File saves = savesDir(instance);
        int files = 0;
        try (OutputStream out = a.getContentResolver().openOutputStream(uri);
             java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
            files = addTree(zip, saves, "content/" + instance.titleId() + "/00000001/");
        } catch (IOException e) {
            Toast.makeText(a, e.toString(), Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(a, a.getString(R.string.saves_exported, files), Toast.LENGTH_LONG).show();
    }

    static String savesFileName(Instance instance) {
        String t = instance.titleId();
        String game = Instance.DAO_TITLE_ID.equals(t) ? "DAO" : Instance.DA2_TITLE_ID.equals(t) ? "DA2"
                : Instance.SOD_TITLE_ID.equals(t) ? "SoD" : Instance.ME1_TITLE_ID.equals(t) ? "ME1" : t;
        return game + "-saves-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT).format(new java.util.Date()) + ".zip";
    }

    static int addTree(java.util.zip.ZipOutputStream zip, File dir, String prefix) throws IOException {
        int n = 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        java.util.Arrays.sort(children);
        for (File c : children) {
            if (c.isDirectory()) {
                n += addTree(zip, c, prefix + c.getName() + "/");
            } else {
                zip.putNextEntry(new ZipEntry(prefix + c.getName()));
                try (InputStream in = new FileInputStream(c)) {
                    byte[] b = new byte[1 << 16];
                    int r;
                    while ((r = in.read(b)) > 0) zip.write(b, 0, r);
                }
                zip.closeEntry();
                n++;
            }
        }
        return n;
    }

    static void shareLog(Activity a, Instance instance) {
        File log = new File(instance.userdata(), "dao.log");
        if (!log.isFile()) {
            Toast.makeText(a, R.string.instance_no_log, Toast.LENGTH_LONG).show();
            return;
        }
        try {
            File shared = new File(new File(a.getCacheDir(), "logs"), "dao-" + instance.id + ".log");
            //noinspection ResultOfMethodCallIgnored
            shared.getParentFile().mkdirs();
            try (InputStream in = new FileInputStream(log)) {
                copy(in, shared);
            }
            Uri uri = FileProvider.getUriForFile(a, a.getPackageName() + ".files", shared);
            a.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), a.getString(R.string.instance_export_log)));
        } catch (IOException e) {
            Toast.makeText(a, e.toString(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Builds an existing game again for this launcher's profile: its build job runs once more
     * over the kept game files (the extract step's marker) and, while the profile's game-code
     * inputs are the same, the kept compiled code (RecipeRunner.keepForUpdate). The instance's
     * settings, user data and saves stay (BuildService.finish).
     */
    static void update(Activity a, Instance instance) {
        BuildJob job = updateJob(a, instance);
        if (job == null) return;
        new MaterialAlertDialogBuilder(a)
                .setTitle(R.string.instance_update)
                .setMessage(a.getString(R.string.instance_update_text, instance.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.instance_update_go, (d, w) -> startUpdate(a, job))
                .show();
    }

    /** Update game without its own question: the player already chose it (the update offer on Play). */
    static void updateNow(Activity a, Instance instance) {
        BuildJob job = updateJob(a, instance);
        if (job != null) startUpdate(a, job);
    }

    /** The game's build job when it can be updated now; else says why and returns null. */
    private static BuildJob updateJob(Activity a, Instance instance) {
        BuildJob job = instance.isDev() ? null : BuildJob.load(a, instance.id);
        if (job == null) {
            Toast.makeText(a, R.string.instance_update_unavailable, Toast.LENGTH_LONG).show();
            return null;
        }
        if (BuildService.busy()) {
            Toast.makeText(a, R.string.build_busy, Toast.LENGTH_LONG).show();
            return null;
        }
        return job;
    }

    private static void startUpdate(Activity a, BuildJob job) {
        job.state = BuildJob.RUNNING;
        job.errorCode = job.errorDetail = job.failedStep = "";
        try {
            job.save(a);
        } catch (IOException e) {
            Toast.makeText(a, e.toString(), Toast.LENGTH_LONG).show();
            return;
        }
        BuildService.start(a, job.id);
        a.startActivity(new Intent(a, BuildActivity.class).putExtra(BuildActivity.EXTRA_JOB, job.id));
    }

    static void confirmDelete(Activity a, Instance instance, Runnable after) {
        new MaterialAlertDialogBuilder(a)
                .setMessage(a.getString(R.string.instance_delete_confirm, instance.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.instance_delete_go, (d, w) -> {
                    EventLog.add(a, "game " + instance.id + " deleted (" + instance.name + ", " + instance.buildLabel() + ")");
                    instance.delete(a);
                    after.run();
                })
                .show();
    }

    private static void clearDrivers(File dir) {
        File[] old = dir.listFiles();
        if (old != null) {
            for (File f : old) {
                if (f.getName().endsWith(".so")) //noinspection ResultOfMethodCallIgnored
                    f.delete();
            }
        }
    }

    static String displayName(Activity a, Uri uri) {
        try (android.database.Cursor c = a.getContentResolver().query(uri,
                new String[] { android.provider.OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment();
    }

    private static void copy(InputStream in, File target) throws IOException {
        try (OutputStream out = new FileOutputStream(target)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }
}

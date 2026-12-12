package com.udarmolota.xdroid360;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.widget.Toast;

import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Starting a game straight away, as emulators allow (after RimDroid's and Zomdroid's
 * InstanceShortcuts): a home-screen shortcut per game from the card's ⋮ menu, the games as the app
 * icon's long-press actions, and the same intent for frontends (ES-DE, Beacon, Lumen):
 * <pre>
 *   action  com.udarmolota.xdroid360.LAUNCH_GAME
 *   extra   game = the game's id (instance.json's folder, i...) or its name as the card shows it
 * </pre>
 * to the launcher's main activity, which presses Play for it (with the usual offer to update first).
 */
final class InstanceShortcuts {
    static final String ACTION_LAUNCH = "com.udarmolota.xdroid360.LAUNCH_GAME";
    static final String EXTRA_GAME = "game";
    private static final int MAX_DYNAMIC = 4;
    private static final int ICON_PX = 192;

    private InstanceShortcuts() {}

    static Intent launchIntent(Context context, Instance i) {
        return new Intent(context, LauncherActivity.class)
                .setAction(ACTION_LAUNCH)
                .putExtra(EXTRA_GAME, i.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    /** The game an intent names: by id first, then by name (case ignored); null if none. */
    static Instance find(Context context, String game) {
        if (game == null || game.trim().isEmpty()) return null;
        String g = game.trim();
        List<Instance> all = Instance.list(context);
        for (Instance i : all) if (i.id.equals(g)) return i;
        for (Instance i : all) if (i.name != null && i.name.toLowerCase(Locale.ROOT).equals(g.toLowerCase(Locale.ROOT))) return i;
        return null;
    }

    /** The game's banner cut to a square, or the launcher's icon without one. */
    private static IconCompat icon(Context context, Bitmap banner) {
        if (banner == null || banner.getWidth() <= 0 || banner.getHeight() <= 0) {
            return IconCompat.createWithResource(context, R.mipmap.ic_launcher);
        }
        int side = Math.min(banner.getWidth(), banner.getHeight());
        Bitmap square = Bitmap.createBitmap(banner, (banner.getWidth() - side) / 2, (banner.getHeight() - side) / 2, side, side);
        return IconCompat.createWithBitmap(Bitmap.createScaledBitmap(square, ICON_PX, ICON_PX, true));
    }

    private static ShortcutInfoCompat shortcut(Context context, Instance i, Bitmap banner) {
        return new ShortcutInfoCompat.Builder(context, "game:" + i.id)
                .setShortLabel(i.name)
                .setLongLabel(context.getString(R.string.instance_shortcut_long, i.name))
                .setIcon(icon(context, banner))
                .setIntent(launchIntent(context, i))
                .build();
    }

    /** Asks the home screen to pin a shortcut for the game (the system confirms it with the player). */
    static void pin(Context context, Instance i, Bitmap banner) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            Toast.makeText(context, R.string.instance_shortcut_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        ShortcutManagerCompat.requestPinShortcut(context, shortcut(context, i, banner), null);
    }

    /** The app icon's long-press actions: the first few games, with the banners already loaded. Never throws. */
    static void publish(Context context, List<Instance> instances, Map<String, Bitmap> banners) {
        try {
            List<ShortcutInfoCompat> list = new ArrayList<>();
            for (Instance i : instances) {
                if (list.size() >= MAX_DYNAMIC) break;
                if (i.isDev()) continue;
                list.add(shortcut(context, i, banners.get(i.id)));
            }
            ShortcutManagerCompat.setDynamicShortcuts(context, list);
        } catch (RuntimeException e) {
            android.util.Log.w("XDroid360", "dynamic shortcuts: " + e);
        }
    }
}

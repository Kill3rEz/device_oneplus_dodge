/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.settings.display;

import android.content.ComponentName;
import android.content.Context;
import android.hardware.display.ColorDisplayManager;
import android.service.quicksettings.TileService;
import android.util.Log;

import androidx.preference.PreferenceManager;

/**
 * Display saturation (0% to 200%, default 100%). The level belongs to ColorDisplayService, which
 * keeps it per user and applies it at boot. It is the one behind Color saturation in the display
 * settings.
 */
public final class SaturationController {
    private static final String TAG = "SaturationController";
    public static final int MIN = 0;
    public static final int MAX = 200;
    public static final int DEFAULT = 100;

    private static final String KEY_LAST_CUSTOM = "display_saturation_last_custom";
    private static final int FALLBACK_CUSTOM = 130;

    private SaturationController() {}

    public static boolean isSupported(Context context) {
        return ColorDisplayManager.isColorTransformAccelerated(context)
                && manager(context) != null;
    }

    /** The level in use. */
    public static int get(Context context) {
        ColorDisplayManager manager = manager(context);
        return manager == null ? DEFAULT : clamp(manager.getUserSaturationLevel());
    }

    public static boolean set(Context context, int level) {
        ColorDisplayManager manager = manager(context);
        if (manager == null || !manager.setUserSaturationLevel(clamp(level))) {
            Log.w(TAG, "Cannot set the display saturation");
            return false;
        }
        requestTileUpdate(context);
        return true;
    }

    /** Toggles between the default level and the last custom one. */
    public static boolean toggle(Context context) {
        int current = get(context);
        if (current != DEFAULT) {
            rememberCustom(context, current);
            return set(context, DEFAULT);
        }
        return set(context, clamp(PreferenceManager.getDefaultSharedPreferences(context)
                .getInt(KEY_LAST_CUSTOM, FALLBACK_CUSTOM)));
    }

    /**
     * Keeps {@code level} for {@link #toggle}. Separate from {@link #set}, which also gets every
     * step of a slider drag.
     */
    public static void rememberCustom(Context context, int level) {
        if (level == DEFAULT) return;
        PreferenceManager.getDefaultSharedPreferences(context)
                .edit()
                .putInt(KEY_LAST_CUSTOM, level)
                .apply();
    }

    private static ColorDisplayManager manager(Context context) {
        return context.getSystemService(ColorDisplayManager.class);
    }

    private static void requestTileUpdate(Context context) {
        try {
            TileService.requestListeningState(
                    context, new ComponentName(context, SaturationTileService.class));
        } catch (Exception ignored) {
        }
    }

    private static int clamp(int level) {
        return Math.max(MIN, Math.min(MAX, level));
    }
}

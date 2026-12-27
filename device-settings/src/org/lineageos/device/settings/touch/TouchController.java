/*
 * SPDX-FileCopyrightText: 2026 The PenguinOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.device.settings.touch;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import androidx.preference.PreferenceManager;

import vendor.oplus.hardware.touch.IOplusTouch;

/** Touch panel modes through the Oplus touch HAL. */
public final class TouchController {
    private static final String TAG = "TouchController";
    private static final String SERVICE = IOplusTouch.DESCRIPTOR + "/default";

    private static final int DEFAULT_TP_IC_ID = 0;
    private static final int REPORT_RATE_NODE = 182;
    private static final int GLOVE_MODE_ENABLE_NODE = 192;
    private static final String REPORT_RATE_HIGH = "6";

    /** What the HAL answers for a node the panel handles; the others get -1. */
    private static final int NODE_SUPPORTED = 1;

    public static final String KEY_HIGH_POLLING = "touch_high_polling";
    public static final String KEY_GLOVE = "touch_glove_mode";

    private TouchController() {}

    private static IOplusTouch touch() {
        return touch(false);
    }

    /** Never waits for the HAL to start unless asked to: the UI calls this on its thread. */
    private static IOplusTouch touch(boolean wait) {
        try {
            if (!ServiceManager.isDeclared(SERVICE)) return null;
            IBinder binder = wait
                    ? ServiceManager.waitForDeclaredService(SERVICE)
                    : ServiceManager.checkService(SERVICE);
            return binder == null ? null : IOplusTouch.Stub.asInterface(binder);
        } catch (RuntimeException e) {
            Log.w(TAG, "Touch HAL unavailable", e);
            return null;
        }
    }

    /** Blocking; call off the main thread. */
    public static boolean isHighPollingSupported() {
        return supports(REPORT_RATE_NODE);
    }

    /** Blocking; call off the main thread. */
    public static boolean isGloveSupported() {
        return supports(GLOVE_MODE_ENABLE_NODE);
    }

    private static boolean supports(int node) {
        IOplusTouch t = touch();
        if (t == null) return false;
        try {
            return t.isTouchNodeSupport(DEFAULT_TP_IC_ID, node) == NODE_SUPPORTED;
        } catch (Exception e) {
            Log.w(TAG, "Cannot query touch node " + node, e);
            return false;
        }
    }

    private static boolean write(int node, String value) {
        return write(touch(), node, value);
    }

    private static boolean write(IOplusTouch t, int node, String value) {
        if (t == null) return false;
        try {
            return t.touchWriteNodeFile(DEFAULT_TP_IC_ID, node, value) >= 0;
        } catch (Exception e) {
            Log.w(TAG, "Cannot write touch node " + node, e);
            return false;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    public static boolean isHighPolling(Context context) {
        return prefs(context).getBoolean(KEY_HIGH_POLLING, false);
    }

    public static boolean isGlove(Context context) {
        return prefs(context).getBoolean(KEY_GLOVE, false);
    }

    public static boolean setHighPolling(Context context, boolean enabled) {
        if (!write(REPORT_RATE_NODE, enabled ? REPORT_RATE_HIGH : "0")) return false;
        prefs(context).edit().putBoolean(KEY_HIGH_POLLING, enabled).apply();
        return true;
    }

    public static boolean setGlove(Context context, boolean enabled) {
        if (!write(GLOVE_MODE_ENABLE_NODE, enabled ? "1" : "0")) return false;
        prefs(context).edit().putBoolean(KEY_GLOVE, enabled).apply();
        return true;
    }

    /** The panel forgets both modes on reboot; reapply the saved ones. */
    public static void restore(Context context) {
        final Context app = context.getApplicationContext();
        final boolean polling = isHighPolling(app);
        final boolean glove = isGlove(app);
        if (!polling && !glove) return;
        new Thread(() -> {
            IOplusTouch t = touch(true);
            if (polling) write(t, REPORT_RATE_NODE, REPORT_RATE_HIGH);
            if (glove) write(t, GLOVE_MODE_ENABLE_NODE, "1");
        }, "TouchRestore").start();
    }
}

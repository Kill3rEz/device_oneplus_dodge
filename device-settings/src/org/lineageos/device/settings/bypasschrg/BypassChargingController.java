/*
 * SPDX-FileCopyrightText: 2025 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 *
 * Pure state machine for bypass charging logic.
 * No UI concerns, no service management, just state.
 */

package org.lineageos.device.settings.bypasschrg;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.Constants;
import org.lineageos.device.settings.utils.FileUtils;

import java.util.Objects;

public class BypassChargingController {

    private static final String TAG = "BypassChargingController";
    private static final String BYPASS_ENABLED = "0";
    private static final String BYPASS_DISABLED = "1";
    private static final String KEY_BATTERY_LEVEL = "current_battery_level";
    private static final String KEY_FRAMEWORK_SUPPORTED = "rr_bypass_charge_supported";
    static final String KEY_FRAMEWORK_EXTERNAL = "rr_bypass_charge_external";
    static final String KEY_FRAMEWORK_ENABLED = "rr_bypass_charge_enabled";
    static final String KEY_FRAMEWORK_LEVEL = "rr_bypass_charge_level";
    private static final int FRAMEWORK_LEVEL_MIN = 50;
    private static final int FRAMEWORK_LEVEL_MAX = 95;
    private static final int FRAMEWORK_LEVEL_DEFAULT = 80;
    static final String KEY_FRAMEWORK_STATE = "rr_bypass_charge_state";
    // The charging control of the framework (Settings > Battery) writes to the same node. It
    // leaves charging off while this property is set.
    private static final String PROP_BYPASS_HELD = "sys.bypass_charging.active";
    static final String KEY_CHARGING_CONTROL = "charging_control_enabled";
    static final String KEY_CHARGING_CONTROL_MODE = "charging_control_mode";
    static final String KEY_CHARGING_CONTROL_LIMIT = "charging_control_charging_limit";
    private static final int CHARGING_CONTROL_MODE_LIMIT = 3;
    private static final int CHARGING_CONTROL_LIMIT_DEFAULT = 80;

    private int mBatteryLevel;
    private final Context mContext;
    private final Object mLock = new Object();

    private static BypassChargingController sInstance;

    // Transient app-specific state (not persisted)
    private String mActiveApp = null;
    private volatile boolean mExternalRequested;

    public static final class BypassState {
        public final int globalStatus;     // BYPASS_OFF / WAITING / ON
        public final String activeApp;     // nullable
        public final int targetLevel;
        public final int currentLevel;

        public BypassState(int globalStatus, String activeApp, int targetLevel, int currentLevel) {
            this.globalStatus = globalStatus;
            this.activeApp = activeApp;
            this.targetLevel = targetLevel;
            this.currentLevel = currentLevel;
        }

        @Override
        public String toString() {
            return "BypassState{" +
                    "global=" + globalStatus +
                    ", app=" + activeApp +
                    ", level=" + currentLevel + "/" + targetLevel +
                    "}";
        }
    }

    public static synchronized BypassChargingController getInstance(Context context) {
        if (sInstance == null) {
            sInstance = new BypassChargingController(context.getApplicationContext());
        }
        return sInstance;
    }

    private BypassChargingController(Context context) {
        mContext = context.getApplicationContext();
        mBatteryLevel = getLevelFromIntent();
        if (isValidLevel(mBatteryLevel)) {
            saveCurrentBatteryLevel(mBatteryLevel);
        }
    }

    // ===== Battery helpers =====

    private int getLevelFromIntent() {
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent intent = mContext.registerReceiver(null, filter);
        if (intent == null) {
            if (Constants.DEBUG) Log.w(TAG, "Battery intent null");
            return -1;
        }
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        return (level >= 0 && scale > 0) ? (int) ((level / (float) scale) * 100) : -1;
    }

    private int getPlugTypeFromIntent() {
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent intent = mContext.registerReceiver(null, filter);
        if (intent == null) return 0;
        return intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
    }

    private boolean isPlugged() {
        return getPlugTypeFromIntent() != 0;
    }

    private boolean isValidLevel(int level) {
        return level >= 0 && level <= 100;
    }

    // ===== Hardware control =====

    public boolean isFrameworkManaged() {
        return Settings.Global.getInt(mContext.getContentResolver(),
                KEY_FRAMEWORK_SUPPORTED, 0) == 1;
    }

    private boolean requestFrameworkBypass(boolean bypass) {
        mExternalRequested = bypass;
        final int value = bypass ? 1 : 0;
        try {
            if (Settings.Global.getInt(mContext.getContentResolver(),
                    KEY_FRAMEWORK_EXTERNAL, 0) == value) {
                return true;
            }
            return Settings.Global.putInt(mContext.getContentResolver(),
                    KEY_FRAMEWORK_EXTERNAL, value);
        } catch (Exception e) {
            Log.e(TAG, "Failed to pass the bypass request to the framework", e);
            return false;
        }
    }

    private int frameworkInt(String key, int def) {
        return Settings.System.getIntForUser(mContext.getContentResolver(), key, def,
                UserHandle.USER_CURRENT);
    }

    private void putFrameworkInt(String key, int value) {
        Settings.System.putIntForUser(mContext.getContentResolver(), key, value,
                UserHandle.USER_CURRENT);
    }

    private boolean isFrameworkEnabled() {
        return frameworkInt(KEY_FRAMEWORK_ENABLED, 0) != 0;
    }

    private void syncAppRequest() {
        requestFrameworkBypass(mActiveApp != null && !isFrameworkEnabled()
                && getCurrentBatteryLevel() >= getBypassChargingTarget());
    }

    private static boolean isBypassHeld() {
        return SystemProperties.getBoolean(PROP_BYPASS_HELD, false);
    }

    private static void setBypassHeld(boolean held) {
        try {
            SystemProperties.set(PROP_BYPASS_HELD, held ? "1" : "0");
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to tell the charging control about bypass", e);
        }
    }

    private int chargingControlInt(String key, int def) {
        return Settings.System.getIntForUser(mContext.getContentResolver(), key, def,
                UserHandle.USER_SYSTEM);
    }

    private boolean isChargingControlEnabled() {
        return chargingControlInt(KEY_CHARGING_CONTROL, 0) != 0;
    }

    private boolean isChargingLimitSet() {
        return isChargingControlEnabled()
                && chargingControlInt(KEY_CHARGING_CONTROL_MODE, 0) == CHARGING_CONTROL_MODE_LIMIT;
    }

    /**
     * With a charging limit set, the global bypass starts at that limit. The charging control
     * already runs the phone on the charger from there, on the same node, so this only gives
     * the node back to it and keeps track of the state.
     *
     * @return false if there is no limit to follow and bypass is up to this class
     */
    private boolean followChargingLimit() {
        if (isFrameworkManaged() || getLocalStatus() == Constants.BYPASS_OFF
                || !isChargingLimitSet()) {
            return false;
        }
        if (isBypassHeld()) {
            disableHardwareBypass();
        }
        saveBypassChargingStatus(isRunningOnCharger()
                ? Constants.BYPASS_ON : Constants.BYPASS_WAITING);
        return true;
    }

    private boolean enableHardwareBypass() {
        if (isFrameworkManaged()) {
            return requestFrameworkBypass(true);
        }
        // Before the write, or the charging control could undo it right away
        setBypassHeld(true);
        try {
            FileUtils.writeLine(Constants.NODE_BYPASS_CHARGING, BYPASS_ENABLED);
            String verify = FileUtils.readLine(Constants.NODE_BYPASS_CHARGING);
            if (!BYPASS_ENABLED.equals(verify)) {
                Log.e(TAG, "Hardware bypass enable verification failed");
                setBypassHeld(false);
                return false;
            }
            if (Constants.DEBUG) Log.i(TAG, "Hardware bypass enabled");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to enable hardware bypass", e);
            setBypassHeld(false);
            return false;
        }
    }

    private boolean disableHardwareBypass() {
        if (isFrameworkManaged()) {
            return requestFrameworkBypass(false);
        }
        final boolean held = isBypassHeld();
        setBypassHeld(false);
        if (!held && isChargingControlEnabled()) {
            // Not ours to turn on: the charging control may be holding the battery at its limit
            return true;
        }
        try {
            FileUtils.writeLine(Constants.NODE_BYPASS_CHARGING, BYPASS_DISABLED);
            String verify = FileUtils.readLine(Constants.NODE_BYPASS_CHARGING);
            if (!BYPASS_DISABLED.equals(verify)) {
                Log.e(TAG, "Hardware bypass disable verification failed");
                return false;
            }
            if (Constants.DEBUG) Log.i(TAG, "Hardware bypass disabled");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to disable hardware bypass", e);
            return false;
        }
    }

    /** Whether the phone runs on the charger right now, with charging paused. */
    public boolean isBypassActive() {
        if (isFrameworkManaged()) {
            return isPlugged()
                    && (mExternalRequested || isFrameworkEnabled())
                    && Settings.Global.getInt(mContext.getContentResolver(),
                            KEY_FRAMEWORK_STATE, 0) != 0;
        }
        // Charging is also off at the charging limit without anyone asking for bypass
        return (isBypassHeld() || (getLocalStatus() != Constants.BYPASS_OFF
                && isChargingLimitSet())) && isRunningOnCharger();
    }

    private boolean isRunningOnCharger() {
        return isPlugged()
                && BYPASS_ENABLED.equals(FileUtils.readLine(Constants.NODE_BYPASS_CHARGING));
    }

    public boolean isBypassChargingSupported() {
        // readLine returns null (instead of throwing) when the node is missing or unreadable
        return FileUtils.readLine(Constants.NODE_BYPASS_CHARGING) != null;
    }

    /**
     * Rewrite the sysfs node so the hardware matches the persisted state.
     * The kernel vote resets on every reboot (and survives replug), so this must run
     * whenever the app (re)initializes - otherwise a reboot while plugged in with
     * bypass ON silently charges past the target, and a stale "charging disabled"
     * vote left by a crash would prevent charging entirely.
     */
    public void reconcileHardwareState() {
        synchronized (mLock) {
            int level = getLevelFromIntent();
            if (isValidLevel(level)) {
                mBatteryLevel = level;
                saveCurrentBatteryLevel(level);
            }

            if (isFrameworkManaged()) {
                adoptLocalState();
                syncAppRequest();
                notifyStateChanged();
                return;
            }

            if (followChargingLimit()) {
                notifyStateChanged();
                return;
            }

            int status = getBypassChargingStatus();
            int target = getBypassChargingTarget();
            int current = getCurrentBatteryLevel();
            boolean wantBypass;

            if (status == Constants.BYPASS_OFF) {
                wantBypass = (mActiveApp != null) && (current >= target);
            } else {
                wantBypass = current >= target;
                if (wantBypass && status == Constants.BYPASS_WAITING) {
                    saveBypassChargingStatus(Constants.BYPASS_ON);
                } else if (!wantBypass && status == Constants.BYPASS_ON) {
                    saveBypassChargingStatus(Constants.BYPASS_WAITING);
                }
            }

            if (wantBypass) {
                enableHardwareBypass();
            } else {
                disableHardwareBypass();
            }

            if (Constants.DEBUG) Log.i(TAG, "Reconciled hardware state: " + getState());
            notifyStateChanged();
        }
    }

    // ===== Power events =====

    public void handlePowerConnected() {
        if (Constants.DEBUG) Log.i(TAG, "Power connected");
        // Covers all states, including recovering a stale "charging disabled"
        // vote when bypass is OFF
        reconcileHardwareState();
    }

    public void handlePowerDisconnected() {
        synchronized (mLock) {
            if (Constants.DEBUG) Log.i(TAG, "Power disconnected");
            disableHardwareBypass();
            mActiveApp = null;
            // Don't modify global prefs
            notifyStateChanged();
        }
    }

    // ===== UI trigger: enable global bypass =====

    public boolean enableBypassCharging() {
        synchronized (mLock) {
            if (isFrameworkManaged()) {
                mActiveApp = null;
                putFrameworkInt(KEY_FRAMEWORK_ENABLED, 1);
                syncAppRequest();
                notifyStateChanged();
                return true;
            }
            int current = getCurrentBatteryLevel();
            if (!isValidLevel(current)) {
                Log.w(TAG, "Invalid battery level: " + current);
                return false;
            }

            mActiveApp = null;
            if (isChargingLimitSet()) {
                saveBypassChargingStatus(Constants.BYPASS_WAITING);
                followChargingLimit();
                if (Constants.DEBUG) Log.i(TAG, "Global enabled, following the charging limit");
                notifyStateChanged();
                return true;
            }
            int target = getBypassChargingTarget();

            if (current >= target) {
                if (enableHardwareBypass()) {
                    saveBypassChargingStatus(Constants.BYPASS_ON);
                    if (Constants.DEBUG) Log.i(TAG, "Global enabled immediately");
                    notifyStateChanged();
                    return true;
                }
                return false;
            } else {
                saveBypassChargingStatus(Constants.BYPASS_WAITING);
                if (Constants.DEBUG) Log.i(TAG, "Global enabled, waiting for target");
                notifyStateChanged();
                return true;
            }
        }
    }

    // ===== UI trigger: disable global bypass =====

    public boolean disableBypassCharging() {
        synchronized (mLock) {
            if (isFrameworkManaged()) {
                putFrameworkInt(KEY_FRAMEWORK_ENABLED, 0);
                mActiveApp = null;
                syncAppRequest();
                notifyStateChanged();
                return true;
            }
            disableHardwareBypass();
            mActiveApp = null;
            saveBypassChargingStatus(Constants.BYPASS_OFF);
            if (Constants.DEBUG) Log.i(TAG, "Global disabled");
            notifyStateChanged();
            return true;
        }
    }

    // ===== Manager: app monitoring trigger =====

    public void setActiveApp(String packageName) {
        synchronized (mLock) {
            if (getBypassChargingStatus() != Constants.BYPASS_OFF) {
                if (Constants.DEBUG) Log.w(TAG, "Cannot set app: global bypass is active");
                return;
            }

            if (Objects.equals(mActiveApp, packageName)) {
                return;
            }

            mActiveApp = packageName;
            int current = getCurrentBatteryLevel();
            int target = getBypassChargingTarget();

            if (current >= target) {
                enableHardwareBypass();
                if (Constants.DEBUG) Log.i(TAG, "App bypass enabled for " + packageName);
            } else {
                disableHardwareBypass();
                if (Constants.DEBUG) Log.i(TAG, "App bypass waiting for target for " + packageName);
            }

            notifyStateChanged();
        }
    }

    public void clearActiveApp() {
        synchronized (mLock) {
            if (mActiveApp == null) return;
            disableHardwareBypass();
            mActiveApp = null;
            if (Constants.DEBUG) Log.i(TAG, "App bypass cleared");
            notifyStateChanged();
        }
    }

    // ===== Battery level update from Manager =====

    public void onBatteryLevelChanged(int level) {
        synchronized (mLock) {
            if (!isValidLevel(level)) return;

            if (mBatteryLevel != level) {
                mBatteryLevel = level;
                saveCurrentBatteryLevel(level);
            }

            if (isFrameworkManaged()) {
                syncAppRequest();
                notifyStateChanged();
                return;
            }

            if (followChargingLimit()) {
                notifyStateChanged();
                return;
            }

            int status = getBypassChargingStatus();
            int target = getBypassChargingTarget();

            // Check if global waiting reached target
            if (status == Constants.BYPASS_WAITING && level >= target) {
                if (enableHardwareBypass()) {
                    saveBypassChargingStatus(Constants.BYPASS_ON);
                    if (Constants.DEBUG) Log.i(TAG, "Global: reached target at " + level + "%");
                    notifyStateChanged();
                    return;
                }
            }

            // Global bypass active but the battery drained below target
            // (system load exceeded the adapter budget): top up to target again
            if (status == Constants.BYPASS_ON && level < target) {
                disableHardwareBypass();
                saveBypassChargingStatus(Constants.BYPASS_WAITING);
                if (Constants.DEBUG) Log.i(TAG, "Global: dropped below target at " + level + "%, recharging");
                notifyStateChanged();
                return;
            }

            // Check if app waiting reached target
            if (mActiveApp != null && status == Constants.BYPASS_OFF && level >= target) {
                if (enableHardwareBypass()) {
                    if (Constants.DEBUG) Log.i(TAG, "App: reached target at " + level + "%");
                    notifyStateChanged();
                    return;
                }
            }

            // App bypass active but the battery drained below target: top up again
            if (mActiveApp != null && status == Constants.BYPASS_OFF && level < target) {
                disableHardwareBypass();
                if (Constants.DEBUG) Log.i(TAG, "App: dropped below target at " + level + "%, recharging");
                notifyStateChanged();
                return;
            }

            notifyStateChanged();
        }
    }

    // ===== Target level changes =====

    public void setBypassChargingTarget(int target) {
        synchronized (mLock) {
            if (target < getTargetMin() || target > getTargetMax()) {
                Log.w(TAG, "Invalid target: " + target);
                return;
            }

            int old = getBypassChargingTarget();
            if (old == target) return;

            if (isFrameworkManaged()) {
                putFrameworkInt(KEY_FRAMEWORK_LEVEL, target);
                syncAppRequest();
                notifyStateChanged();
                return;
            }

            saveBypassChargingTarget(target);
            int status = getBypassChargingStatus();
            int current = getCurrentBatteryLevel();

            if (status == Constants.BYPASS_ON && current < target) {
                disableHardwareBypass();
                saveBypassChargingStatus(Constants.BYPASS_WAITING);
                if (Constants.DEBUG) Log.i(TAG, "Target raised, now WAITING");
            } else if (status == Constants.BYPASS_WAITING && current >= target) {
                if (enableHardwareBypass()) {
                    saveBypassChargingStatus(Constants.BYPASS_ON);
                    if (Constants.DEBUG) Log.i(TAG, "Target lowered, now ON");
                }
            }

            notifyStateChanged();
        }
    }

    public void onFrameworkChanged() {
        synchronized (mLock) {
            if (isFrameworkManaged()) {
                if (mExternalRequested && Settings.Global.getInt(mContext.getContentResolver(),
                        KEY_FRAMEWORK_EXTERNAL, 0) == 0) {
                    mExternalRequested = false;
                    mActiveApp = null;
                }
                syncAppRequest();
            }
            notifyStateChanged();
        }
    }

    private void adoptLocalState() {
        if (getLocalStatus() == Constants.BYPASS_OFF) {
            return;
        }
        putFrameworkInt(KEY_FRAMEWORK_LEVEL,
                Math.max(FRAMEWORK_LEVEL_MIN, Math.min(FRAMEWORK_LEVEL_MAX, getLocalTarget())));
        putFrameworkInt(KEY_FRAMEWORK_ENABLED, 1);
        saveBypassChargingStatus(Constants.BYPASS_OFF);
    }

    // ===== State snapshot =====

    public BypassState getState() {
        synchronized (mLock) {
            return new BypassState(
                    getBypassChargingStatus(),
                    mActiveApp,
                    getBypassChargingTarget(),
                    getCurrentBatteryLevel()
            );
        }
    }

    // ===== Preferences =====

    private void saveBypassChargingStatus(int status) {
        PreferenceManager.getDefaultSharedPreferences(mContext)
                .edit()
                .putInt(Constants.KEY_BYPASS_CHARGING, status)
                .apply();
    }

    public int getBypassChargingStatus() {
        if (isFrameworkManaged()) {
            if (!isFrameworkEnabled()) {
                return Constants.BYPASS_OFF;
            }
            return Settings.Global.getInt(mContext.getContentResolver(), KEY_FRAMEWORK_STATE, 0)
                    != 0 ? Constants.BYPASS_ON : Constants.BYPASS_WAITING;
        }
        return getLocalStatus();
    }

    private int getLocalStatus() {
        return PreferenceManager.getDefaultSharedPreferences(mContext)
                .getInt(Constants.KEY_BYPASS_CHARGING, Constants.BYPASS_OFF);
    }

    private void saveBypassChargingTarget(int target) {
        PreferenceManager.getDefaultSharedPreferences(mContext)
                .edit()
                .putInt(Constants.KEY_BYPASS_CHARGING_TARGET, target)
                .apply();
    }

    public int getBypassChargingTarget() {
        if (isFrameworkManaged()) {
            return Math.max(FRAMEWORK_LEVEL_MIN, Math.min(FRAMEWORK_LEVEL_MAX,
                    frameworkInt(KEY_FRAMEWORK_LEVEL, FRAMEWORK_LEVEL_DEFAULT)));
        }
        return getLocalTarget();
    }

    /** The level the global bypass starts at. */
    public int getGlobalBypassLevel() {
        if (!isFrameworkManaged() && isChargingLimitSet()) {
            return chargingControlInt(KEY_CHARGING_CONTROL_LIMIT, CHARGING_CONTROL_LIMIT_DEFAULT);
        }
        return getBypassChargingTarget();
    }

    public int getTargetMin() {
        return isFrameworkManaged() ? FRAMEWORK_LEVEL_MIN : Constants.BYPASS_TARGET_MIN;
    }

    public int getTargetMax() {
        return isFrameworkManaged() ? FRAMEWORK_LEVEL_MAX : Constants.BYPASS_TARGET_MAX;
    }

    public int getTargetDefault() {
        return isFrameworkManaged() ? FRAMEWORK_LEVEL_DEFAULT : Constants.BYPASS_TARGET_DEFAULT;
    }

    private int getLocalTarget() {
        int target = PreferenceManager.getDefaultSharedPreferences(mContext)
                .getInt(Constants.KEY_BYPASS_CHARGING_TARGET, Constants.BYPASS_TARGET_DEFAULT);
        if (target < Constants.BYPASS_TARGET_MIN || target > Constants.BYPASS_TARGET_MAX) {
            Log.w(TAG, "Invalid target: " + target);
            saveBypassChargingTarget(Constants.BYPASS_TARGET_DEFAULT);
            return Constants.BYPASS_TARGET_DEFAULT;
        }
        return target;
    }

    private void saveCurrentBatteryLevel(int level) {
        if (isValidLevel(level)) {
            PreferenceManager.getDefaultSharedPreferences(mContext)
                    .edit()
                    .putInt(KEY_BATTERY_LEVEL, level)
                    .apply();
        }
    }

    public int getCurrentBatteryLevel() {
        int level = PreferenceManager.getDefaultSharedPreferences(mContext)
                .getInt(KEY_BATTERY_LEVEL, -1);
        if (!isValidLevel(level)) {
            level = getLevelFromIntent();
            if (isValidLevel(level)) {
                saveCurrentBatteryLevel(level);
            }
        }
        return level;
    }

    // ===== Notification =====

    private void notifyStateChanged() {
        BypassState state = getState();
        BypassChargingManager.notifyStateChanged(mContext, state);
        Runnable tile = mTileRefresh;
        if (tile != null) tile.run();
    }

    // Set by the QS tile while it shows, so a change made elsewhere (the
    // notification's Turn off, the screen) reaches it at once.
    private Runnable mTileRefresh;

    public void setTileRefresh(Runnable refresh) {
        mTileRefresh = refresh;
    }
}

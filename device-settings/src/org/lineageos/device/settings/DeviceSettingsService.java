/*
 * SPDX-FileCopyrightText: 2025 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 *
 * Central service for DeviceSettings.
 * - Always running after boot
 * - Handles screen on/off events
 * - Handles power connect/disconnect events
 * - Initializes and manages other services/controllers
 */

package org.lineageos.device.settings;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import org.lineageos.device.settings.audio.AudioEffects;
import org.lineageos.device.settings.bypasschrg.BypassChargingController;
import org.lineageos.device.settings.bypasschrg.BypassChargingManager;
import org.lineageos.device.settings.bypasschrg.BypassChargingTile;
import org.lineageos.device.settings.display.AodBrightnessController;
import org.lineageos.device.settings.display.DisplayModeController;
import org.lineageos.device.settings.display.HbmController;
import org.lineageos.device.settings.display.PwmController;
import org.lineageos.device.settings.display.SunlightBoostController;
import org.lineageos.device.settings.fastcharge.FastChargeController;
import org.lineageos.device.settings.gamebar.GameBar;
import org.lineageos.device.settings.gamebar.GameBarMonitorService;
import org.lineageos.device.settings.haptics.OHapticsController;
import org.lineageos.device.settings.otg.OtgController;
import org.lineageos.device.settings.powershare.PowerShareController;
import org.lineageos.device.settings.touch.TouchController;

public class DeviceSettingsService extends Service {
    private static final String TAG = "DeviceSettingsService";
    private static final String KEY_LEGACY_MIN_REFRESH_RATE_CLEARED =
            "legacy_min_refresh_rate_cleared";

    private BroadcastReceiver mReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        if (Constants.DEBUG) Log.i(TAG, "Service created");

        // Initialize all subsystems
        initializeSubsystems();

        // Enforce the chosen sound enhancement
        try {
            AudioEffects.INSTANCE.apply(this);
            AudioEffects.INSTANCE.startMonitoring(this);
        } catch (RuntimeException e) {
            Log.e(TAG, "Failed to apply audio effects", e);
        }

        // Register receivers for screen and power events
        registerReceivers();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Constants.DEBUG) Log.i(TAG, "Service started");
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (Constants.DEBUG) Log.i(TAG, "Service destroyed");
        unregisterReceivers();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ===== Initialization =====

    private void initializeSubsystems() {
        initializeBypassCharging();
        initializeFastCharging();
        initializePwm();
        initializeHbm();
        initializeSunlightBoost();
        initializeAodBrightness();
        initializeHaptics();
        initializeOtg();
        initializeTouch();
        initializePowerShare();
        initializeGameBar();
        clearLegacyRefreshRate();
    }

    private void initializePowerShare() {
        try {
            PowerShareController.INSTANCE.resumeBatteryGuard(this);
        } catch (Exception e) {
            Log.e(TAG, "Failed to resume the reverse charging battery guard", e);
        }
    }

    private void initializeTouch() {
        try {
            TouchController.restore(this);
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore touch modes", e);
        }
    }

    private void initializeOtg() {
        try {
            OtgController.restoreOnBoot(this);
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore USB OTG", e);
        }
    }

    private void initializeHaptics() {
        try {
            OHapticsController.migrateLegacyProfile();
        } catch (Exception e) {
            Log.e(TAG, "Failed to migrate haptic profile", e);
        }
    }

    private void initializeAodBrightness() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing AOD brightness");
        try {
            // Pins a forced mode; auto leaves the boot level to the sensors HAL.
            AodBrightnessController.getInstance(this).restoreAodBrightness();
            if (Constants.DEBUG) Log.i(TAG, "AOD brightness initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize AOD brightness", e);
        }
    }

    private void initializeHbm() {
        // A reboot with HBM on leaves the preference and the auto-brightness
        // backup behind while the panel comes up with hbm_max off. No screen-on
        // broadcast is sent at boot, so reconcile here as well.
        try {
            HbmController.getInstance(this).syncState();
        } catch (Exception e) {
            Log.e(TAG, "Failed to sync HBM state at boot", e);
        }
    }

    private void initializeSunlightBoost() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing SunlightBoost");
        try {
            SunlightBoostController.getInstance(this).init();
            if (Constants.DEBUG) Log.i(TAG, "SunlightBoost initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize SunlightBoost", e);
        }
    }

    private void initializeBypassCharging() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing BypassCharging");
        try {
            BypassChargingController controller = BypassChargingController.getInstance(this);
            // The kernel charging vote does not survive a reboot (and a stale vote can
            // survive an app crash), so sync the hardware with the persisted state first
            controller.reconcileHardwareState();
            BypassChargingManager.notifyStateChanged(this, controller.getState());
            showBypassTile(!controller.isFrameworkManaged());
            if (Constants.DEBUG) Log.i(TAG, "BypassCharging initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize BypassCharging", e);
        }
    }

    private void showBypassTile(boolean show) {
        final ComponentName tile = new ComponentName(this, BypassChargingTile.class);
        final int state = show ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        final PackageManager pm = getPackageManager();
        if (pm.getComponentEnabledSetting(tile) != state) {
            pm.setComponentEnabledSetting(tile, state, PackageManager.DONT_KILL_APP);
        }
    }

    private void initializeFastCharging() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing FastCharging");
        try {
            // USER_VOTER does not survive a reboot, so the persisted cap has to be
            // written again here
            FastChargeController.getInstance(this).restore();
            if (Constants.DEBUG) Log.i(TAG, "FastCharging initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize FastCharging", e);
        }
    }

    private void initializePwm() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing PWM");
        try {
            PwmController.getInstance(this).restorePwmSetting();
            if (Constants.DEBUG) Log.i(TAG, "PWM initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize PWM", e);
        }
    }

    private void initializeGameBar() {
        if (Constants.DEBUG) Log.i(TAG, "Initializing GameBar");
        try {
            var prefs = PreferenceManager.getDefaultSharedPreferences(this);
            boolean masterEnabled = prefs.getBoolean("game_bar_enable", false);
            boolean hasAutoApps = ! TextUtils.isEmpty(
                    prefs.getString(Constants.KEY_GAMEBAR_AUTO_APPS, ""));

            if (Constants.DEBUG) Log.i(TAG, "GameBar: master=" + masterEnabled + ", autoApps=" + hasAutoApps);

            if (masterEnabled) {
                GameBar.getInstance(this).applyPreferences();
                GameBar.getInstance(this).show();
            }

            if (masterEnabled || hasAutoApps) {
                GameBarMonitorService.notifyStateChanged(this);
            }

            if (Constants.DEBUG) Log.i(TAG, "GameBar initialized");
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize GameBar", e);
        }
    }

    private void clearLegacyRefreshRate() {
        // The refresh rate is owned by the system display settings now. MIN may
        // have been written by the old refresh rate service (1 for auto, its fixed
        // rate, or an HBM pin it never got to restore), and a leftover value would
        // floor every peak rate picked in the display settings. Unset it once so
        // the minimum starts from the system default; the display settings list
        // sets it from then on.
        try {
            var prefs = PreferenceManager.getDefaultSharedPreferences(this);
            if (prefs.getBoolean(KEY_LEGACY_MIN_REFRESH_RATE_CLEARED, false)) {
                return;
            }
            if (HbmController.getInstance(this).isHbmEnabled()) {
                // MIN is pinned (and backed up) by HBM; try again on the next start
                return;
            }
            Settings.System.putStringForUser(getContentResolver(),
                    Settings.System.MIN_REFRESH_RATE, null, UserHandle.USER_CURRENT);
            prefs.edit().putBoolean(KEY_LEGACY_MIN_REFRESH_RATE_CLEARED, true).commit();
            Log.i(TAG, "Cleared the legacy minimum refresh rate");
        } catch (Exception e) {
            Log.e(TAG, "Failed to clear the legacy minimum refresh rate", e);
        }
    }

    // ===== Receivers =====

    private void registerReceivers() {
        if (mReceiver != null) return;

        mReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;

                final String action = intent.getAction();
                if (Constants.DEBUG) Log.i(TAG, "Received: " + action);

                switch (action) {
                    case Intent.ACTION_SCREEN_OFF:
                        handleScreenOff();
                        break;
                    case Intent.ACTION_SCREEN_ON:
                        handleScreenOn();
                        break;
                    case Intent.ACTION_POWER_CONNECTED:
                        handlePowerConnected();
                        break;
                    case Intent.ACTION_POWER_DISCONNECTED:
                        handlePowerDisconnected();
                        break;
                }
            }
        };

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);

        try {
            registerReceiver(mReceiver, filter);
            if (Constants.DEBUG) Log.i(TAG, "Receivers registered");
        } catch (Exception e) {
            Log.e(TAG, "Failed to register receivers", e);
            mReceiver = null;
        }
    }

    private void unregisterReceivers() {
        if (mReceiver != null) {
            try {
                unregisterReceiver(mReceiver);
            } catch (Exception ignored) {}
            mReceiver = null;
        }
    }

    // ===== Screen Event Handlers =====

    private void handleScreenOff() {
        if (Constants.DEBUG) Log.i(TAG, "Screen OFF");

        // Re-assert a forced AOD level before LP1 so lux_aod cannot win the
        // race. Auto mode writes nothing and leaves the level to lux_aod.
        try {
            AodBrightnessController.getInstance(this).restoreAodBrightness();
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore AOD brightness on screen off", e);
        }

        // HBM cannot be released here: the kernel rejects hbm_max writes once the
        // panel has left DPMS_ON. Sunlight boost keeps ownership and releases it
        // after the next screen-on; the displayed state is synced on screen-on.

        // Stop GameBar
        try {
            GameBar.getInstance(this).hide();
            Intent svc = new Intent(this, GameBarMonitorService.class);
            stopService(svc);
            if (Constants.DEBUG) Log.i(TAG, "GameBar stopped on screen off");
        } catch (Exception e) {
            Log.e(TAG, "Failed to stop GameBar on screen off", e);
        }
    }

    private void handleScreenOn() {
        if (Constants.DEBUG) Log.i(TAG, "Screen ON");

        // Sync HBM state: reconcile our preference with the node and refresh the
        // tile/switch, which could otherwise show a stale state.
        try {
            HbmController.getInstance(this).syncState();
            DisplayModeController.getInstance(this).broadcastStateChange();
        } catch (Exception e) {
            Log.e(TAG, "Failed to sync HBM state on screen on", e);
        }

        // Restart GameBar if needed
        try {
            var prefs = PreferenceManager.getDefaultSharedPreferences(this);
            boolean masterEnabled = prefs.getBoolean("game_bar_enable", false);
            boolean hasAutoApps = ! TextUtils.isEmpty(
                    prefs.getString(Constants.KEY_GAMEBAR_AUTO_APPS, ""));

            if (masterEnabled || hasAutoApps) {
                GameBarMonitorService.notifyStateChanged(this);
                if (Constants.DEBUG) Log.i(TAG, "GameBar restarted on screen on");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to restart GameBar on screen on", e);
        }
    }

    // ===== Power Event Handlers =====

    private void handlePowerConnected() {
        if (Constants.DEBUG) Log.i(TAG, "Power CONNECTED");

        // Notify BypassChargingController
        try {
            BypassChargingController.getInstance(this).handlePowerConnected();
        } catch (Exception e) {
            Log.e(TAG, "Failed to handle power connected", e);
        }

        try {
            FastChargeController.getInstance(this).restore();
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore fast charging on connect", e);
        }
    }

    private void handlePowerDisconnected() {
        if (Constants.DEBUG) Log.i(TAG, "Power DISCONNECTED");

        // Re-enable charging in the kernel: the vote survives replug, so a stale
        // "charging disabled" would silently prevent charging on the next connect
        // if this app were not running then. Global prefs are kept for next connect.
        try {
            BypassChargingController.getInstance(this).handlePowerDisconnected();
        } catch (Exception e) {
            Log.e(TAG, "Failed to handle power disconnected", e);
        }

        // USER_VOTER survives unplug, so clear the session boost and re-apply the
        // persisted cap now for the next plug
        try {
            FastChargeController.getInstance(this).restore();
        } catch (Exception e) {
            Log.e(TAG, "Failed to restore fast charging on disconnect", e);
        }
    }
}
